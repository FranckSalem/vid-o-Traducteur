package com.francksalem.videotraducteur

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Interprète en direct : Gemini Live Translate (interprétation simultanée).
 *
 * Le son du film part EN CONTINU (morceaux de 100 ms) par une connexion WebSocket. Gemini
 * renvoie au fil de l'eau :
 *  - la voix française (son 24 kHz, qui imite la voix des acteurs),
 *  - le texte français (sous-titres),
 *  - le texte d'origine avec sa langue (détectée tout seul).
 * Rien n'est découpé ni trié : tout ce qui est dit est interprété, dans l'ordre.
 *
 * La connexion est refaite toute seule (Google la coupe environ toutes les 10 minutes) ;
 * pendant la reconnexion, le son est gardé (4 s) puis envoyé.
 */
class InterpreteDirect(private val prefs: Prefs, private val ecouteur: Ecouteur) {

    enum class Etat { CONNEXION, PRET, RECONNEXION, LENT, INDISPONIBLE }

    interface Ecouteur {
        fun surEtat(etat: Etat, detail: String?)
        fun surOriginal(texte: String, langue: String?)
        fun surTraduction(texte: String)
        fun surVoix(pcm: ByteArray)
        fun surFinTour()
    }

    /** Ce qu'une erreur de Google veut dire pour nous. */
    enum class Classe { VARIANTE, MODELE, CLE, PAYS, QUOTA, RESEAU, AUTRE }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val planif = Executors.newSingleThreadScheduledExecutor()

    private inner class Connexion(val numero: Int, val modele: String, val variante: Int) {
        var ws: WebSocket? = null
        @Volatile var pret = false
        val finie = AtomicBoolean(false)
    }

    @Volatile private var actif = false
    @Volatile private var courante: Connexion? = null
    private var numero = 0
    private var indexModele = 0
    private var variante = 0
    private var echecsDeSuite = 0
    private var echecsModele = 0

    /** Son reçu pendant la (re)connexion : envoyé dès que Gemini est prêt. */
    private val enAttente = ArrayDeque<Pair<Int, ByteArray>>()
    private var octetsEnAttente = 0
    private val verrou = Any()

    @Volatile private var economieJusqua = 0L
    @Volatile private var dernierLent = 0L

    private val modeles: List<String> =
        (listOf(prefs.modeleDirect) + MODELES).filter { it.isNotBlank() }.distinct()

    fun demarrer() {
        actif = true
        indexModele = 0
        variante = if (prefs.modeleDirect == modeles.first()) prefs.varianteDirect.coerceIn(0, NB_VARIANTES - 1) else 0
        ecouteur.surEtat(Etat.CONNEXION, null)
        connecter()
    }

    fun arreter() {
        actif = false
        courante?.let { c ->
            c.finie.set(true)
            try {
                c.ws?.close(1000, "fin")
            } catch (_: Exception) {
            }
        }
        courante = null
        planif.shutdownNow()
        try {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        } catch (_: Exception) {
        }
    }

    /** Économie de données : son envoyé en 8 kHz (qualité téléphone) au lieu de 16 kHz. */
    private fun economie(): Boolean = when (prefs.qualiteEnLigne) {
        Prefs.QUALITE_ECONOMIE -> true
        Prefs.QUALITE_MAX -> false
        else -> SystemClock.elapsedRealtime() < economieJusqua
    }

    /**
     * Envoie 100 ms de son du film ([n] octets, 16 bits mono, [frequence] Hz).
     * Appelé par le fil de capture : ne bloque jamais.
     */
    fun envoyer(b: ByteArray, n: Int, frequence: Int) {
        if (!actif) return
        val taux = if (economie()) 8_000 else 16_000
        val morceau = reechantillonner(b, n, frequence, taux)
        val c = courante
        val ws = c?.ws
        if (c == null || ws == null || !c.pret) {
            garder(taux, morceau)
            return
        }
        val file = ws.queueSize()
        if (file > 1_500_000) {
            // Connexion trop lente : le son n'arrive pas à partir, on saute ce morceau.
            val t = SystemClock.elapsedRealtime()
            economieJusqua = t + 60_000
            if (t - dernierLent > 15_000) {
                dernierLent = t
                ecouteur.surEtat(Etat.LENT, null)
            }
            return
        }
        if (file > 160_000) economieJusqua = SystemClock.elapsedRealtime() + 45_000
        ws.send(messageAudio(morceau, taux))
    }

    private fun garder(taux: Int, morceau: ByteArray) {
        synchronized(verrou) {
            enAttente.addLast(Pair(taux, morceau))
            octetsEnAttente += morceau.size
            // 4 secondes maximum (à 16 kHz : 128 000 octets)
            while (octetsEnAttente > 128_000 && enAttente.isNotEmpty()) {
                octetsEnAttente -= enAttente.removeFirst().second.size
            }
        }
    }

    private fun viderAttente(ws: WebSocket) {
        synchronized(verrou) {
            while (enAttente.isNotEmpty()) {
                val (taux, m) = enAttente.removeFirst()
                ws.send(messageAudio(m, taux))
            }
            octetsEnAttente = 0
        }
    }

    // -------------------------------------------------------------------------------------
    // Connexion
    // -------------------------------------------------------------------------------------

    private fun connecter() {
        if (!actif) return
        val cle = prefs.cleApi.trim()
        if (cle.isEmpty()) {
            ecouteur.surEtat(Etat.INDISPONIBLE, "pas de clé")
            return
        }
        val c = Connexion(++numero, modeles[indexModele], variante)
        courante = c
        c.ws = client.newWebSocket(requete(cle), Auditeur(c))
        // Pas de réponse de Google en 12 s : on recommence.
        plusTard({
            if (actif && courante === c && !c.pret && !c.finie.get()) {
                fermee(c, -1, "pas de réponse")
                try {
                    c.ws?.cancel()
                } catch (_: Exception) {
                }
            }
        }, 12_000L)
    }

    private inner class Auditeur(private val c: Connexion) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(configuration(c.modele, c.variante).toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) = traiter(c, webSocket, text)

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = traiter(c, webSocket, bytes.utf8())

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(1000, null)
            } catch (_: Exception) {
            }
            fermee(c, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fermee(c, code, reason)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = response?.let { r ->
                val corps = try {
                    r.body?.string().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                "${r.code} ${r.message} $corps"
            } ?: (t.message ?: t.javaClass.simpleName)
            fermee(c, response?.code ?: -1, detail)
        }
    }

    private fun traiter(c: Connexion, ws: WebSocket, texte: String) {
        if (!actif || courante !== c) return
        val o = try {
            JSONObject(texte)
        } catch (_: Exception) {
            return
        }
        if (o.has("setupComplete")) {
            c.pret = true
            echecsDeSuite = 0
            echecsModele = 0
            if (prefs.modeleDirect != c.modele) prefs.modeleDirect = c.modele
            if (prefs.varianteDirect != c.variante) prefs.varianteDirect = c.variante
            viderAttente(ws)
            ecouteur.surEtat(Etat.PRET, c.modele)
            return
        }
        o.optJSONObject("serverContent")?.let { sc ->
            sc.optJSONObject("inputTranscription")?.let { t ->
                val txt = t.optString("text", "")
                val langue = t.optString("languageCode", "").ifBlank { null }
                if (txt.isNotEmpty() || langue != null) ecouteur.surOriginal(txt, langue)
            }
            sc.optJSONObject("outputTranscription")?.let { t ->
                val txt = t.optString("text", "")
                if (txt.isNotEmpty()) ecouteur.surTraduction(txt)
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val d = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val data = d.optString("data", "")
                    if (data.isEmpty()) continue
                    try {
                        ecouteur.surVoix(Base64.decode(data, Base64.DEFAULT))
                    } catch (e: Exception) {
                        Log.w(TAG, "audio", e)
                    }
                }
            }
            if (sc.optBoolean("turnComplete") || sc.optBoolean("generationComplete")) ecouteur.surFinTour()
        }
        if (o.has("goAway")) {
            // Google va couper bientôt : on prépare la suite (la reconnexion se fera à la coupure).
            Log.i(TAG, "goAway ${o.optJSONObject("goAway")}")
        }
    }

    private fun fermee(c: Connexion, code: Int, raison: String) {
        if (!c.finie.compareAndSet(false, true)) return
        if (!actif || courante !== c) return
        Log.w(TAG, "connexion fermée ($code) $raison — modèle ${c.modele}, variante ${c.variante}, prête ${c.pret}")
        val classe = classer(code, raison)

        if (c.pret) {
            // Coupure normale (limite de durée de Google) ou réseau : on repart tout de suite.
            when (classe) {
                Classe.CLE -> return ecouteur.surEtat(Etat.INDISPONIBLE, "clé refusée")
                Classe.QUOTA -> if (!modeleSuivant()) return ecouteur.surEtat(Etat.INDISPONIBLE, "quota gratuit atteint")
                else -> {}
            }
            ecouteur.surEtat(Etat.RECONNEXION, null)
            plusTard({ connecter() }, 300L)
            return
        }

        // La connexion n'a jamais été prête : on cherche ce qui ne va pas.
        when (classe) {
            Classe.CLE -> return ecouteur.surEtat(Etat.INDISPONIBLE, "clé refusée")
            Classe.PAYS -> return ecouteur.surEtat(Etat.INDISPONIBLE, "pas disponible dans votre pays")
            Classe.VARIANTE -> {
                if (variante + 1 < NB_VARIANTES) {
                    variante++
                } else if (!modeleSuivant()) {
                    return ecouteur.surEtat(Etat.INDISPONIBLE, "réglages refusés par Google")
                }
            }
            Classe.MODELE, Classe.QUOTA -> if (!modeleSuivant()) {
                return ecouteur.surEtat(
                    Etat.INDISPONIBLE,
                    if (classe == Classe.QUOTA) "quota gratuit atteint" else "modèle pas encore ouvert à votre clé",
                )
            }
            Classe.RESEAU, Classe.AUTRE -> {
                echecsDeSuite++
                echecsModele++
                if (classe == Classe.AUTRE && echecsModele >= 3 && !modeleSuivant()) {
                    return ecouteur.surEtat(Etat.INDISPONIBLE, raison.take(80).ifBlank { "erreur $code" })
                }
                if (echecsDeSuite >= 8) {
                    return ecouteur.surEtat(Etat.INDISPONIBLE, "connexion impossible")
                }
            }
        }
        ecouteur.surEtat(Etat.RECONNEXION, null)
        val attente = when {
            classe == Classe.VARIANTE || classe == Classe.MODELE -> 100L
            else -> (500L shl (echecsDeSuite - 1).coerceIn(0, 5)).coerceAtMost(10_000L)
        }
        plusTard({ connecter() }, attente)
    }

    private fun plusTard(action: () -> Unit, ms: Long) {
        if (!actif) return
        try {
            planif.schedule(Runnable {
                try {
                    action()
                } catch (e: Exception) {
                    Log.w(TAG, "tâche", e)
                }
            }, ms, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // arrêt en cours
        }
    }

    private fun modeleSuivant(): Boolean {
        if (indexModele + 1 >= modeles.size) return false
        indexModele++
        variante = 0
        echecsModele = 0
        return true
    }

    // -------------------------------------------------------------------------------------
    // Test de la clé (bouton « Tester »)
    // -------------------------------------------------------------------------------------

    /**
     * Ouvre une connexion d'essai (sans envoyer de son) : renvoie le modèle qui marche,
     * ou null et la raison. Bloquant : à appeler hors du fil principal.
     */
    fun tester(): Pair<String?, String> {
        val cle = prefs.cleApi.trim()
        if (cle.isEmpty()) return Pair(null, "pas de clé")
        var raison = "aucun modèle"
        for (m in modeles) {
            var v = if (m == prefs.modeleDirect) prefs.varianteDirect.coerceIn(0, NB_VARIANTES - 1) else 0
            while (v < NB_VARIANTES) {
                val (ok, code, detail) = essayer(cle, m, v)
                if (ok) {
                    prefs.modeleDirect = m
                    prefs.varianteDirect = v
                    return Pair(m, "")
                }
                raison = detail
                when (classer(code, detail)) {
                    Classe.VARIANTE -> v++
                    Classe.MODELE, Classe.QUOTA, Classe.AUTRE -> v = NB_VARIANTES // modèle suivant
                    Classe.CLE -> return Pair(null, "clé refusée")
                    Classe.PAYS -> return Pair(null, "pas disponible dans votre pays")
                    Classe.RESEAU -> return Pair(null, "pas de connexion ($detail)")
                }
            }
        }
        return Pair(null, raison.take(120))
    }

    private fun essayer(cle: String, modele: String, v: Int): Triple<Boolean, Int, String> {
        val fini = CountDownLatch(1)
        var ok = false
        var code = -1
        var detail = "pas de réponse"
        val ws = client.newWebSocket(requete(cle), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(configuration(modele, v).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) = lu(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = lu(webSocket, bytes.utf8())

            private fun lu(webSocket: WebSocket, t: String) {
                if (t.contains("setupComplete")) {
                    ok = true
                    webSocket.close(1000, "test")
                    fini.countDown()
                }
            }

            override fun onClosing(webSocket: WebSocket, c: Int, reason: String) {
                code = c
                detail = reason.ifBlank { "fermeture $c" }
                fini.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                code = response?.code ?: -1
                detail = response?.let {
                    "${it.code} ${it.message} " + try {
                        it.body?.string().orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                } ?: (t.message ?: t.javaClass.simpleName)
                fini.countDown()
            }
        })
        fini.await(12, TimeUnit.SECONDS)
        try {
            ws.cancel()
        } catch (_: Exception) {
        }
        return Triple(ok, code, detail)
    }

    // -------------------------------------------------------------------------------------

    private fun requete(cle: String): Request =
        Request.Builder()
            .url(ADRESSE + "?key=" + URLEncoder.encode(cle, "UTF-8"))
            .build()

    /**
     * Message de départ. La documentation place tout dans « generationConfig » ; on garde
     * deux autres placements en réserve au cas où Google refuserait le premier.
     */
    private fun configuration(modele: String, v: Int): JSONObject {
        val traduction = JSONObject()
            .put("targetLanguageCode", "fr")
            // false : si le film parle déjà français, l'interprète se tait.
            .put("echoTargetLanguage", false)
        val gen = JSONObject().put("responseModalities", org.json.JSONArray().put("AUDIO"))
        val setup = JSONObject().put("model", "models/$modele")
        when (v) {
            0 -> {
                gen.put("inputAudioTranscription", JSONObject())
                gen.put("outputAudioTranscription", JSONObject())
                gen.put("translationConfig", traduction)
            }
            1 -> {
                gen.put("translationConfig", traduction)
                setup.put("inputAudioTranscription", JSONObject())
                setup.put("outputAudioTranscription", JSONObject())
            }
            else -> {
                setup.put("translationConfig", traduction)
                setup.put("inputAudioTranscription", JSONObject())
                setup.put("outputAudioTranscription", JSONObject())
            }
        }
        setup.put("generationConfig", gen)
        return JSONObject().put("setup", setup)
    }

    companion object {
        private const val TAG = "InterpreteDirect"
        private const val ADRESSE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val NB_VARIANTES = 3

        /** Modèles d'interprétation simultanée, du plus récent au plus ancien. */
        val MODELES = listOf(
            "gemini-4-live-translate",
            "gemini-3.5-live-translate-preview",
        )

        fun classer(code: Int, raison: String): Classe {
            val r = raison.lowercase()
            return when {
                r.contains("api key") || r.contains("api_key") || r.contains("unauthenticated") ||
                    r.contains("permission") || code == 401 || code == 403 -> Classe.CLE
                r.contains("location") || r.contains("country") || r.contains("region") -> Classe.PAYS
                r.contains("quota") || r.contains("resource_exhausted") || r.contains("resource exhausted") ||
                    r.contains("rate limit") || code == 429 -> Classe.QUOTA
                (r.contains("model") || r.contains("modèle")) &&
                    (r.contains("not found") || r.contains("not supported") || r.contains("unsupported") ||
                        r.contains("does not exist") || r.contains("not available")) -> Classe.MODELE
                code == 404 -> Classe.MODELE
                r.contains("unknown name") || r.contains("invalid json") || r.contains("cannot find field") ||
                    r.contains("invalid argument") || r.contains("invalid_argument") || r.contains("invalid value") ||
                    code == 1007 || code == 400 -> Classe.VARIANTE
                code == -1 || r.contains("timeout") || r.contains("unable to resolve") ||
                    r.contains("failed to connect") || r.contains("reset") || r.contains("pas de réponse") ||
                    r.contains("software caused") || r.contains("unexpected end") -> Classe.RESEAU
                else -> Classe.AUTRE
            }
        }

        private fun messageAudio(pcm: ByteArray, taux: Int): String =
            "{\"realtimeInput\":{\"audio\":{\"data\":\"" + Base64.encodeToString(pcm, Base64.NO_WRAP) +
                "\",\"mimeType\":\"audio/pcm;rate=" + taux + "\"}}}"

        /** Change la fréquence d'un son 16 bits mono (interpolation linéaire). */
        fun reechantillonner(b: ByteArray, n: Int, depuis: Int, vers: Int): ByteArray {
            val nb = n / 2
            if (depuis == vers) return b.copyOf(nb * 2)
            val sortie = (nb.toLong() * vers / depuis).toInt().coerceAtLeast(1)
            val r = ByteArray(sortie * 2)
            val pas = depuis.toDouble() / vers
            for (i in 0 until sortie) {
                val pos = i * pas
                val j = pos.toInt().coerceAtMost(nb - 1)
                val k = (j + 1).coerceAtMost(nb - 1)
                val f = pos - j
                val a = ((b[2 * j].toInt() and 0xFF) or (b[2 * j + 1].toInt() shl 8))
                val c = ((b[2 * k].toInt() and 0xFF) or (b[2 * k + 1].toInt() shl 8))
                // Réduction de fréquence : moyenne avec le voisin pour limiter le crénelage.
                val v = if (vers < depuis) ((a + c) / 2) else (a + (c - a) * f).toInt()
                r[2 * i] = (v and 0xFF).toByte()
                r[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return r
        }
    }
}
