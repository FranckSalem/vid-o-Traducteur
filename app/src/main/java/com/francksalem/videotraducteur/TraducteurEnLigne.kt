package com.francksalem.videotraducteur

import android.os.SystemClock
import android.util.Base64
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Une réplique déjà traduite (gardée pour donner le contexte de la conversation à l'IA). */
data class Replique(val locuteur: Int, val original: String, val francais: String)

/**
 * Traduction en ligne par l'IA Gemini (clé gratuite Google AI Studio), pensée pour les
 * connexions faibles :
 *
 * - une seule connexion gardée ouverte (HTTP/2) et « préchauffée » : pas de nouvelle
 *   poignée de main à chaque réplique ;
 * - trois formes d'envoi, choisies selon la vitesse mesurée :
 *   AUDIO (24 kbit/s, l'IA écoute le son), AUDIO_ECO (12 kbit/s) et TEXTE
 *   (seulement la phrase reconnue sur le téléphone : quelques centaines d'octets) ;
 * - de temps en temps, un envoi « sonde » vérifie si la connexion s'est améliorée ;
 * - jusqu'à 3 demandes en même temps (le service remet les répliques dans l'ordre).
 *
 * Les rappels [fin] arrivent sur un thread de fond.
 */
class TraducteurEnLigne(private val prefs: Prefs) {

    enum class Etat { OK, PAS_DE_CLE, RESEAU, QUOTA, CLE_INVALIDE, PAYS, MODELE, ERREUR, IGNORE }

    enum class Forme { AUDIO, AUDIO_ECO, TEXTE }

    data class Resultat(
        val texte: String?,
        val etat: Etat,
        val detail: String = "",
        val original: String? = null,
        val langue: String? = null,
        val genre: String? = null,
        val certitude: String? = null,
        val forme: Forme = Forme.AUDIO,
        val dureeMs: Long = 0,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS) // garde la connexion vivante entre deux répliques
        .retryOnConnectionFailure(true)
        .connectionPool(ConnectionPool(3, 5, TimeUnit.MINUTES))
        .build()

    private val executeur = Executors.newFixedThreadPool(3)
    private val enCours = AtomicInteger(0)

    @Volatile
    private var pauseJusqua = 0L
    @Volatile
    private var etatPause = Etat.RESEAU

    // Vitesse mesurée de la connexion (moyennes glissantes, en ms ; 0 = pas encore mesuré)
    @Volatile
    var latenceAudio = 0L
        private set
    @Volatile
    var latenceTexte = 0L
        private set
    @Volatile
    var echecsRecents = 0
        private set
    @Volatile
    var reseauDisponible = true
    /** Débit montant estimé par Android (kbit/s, 0 = inconnu). */
    @Volatile
    var debitMontant = 0
    private var compteurSonde = 0

    // -------------------------------------------------------------------------------------
    // Choix de la forme d'envoi
    // -------------------------------------------------------------------------------------

    /** Forme d'envoi conseillée maintenant. [textePossible] = phrase reconnue fiable sur le téléphone. */
    fun formeConseillee(textePossible: Boolean): Forme {
        val repli = if (textePossible) Forme.TEXTE else Forme.AUDIO_ECO
        return when (prefs.qualiteEnLigne) {
            Prefs.QUALITE_ECONOMIE -> repli
            Prefs.QUALITE_MAX -> Forme.AUDIO
            else -> {
                val lente = echecsRecents >= 2 ||
                    latenceAudio > 4_500 ||
                    (debitMontant in 1..120)
                val moyenne = latenceAudio > 2_600 || (debitMontant in 121..400)
                when {
                    lente -> {
                        // Sonde : une réplique sur 8 tente l'audio pour voir si ça va mieux.
                        compteurSonde++
                        if (compteurSonde % 8 == 0 && reseauDisponible) Forme.AUDIO_ECO else repli
                    }
                    moyenne -> Forme.AUDIO_ECO
                    else -> Forme.AUDIO
                }
            }
        }
    }

    /** Temps d'attente conseillé pour l'IA avant de passer au secours hors ligne (ms). */
    fun delaiConseille(forme: Forme): Long {
        val mesure = if (forme == Forme.TEXTE) latenceTexte else latenceAudio
        val base = if (mesure == 0L) 2_800L else (mesure * 13 / 10 + 400)
        val max = if (prefs.qualiteEnLigne == Prefs.QUALITE_MAX) 6_000L else 3_800L
        return base.coerceIn(1_500L, max)
    }

    /** L'IA est-elle joignable maintenant (pas de pause après erreur, réseau présent) ? */
    fun disponible(): Boolean =
        prefs.cleApi.isNotBlank() && reseauDisponible && SystemClock.elapsedRealtime() >= pauseJusqua

    /** Description courte de la connexion pour le bandeau (« 1,4 s · économie »). */
    fun resumeConnexion(forme: Forme?): String {
        val l = if (forme == Forme.TEXTE) latenceTexte else latenceAudio
        val vitesse = if (l > 0) String.format(java.util.Locale.FRANCE, "%.1f s", l / 1000f) else ""
        val mode = when (forme) {
            Forme.AUDIO_ECO -> "économie"
            Forme.TEXTE -> "connexion lente"
            else -> ""
        }
        return listOf(vitesse, mode).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    // -------------------------------------------------------------------------------------
    // Demandes
    // -------------------------------------------------------------------------------------

    /** Ouvre la connexion à l'avance (sans consommer de quota), pour que la 1re réplique parte vite. */
    fun prechauffer() {
        val cle = prefs.cleApi.trim()
        if (cle.isEmpty()) return
        executeur.execute {
            try {
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1")
                    .header("x-goog-api-key", cle)
                    .get()
                    .build()
                client.newCall(req).execute().use { it.body?.string() }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Traduit une réplique.
     * - [Forme.AUDIO] / [Forme.AUDIO_ECO] : l'IA écoute [pcm] ([frequence] Hz, 16 bits mono).
     * - [Forme.TEXTE] : l'IA reçoit seulement [texte] (phrase reconnue sur le téléphone).
     * [langue] = code de la langue du film, ou null pour la détection automatique.
     */
    fun traduire(
        forme: Forme,
        pcm: ByteArray?,
        frequence: Int,
        texte: String,
        langue: String?,
        contexte: List<Replique>,
        locuteur: Int,
        fin: (Resultat) -> Unit,
    ) {
        val cle = prefs.cleApi.trim()
        if (cle.isEmpty()) {
            fin(Resultat(null, Etat.PAS_DE_CLE, forme = forme))
            return
        }
        if (!reseauDisponible) {
            fin(Resultat(null, Etat.RESEAU, "pas de réseau", forme = forme))
            return
        }
        if (SystemClock.elapsedRealtime() < pauseJusqua) {
            fin(Resultat(null, etatPause, forme = forme))
            return
        }
        // Les demandes attendent leur tour (3 à la fois) au lieu d'être abandonnées.
        if (enCours.get() >= 8) {
            fin(Resultat(null, Etat.IGNORE, "en retard", forme = forme))
            return
        }
        enCours.incrementAndGet()
        executeur.execute {
            val debut = SystemClock.elapsedRealtime()
            val r = try {
                val parties = JSONArray()
                if (forme == Forme.TEXTE || pcm == null) {
                    parties.put(JSONObject().put("text", messageTexte(texte, langue, contexte, locuteur)))
                    appeler(cle, CONSIGNE_TEXTE, parties, forme)
                } else {
                    val debit = if (forme == Forme.AUDIO_ECO) 12_000 else 24_000
                    val audio = EncodeurAudio.compresser(pcm, frequence, debit)
                    parties.put(JSONObject().put("text", messageAudio(langue, contexte, locuteur)))
                    parties.put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", audio.type)
                                .put("data", Base64.encodeToString(audio.donnees, Base64.NO_WRAP))
                        )
                    )
                    appeler(cle, CONSIGNE_AUDIO, parties, forme)
                }
            } catch (e: Exception) {
                Resultat(null, Etat.ERREUR, e.message ?: e.javaClass.simpleName, forme = forme)
            }
            enCours.decrementAndGet()
            val duree = SystemClock.elapsedRealtime() - debut
            mesurer(r, duree)
            fin(r.copy(dureeMs = duree))
        }
    }

    private fun mesurer(r: Resultat, duree: Long) {
        when (r.etat) {
            Etat.OK -> {
                echecsRecents = 0
                if (r.forme == Forme.TEXTE) {
                    latenceTexte = if (latenceTexte == 0L) duree else (latenceTexte * 2 + duree) / 3
                } else {
                    latenceAudio = if (latenceAudio == 0L) duree else (latenceAudio * 2 + duree) / 3
                }
            }
            Etat.RESEAU, Etat.ERREUR -> {
                echecsRecents++
                // Une réponse trop lente compte comme une connexion lente.
                if (r.forme != Forme.TEXTE) latenceAudio = maxOf(latenceAudio, duree)
            }
            else -> {}
        }
    }

    /** Petit test de la clé (bouton « Tester »). */
    fun tester(fin: (Resultat) -> Unit) {
        val cle = prefs.cleApi.trim()
        if (cle.isEmpty()) {
            fin(Resultat(null, Etat.PAS_DE_CLE))
            return
        }
        pauseJusqua = 0L
        executeur.execute {
            val debut = SystemClock.elapsedRealtime()
            val r = try {
                val parties = JSONArray().put(
                    JSONObject().put(
                        "text",
                        messageTexte("Hey, are you really gonna let him walk away from the team?", "en", emptyList(), 0)
                    )
                )
                appeler(cle, CONSIGNE_TEXTE, parties, Forme.TEXTE)
            } catch (e: Exception) {
                Resultat(null, Etat.ERREUR, e.message ?: e.javaClass.simpleName)
            }
            val duree = SystemClock.elapsedRealtime() - debut
            mesurer(r, duree)
            fin(r.copy(dureeMs = duree))
        }
    }

    fun fermer() {
        executeur.shutdownNow()
        try {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------------------------------

    private fun appeler(cle: String, consigne: String, parties: JSONArray, forme: Forme): Resultat {
        val audio = forme != Forme.TEXTE
        val retenu = if (audio) prefs.modeleAudio else prefs.modele
        val liste = if (audio) MODELES_AUDIO else MODELES
        val modeles = (listOf(retenu) + liste).filter { it.isNotBlank() }.distinct()
        var dernier = Resultat(null, Etat.ERREUR, "aucun modèle", forme = forme)
        for (m in modeles) {
            val r = requete(cle, m, consigne, parties, forme)
            if (r.etat == Etat.OK) {
                if (audio) {
                    if (prefs.modeleAudio != m) prefs.modeleAudio = m
                } else if (prefs.modele != m) {
                    prefs.modele = m
                }
                return r
            }
            dernier = r
            // Autre modèle seulement si celui-ci n'existe plus ou n'a plus de quota.
            if (r.etat != Etat.MODELE && r.etat != Etat.QUOTA) break
        }
        when (dernier.etat) {
            // Google indique souvent quand réessayer (« retry in 23s ») : on attend juste ce qu'il faut.
            Etat.QUOTA -> pause(attenteQuota(dernier.detail), Etat.QUOTA)
            Etat.RESEAU -> pause(4_000, Etat.RESEAU) // courte pause : la connexion peut revenir vite
            else -> {}
        }
        return dernier
    }

    private fun attenteQuota(detail: String?): Long {
        val s = Regex("retry in ([0-9.]+) ?s", RegexOption.IGNORE_CASE).find(detail.orEmpty())
            ?.groupValues?.get(1)?.toDoubleOrNull()
        return ((s ?: 20.0) * 1000).toLong().coerceIn(3_000L, 60_000L)
    }

    private fun pause(ms: Long, etat: Etat) {
        etatPause = etat
        pauseJusqua = SystemClock.elapsedRealtime() + ms
    }

    /**
     * Réglages essayés du plus rapide au plus sûr : chaque modèle Gemini accepte des niveaux
     * de « réflexion » différents (les Gemini 3 n'ont pas de niveau « désactivé »). Le premier
     * réglage accepté est retenu pour ce modèle.
     */
    private fun configuration(variante: Int): JSONObject {
        val config = JSONObject()
            .put("temperature", 0.2)
            .put("maxOutputTokens", 2048)
        if (variante < 4) config.put("responseMimeType", "application/json")
        when (variante) {
            0 -> config.put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
            1 -> config.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
            2 -> config.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            else -> {} // 3 : sans réglage de réflexion ; 4 : sans réponse JSON imposée
        }
        return config
    }

    private val variantes = java.util.concurrent.ConcurrentHashMap<String, Int>().apply {
        prefs.variantes.split(';').forEach {
            val k = it.substringBefore('=', "")
            val v = it.substringAfter('=', "").toIntOrNull()
            if (k.isNotBlank() && v != null) put(k, v)
        }
    }

    private fun varianteDepart(modele: String): Int = (variantes[modele] ?: 0).coerceIn(0, NB_VARIANTES - 1)

    private fun retenirVariante(modele: String, variante: Int) {
        if (variantes[modele] == variante) return
        variantes[modele] = variante
        prefs.variantes = variantes.entries.joinToString(";") { "${it.key}=${it.value}" }
    }

    private fun requete(cle: String, modele: String, consigne: String, parties: JSONArray, forme: Forme): Resultat {
        var variante = varianteDepart(modele)
        var dernier = Resultat(null, Etat.ERREUR, "aucun réglage accepté", forme = forme)
        while (variante < NB_VARIANTES) {
            val r = requeteVariante(cle, modele, consigne, parties, forme, variante)
            if (r.etat == Etat.OK) {
                retenirVariante(modele, variante)
                return r
            }
            dernier = r
            // « 400 : argument invalide » = ce réglage n'est pas accepté : on essaie le suivant.
            if (!r.detail.startsWith("400")) return r
            if (r.etat == Etat.CLE_INVALIDE || r.etat == Etat.PAYS || r.etat == Etat.MODELE) return r
            variante++
        }
        // Aucun réglage accepté par ce modèle : on passe au modèle suivant.
        return dernier.copy(etat = Etat.MODELE)
    }

    private fun requeteVariante(
        cle: String,
        modele: String,
        consigne: String,
        parties: JSONArray,
        forme: Forme,
        variante: Int,
    ): Resultat {
        val config = configuration(variante)
        val corps = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", consigne))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parties)))
            .put("generationConfig", config)
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$modele:generateContent")
            .header("x-goog-api-key", cle)
            .post(corps.toString().toRequestBody(JSON))
            .build()
        try {
            client.newCall(req).execute().use { rep ->
                val texte = rep.body?.string() ?: ""
                val code = rep.code
                if (rep.isSuccessful) {
                    val sortie = texteReponse(texte) ?: return Resultat(null, Etat.ERREUR, "réponse vide", forme = forme)
                    return lireJson(sortie, forme)
                }
                val msg = try {
                    JSONObject(texte).optJSONObject("error")?.optString("message") ?: ""
                } catch (_: Exception) {
                    ""
                }
                val etat = when {
                    code == 429 -> Etat.QUOTA
                    code == 404 -> Etat.MODELE
                    code in 500..599 -> Etat.RESEAU
                    msg.contains("location", true) || msg.contains("country", true) ||
                        msg.contains("region", true) -> Etat.PAYS
                    msg.contains("API key", true) || msg.contains("API_KEY", true) ||
                        code == 401 || code == 403 -> Etat.CLE_INVALIDE
                    code == 400 && msg.contains("model", true) &&
                        (msg.contains("not found", true) || msg.contains("not supported", true)) -> Etat.MODELE
                    else -> Etat.ERREUR
                }
                return Resultat(null, etat, "$code $msg".trim().take(if (etat == Etat.QUOTA) 600 else 160), forme = forme)
            }
        } catch (e: IOException) {
            return Resultat(null, Etat.RESEAU, e.message ?: "", forme = forme)
        }
    }

    private fun contexteTexte(contexte: List<Replique>): String {
        if (contexte.isEmpty()) return ""
        val sb = StringBuilder("Répliques précédentes :\n")
        // Seulement les 4 dernières : la demande reste légère.
        for (r in contexte.takeLast(4)) {
            sb.append("Personne ").append(r.locuteur + 1).append(" : ").append(r.original.take(220))
                .append("\n  → FR : ").append(r.francais.take(220)).append('\n')
        }
        return sb.append('\n').toString()
    }

    private fun messageAudio(langue: String?, contexte: List<Replique>, locuteur: Int): String {
        val sb = StringBuilder(contexteTexte(contexte))
        sb.append("Extrait à traduire (voix probablement de la Personne ").append(locuteur + 1).append(").\n")
        if (langue != null) {
            sb.append("Langue du film indiquée : ").append(Langues.nomDetecte(langue))
                .append(" (code ").append(langue).append("), mais suis ce que tu entends.\n")
        } else {
            sb.append("Langue du film : à détecter.\n")
        }
        return sb.toString()
    }

    private fun messageTexte(texte: String, langue: String?, contexte: List<Replique>, locuteur: Int): String {
        val sb = StringBuilder(contexteTexte(contexte))
        sb.append("Réplique à traduire (Personne ").append(locuteur + 1).append(", reconnue automatiquement")
        if (langue != null) sb.append(", langue : ").append(Langues.nomDetecte(langue))
        sb.append(") :\n").append(texte)
        return sb.toString()
    }

    /** Texte de la réponse (sans les « pensées » du modèle). */
    private fun texteReponse(json: String): String? {
        val parts = JSONObject(json).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought", false)) continue
            sb.append(p.optString("text", ""))
        }
        return sb.toString().trim().ifBlank { null }
    }

    private fun lireJson(texte: String, forme: Forme): Resultat {
        val nettoye = texte.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val debut = nettoye.indexOf('{')
        val finJ = nettoye.lastIndexOf('}')
        if (debut < 0 || finJ <= debut) return Resultat(premiereLigne(nettoye), Etat.OK, forme = forme)
        return try {
            val o = JSONObject(nettoye.substring(debut, finJ + 1))
            Resultat(
                texte = o.optString("francais", "").trim().trim('"', '«', '»', ' '),
                etat = Etat.OK,
                original = o.optString("original", "").trim(),
                langue = o.optString("langue", "").trim().lowercase().take(5),
                genre = o.optString("genre", "").trim().lowercase(),
                certitude = o.optString("certitude", "").trim().lowercase(),
                forme = forme,
            )
        } catch (_: Exception) {
            Resultat(premiereLigne(nettoye), Etat.OK, forme = forme)
        }
    }

    private fun premiereLigne(t: String): String? {
        var l = t.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        if (l.startsWith("FR:", ignoreCase = true)) l = l.substring(3).trim()
        return l.trim('"', '«', '»', '“', '”', ' ').ifBlank { null }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val NB_VARIANTES = 5

        /**
         * Pour écouter le son : modèles « Flash », meilleurs pour comprendre la parole dans
         * toutes les langues (les « Lite » se trompent plus souvent de langue).
         */
        val MODELES_AUDIO = listOf(
            "gemini-flash-latest",
            "gemini-3.5-flash",
            "gemini-2.5-flash",
            "gemini-flash-lite-latest",
            "gemini-3.5-flash-lite",
            "gemini-2.5-flash-lite",
        )

        /** Pour traduire du texte : modèles « Lite », plus rapides. */
        val MODELES = listOf(
            "gemini-flash-lite-latest",
            "gemini-3.5-flash-lite",
            "gemini-3.5-flash",
            "gemini-flash-latest",
            "gemini-3.1-flash-lite",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
        )

        private const val JSON_ATTENDU =
            "Réponds UNIQUEMENT avec ce JSON : " +
                "{\"langue\":\"code ISO 639-1\",\"original\":\"phrase d'origine\",\"francais\":\"traduction\"," +
                "\"genre\":\"homme|femme|inconnu\",\"certitude\":\"haute|moyenne|basse\"}. " +
                "« certitude » dit si tu as clairement compris les paroles : mets « basse » si le son est " +
                "confus, couvert par la musique ou les bruits."

        private const val CONSIGNE_AUDIO =
            "Tu es l'interprète d'un doublage de film en direct vers le français. Tu reçois un court " +
                "extrait sonore d'un film et les répliques précédentes. " +
                "1) Reconnais la langue réellement parlée (n'importe quelle langue). Si une langue du film " +
                "t'est indiquée, c'est la plus probable : ne change que si tu l'entends clairement. " +
                "2) Transcris fidèlement ce qui est dit, mot pour mot. N'INVENTE JAMAIS de paroles : si tu " +
                "n'entends pas clairement, laisse \"francais\" vide plutôt que de deviner. " +
                "3) Traduis en français naturel et parlé, fidèle au sens et au ton (familier, ému, " +
                "ironique, en colère…), en t'aidant du contexte : qui parle à qui, tu ou vous, accords " +
                "masculin/féminin, noms propres. Garde une traduction courte, facile à dire à voix haute. " +
                "Si deux personnes parlent dans l'extrait, sépare leurs répliques par « — ». " +
                "Indique le genre probable de la voix principale. " +
                "S'il n'y a pas de parole (musique, bruit, silence), mets \"francais\" vide. " +
                "Si on parle déjà français, recopie la phrase en français. " + JSON_ATTENDU

        private const val CONSIGNE_TEXTE =
            "Tu es l'interprète d'un doublage de film en direct vers le français. La réplique vient " +
                "d'une reconnaissance vocale automatique : ponctuation absente et certains mots peuvent " +
                "être mal entendus ; déduis le mot voulu d'après le contexte au lieu de traduire mot à mot. " +
                "Traduis en français naturel et parlé, fidèle au sens et au ton, en t'aidant des répliques " +
                "précédentes (qui parle à qui, tu ou vous, accords, noms propres). Garde une traduction " +
                "courte, facile à dire à voix haute. Si la réplique n'a aucun sens (bruit), mets " +
                "\"francais\" vide. " + JSON_ATTENDU

        fun messageEtat(r: Resultat): String = when (r.etat) {
            Etat.OK -> "IA en ligne"
            Etat.PAS_DE_CLE -> "Aucune clé : collez votre clé Gemini dans l'application"
            Etat.RESEAU -> "Connexion trop faible ou coupée"
            Etat.QUOTA -> "Quota gratuit atteint pour le moment"
            Etat.CLE_INVALIDE -> "Clé refusée : vérifiez la clé collée"
            Etat.PAYS -> "Service non disponible dans votre pays"
            Etat.MODELE -> "Modèle IA introuvable"
            Etat.IGNORE -> "IA en retard"
            Etat.ERREUR -> "Erreur IA (${r.detail})"
        }
    }
}
