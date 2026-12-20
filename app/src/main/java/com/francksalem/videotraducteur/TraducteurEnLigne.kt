package com.francksalem.videotraducteur

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Traduction en ligne par l'IA Gemini (clé gratuite Google AI Studio).
 *
 * Contrairement à la traduction hors ligne (mot à mot), l'IA reçoit les répliques
 * précédentes : elle garde le sens de la conversation, le ton, le tutoiement/vouvoiement,
 * et corrige les mots mal entendus par la reconnaissance vocale.
 *
 * Les demandes passent une par une (l'ordre des répliques est respecté).
 * Les rappels [fin] arrivent sur un thread de fond.
 */
class TraducteurEnLigne(private val prefs: Prefs) {

    enum class Etat { OK, PAS_DE_CLE, RESEAU, QUOTA, CLE_INVALIDE, PAYS, MODELE, ERREUR, IGNORE }

    data class Resultat(val texte: String?, val etat: Etat, val detail: String = "")

    private val executeur = Executors.newSingleThreadExecutor()
    private val enAttente = AtomicInteger(0)
    @Volatile
    private var pauseJusqua = 0L
    @Volatile
    private var etatPause = Etat.RESEAU

    /** Traduit la réplique [en] en tenant compte des répliques précédentes [contexte] (EN, FR). */
    fun traduire(en: String, contexte: List<Pair<String, String>>, fin: (Resultat) -> Unit) {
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
        if (enAttente.get() >= 2) {
            fin(Resultat(null, Etat.IGNORE, "en retard"))
            return
        }
        enAttente.incrementAndGet()
        executeur.execute {
            val r = try {
                appeler(cle, en, contexte)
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
                appeler(cle, "Hey, are you really gonna let him walk away from the team?", emptyList())
            } catch (e: Exception) {
                Resultat(null, Etat.ERREUR, e.message ?: e.javaClass.simpleName)
            }
            fin(r)
        }
    }

    fun fermer() {
        executeur.shutdownNow()
    }

    private fun appeler(cle: String, en: String, contexte: List<Pair<String, String>>): Resultat {
        val modeles = (listOf(prefs.modele) + MODELES).filter { it.isNotBlank() }.distinct()
        var dernier = Resultat(null, Etat.ERREUR, "aucun modèle")
        for (m in modeles) {
            val r = requete(cle, m, en, contexte)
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

    private fun requete(cle: String, modele: String, en: String, contexte: List<Pair<String, String>>): Resultat {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modele:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 6_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", cle)

            val corps = JSONObject()
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", CONSIGNE)))
                )
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", message(en, contexte))))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject().put("temperature", 0.2).put("maxOutputTokens", 512)
                )
            conn.outputStream.use { it.write(corps.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val flux = if (code in 200..299) conn.inputStream else conn.errorStream
            val reponse = flux?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

            if (code in 200..299) {
                val fr = extraire(reponse) ?: return Resultat(null, Etat.ERREUR, "réponse vide")
                return Resultat(fr, Etat.OK)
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

    private fun message(en: String, contexte: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        if (contexte.isNotEmpty()) {
            sb.append("Répliques précédentes :\n")
            for ((e, f) in contexte) sb.append("EN: ").append(e).append("\nFR: ").append(f).append('\n')
            sb.append('\n')
        }
        sb.append("Réplique à traduire :\nEN: ").append(en)
        return sb.toString()
    }

    private fun extraire(json: String): String? {
        val o = JSONObject(json)
        val parts = o.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought", false)) continue
            sb.append(p.optString("text", ""))
        }
        var t = sb.toString().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        if (t.startsWith("FR:", ignoreCase = true)) t = t.substring(3).trim()
        t = t.trim('"', '«', '»', '“', '”', ' ')
        return t.ifBlank { null }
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

        private const val CONSIGNE =
            "Tu es l'interprète d'un doublage de film en direct, de l'anglais vers le français. " +
                "Les répliques anglaises viennent d'une reconnaissance vocale automatique : la ponctuation " +
                "manque et certains mots peuvent être mal entendus. Traduis UNIQUEMENT la dernière réplique, " +
                "en français naturel et parlé, fidèle au sens et au ton (familier, ému, ironique, en colère…). " +
                "Sers-toi des répliques précédentes pour comprendre le contexte, les pronoms et le choix " +
                "entre tu et vous. Si un mot semble mal reconnu, déduis le mot voulu d'après le contexte " +
                "au lieu de le traduire mot à mot. Garde les noms propres. Réponds seulement par la " +
                "traduction française, sur une seule ligne, sans guillemets ni commentaire. Si la réplique " +
                "n'est que du bruit ou n'a aucun sens, réponds uniquement : -"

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
