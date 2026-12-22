package com.francksalem.videotraducteur

import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Une réplique déjà traduite (gardée pour donner le contexte de la conversation à l'IA). */
data class Replique(val locuteur: Int, val original: String, val francais: String)

/**
 * Traduction en ligne par l'IA Gemini (clé gratuite Google AI Studio).
 *
 * Mode « audio » : l'IA écoute directement l'extrait du film → elle reconnaît la langue
 * toute seule, transcrit bien mieux que la reconnaissance hors ligne, et traduit en tenant
 * compte des répliques précédentes et de la personne qui parle.
 *
 * Les demandes passent une par une (l'ordre des répliques est respecté).
 * Les rappels [fin] arrivent sur un thread de fond.
 */
class TraducteurEnLigne(private val prefs: Prefs) {

    enum class Etat { OK, PAS_DE_CLE, RESEAU, QUOTA, CLE_INVALIDE, PAYS, MODELE, ERREUR, IGNORE }

    data class Resultat(
        val texte: String?,
        val etat: Etat,
        val detail: String = "",
        val original: String? = null,
        val langue: String? = null,
        val genre: String? = null,
    )

    private val executeur = Executors.newSingleThreadExecutor()
    private val enAttente = AtomicInteger(0)
    @Volatile
    private var pauseJusqua = 0L
    @Volatile
    private var etatPause = Etat.RESEAU

    /**
     * Fait écouter l'extrait [pcm] (16 bits mono, [frequence] Hz) à l'IA.
     * [langue] = code de la langue du film, ou null pour la détection automatique.
     */
    fun traduireAudio(
        pcm: ByteArray,
        frequence: Int,
        langue: String?,
        contexte: List<Replique>,
        locuteur: Int,
        fin: (Resultat) -> Unit,
    ) {
        val cle = prefs.cleApi.trim()
        if (cle.isEmpty()) {
            fin(Resultat(null, Etat.PAS_DE_CLE))
            return
        }
        if (SystemClock.elapsedRealtime() < pauseJusqua) {
            fin(Resultat(null, etatPause))
            return
        }
        // Si l'IA prend du retard, on ne fait pas attendre le film.
        if (enAttente.get() >= 3) {
            fin(Resultat(null, Etat.IGNORE, "en retard"))
            return
        }
        enAttente.incrementAndGet()
        executeur.execute {
            val r = try {
                val audio = EncodeurAudio.compresser(pcm, frequence)
                val parties = JSONArray()
                    .put(JSONObject().put("text", messageAudio(langue, contexte, locuteur)))
                    .put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", audio.type)
                                .put("data", Base64.encodeToString(audio.donnees, Base64.NO_WRAP))
                        )
                    )
                appeler(cle, CONSIGNE_AUDIO, parties, json = true)
            } catch (e: Exception) {
                Resultat(null, Etat.ERREUR, e.message ?: e.javaClass.simpleName)
            }
            enAttente.decrementAndGet()
            fin(r)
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
            val r = try {
                val parties = JSONArray().put(
                    JSONObject().put(
                        "text",
                        "Réplique à traduire :\nEN: Hey, are you really gonna let him walk away from the team?"
                    )
                )
                appeler(cle, CONSIGNE_TEXTE, parties, json = false)
            } catch (e: Exception) {
                Resultat(null, Etat.ERREUR, e.message ?: e.javaClass.simpleName)
            }
            fin(r)
        }
    }

    fun fermer() {
        executeur.shutdownNow()
    }

    // -------------------------------------------------------------------------------------

    private fun appeler(cle: String, consigne: String, parties: JSONArray, json: Boolean): Resultat {
        val modeles = (listOf(prefs.modele) + MODELES).filter { it.isNotBlank() }.distinct()
        var dernier = Resultat(null, Etat.ERREUR, "aucun modèle")
        for (m in modeles) {
            val r = requete(cle, m, consigne, parties, json)
            if (r.etat == Etat.OK) {
                if (prefs.modele != m) prefs.modele = m
                return r
            }
            dernier = r
            // Autre modèle seulement si celui-ci n'existe plus ou n'a plus de quota.
            if (r.etat != Etat.MODELE && r.etat != Etat.QUOTA) break
        }
        when (dernier.etat) {
            Etat.QUOTA -> pause(60_000, Etat.QUOTA)
            Etat.RESEAU -> pause(15_000, Etat.RESEAU)
            else -> {}
        }
        return dernier
    }

    private fun pause(ms: Long, etat: Etat) {
        etatPause = etat
        pauseJusqua = SystemClock.elapsedRealtime() + ms
    }

    private fun requete(cle: String, modele: String, consigne: String, parties: JSONArray, json: Boolean): Resultat {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modele:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 8_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", cle)

            val config = JSONObject().put("temperature", 0.2).put("maxOutputTokens", 1024)
            if (json) config.put("responseMimeType", "application/json")
            val corps = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", consigne))))
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parties)))
                .put("generationConfig", config)
            conn.outputStream.use { it.write(corps.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val flux = if (code in 200..299) conn.inputStream else conn.errorStream
            val reponse = flux?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

            if (code in 200..299) {
                val texte = texteReponse(reponse) ?: return Resultat(null, Etat.ERREUR, "réponse vide")
                return if (json) lireJson(texte) else Resultat(premiereLigne(texte), Etat.OK)
            }
            val msg = try {
                JSONObject(reponse).optJSONObject("error")?.optString("message") ?: ""
            } catch (_: Exception) {
                ""
            }
            val etat = when {
                code == 429 -> Etat.QUOTA
                code == 404 -> Etat.MODELE
                msg.contains("location", true) || msg.contains("country", true) ||
                    msg.contains("region", true) -> Etat.PAYS
                msg.contains("API key", true) || msg.contains("API_KEY", true) ||
                    code == 401 || code == 403 -> Etat.CLE_INVALIDE
                code == 400 && msg.contains("model", true) &&
                    (msg.contains("not found", true) || msg.contains("not supported", true)) -> Etat.MODELE
                else -> Etat.ERREUR
            }
            return Resultat(null, etat, "$code $msg".trim().take(160))
        } catch (e: IOException) {
            return Resultat(null, Etat.RESEAU, e.message ?: "")
        } finally {
            conn.disconnect()
        }
    }

    private fun messageAudio(langue: String?, contexte: List<Replique>, locuteur: Int): String {
        val sb = StringBuilder()
        if (contexte.isNotEmpty()) {
            sb.append("Répliques précédentes :\n")
            for (r in contexte) {
                sb.append("Personne ").append(r.locuteur + 1).append(" : ").append(r.original)
                    .append("\n  → FR : ").append(r.francais).append('\n')
            }
            sb.append('\n')
        }
        sb.append("Extrait à traduire (voix probablement de la Personne ").append(locuteur + 1).append(").\n")
        if (langue != null) {
            sb.append("Langue du film indiquée : ").append(Langues.nomDetecte(langue))
                .append(" (code ").append(langue).append("), mais suis ce que tu entends.\n")
        } else {
            sb.append("Langue du film : à détecter.\n")
        }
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

    private fun lireJson(texte: String): Resultat {
        val nettoye = texte.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val debut = nettoye.indexOf('{')
        val finJ = nettoye.lastIndexOf('}')
        if (debut < 0 || finJ <= debut) return Resultat(premiereLigne(nettoye), Etat.OK)
        return try {
            val o = JSONObject(nettoye.substring(debut, finJ + 1))
            Resultat(
                texte = o.optString("francais", "").trim().trim('"', '«', '»', ' '),
                etat = Etat.OK,
                original = o.optString("original", "").trim(),
                langue = o.optString("langue", "").trim().lowercase().take(5),
                genre = o.optString("genre", "").trim().lowercase(),
            )
        } catch (_: Exception) {
            Resultat(premiereLigne(nettoye), Etat.OK)
        }
    }

    private fun premiereLigne(t: String): String? {
        var l = t.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        if (l.startsWith("FR:", ignoreCase = true)) l = l.substring(3).trim()
        return l.trim('"', '«', '»', '“', '”', ' ').ifBlank { null }
    }

    companion object {
        /** Modèles essayés dans l'ordre (le premier qui marche est retenu). */
        val MODELES = listOf(
            "gemini-flash-lite-latest",
            "gemini-3.5-flash-lite",
            "gemini-3.5-flash",
            "gemini-flash-latest",
            "gemini-3.1-flash-lite",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
        )

        private const val CONSIGNE_AUDIO =
            "Tu es l'interprète d'un doublage de film en direct vers le français. Tu reçois un court " +
                "extrait sonore d'un film et les répliques précédentes. " +
                "1) Reconnais la langue parlée (n'importe quelle langue). " +
                "2) Transcris fidèlement ce qui est dit. " +
                "3) Traduis en français naturel et parlé, fidèle au sens et au ton (familier, ému, " +
                "ironique, en colère…), en t'aidant du contexte : qui parle à qui, tu ou vous, accords " +
                "masculin/féminin, noms propres. " +
                "Si deux personnes parlent dans l'extrait, sépare leurs répliques par « — ». " +
                "Indique le genre probable de la voix principale. " +
                "S'il n'y a pas de parole (musique, bruit, silence), mets \"francais\" vide. " +
                "Si on parle déjà français, recopie la phrase en français. " +
                "Réponds UNIQUEMENT avec ce JSON : " +
                "{\"langue\":\"code ISO 639-1\",\"original\":\"transcription\",\"francais\":\"traduction\"," +
                "\"genre\":\"homme|femme|inconnu\"}"

        private const val CONSIGNE_TEXTE =
            "Tu es l'interprète d'un doublage de film en direct vers le français. Traduis la réplique " +
                "en français naturel et parlé, fidèle au sens et au ton. Réponds seulement par la " +
                "traduction française, sur une seule ligne, sans guillemets ni commentaire."

        fun messageEtat(r: Resultat): String = when (r.etat) {
            Etat.OK -> "IA en ligne"
            Etat.PAS_DE_CLE -> "Aucune clé : collez votre clé Gemini dans l'application"
            Etat.RESEAU -> "Pas de connexion internet"
            Etat.QUOTA -> "Quota gratuit atteint pour le moment"
            Etat.CLE_INVALIDE -> "Clé refusée : vérifiez la clé collée"
            Etat.PAYS -> "Service non disponible dans votre pays"
            Etat.MODELE -> "Modèle IA introuvable"
            Etat.IGNORE -> "IA en retard"
            Etat.ERREUR -> "Erreur IA (${r.detail})"
        }
    }
}
