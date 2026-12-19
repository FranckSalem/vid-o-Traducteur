package com.francksalem.videotraducteur

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Voix française « renforcée ».
 *
 * 1. Le texte est synthétisé dans un petit fichier, puis joué par l'application elle-même
 *    avec un amplificateur (LoudnessEnhancer) → la voix parle plus fort que le film.
 * 2. Si cette méthode échoue sur le téléphone, on bascule automatiquement sur la
 *    lecture directe par le moteur de synthèse vocale.
 *
 * La voix est jouée comme un média normal (même volume que le film), mais marquée
 * « ne pas capturer » : l'application ne réécoute jamais sa propre voix.
 * Toutes les méthodes publiques s'appellent depuis le thread principal.
 */
class VoixFrancaise(
    private val ctx: Context,
    private val prefs: Prefs,
    private val surDebut: () -> Unit = {},
    private val surFin: () -> Unit = {},
    private val surErreur: (String) -> Unit = {},
    private val surPret: (String) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val dossier = File(ctx.cacheDir, "voix")
    private var tts: TextToSpeech? = null
    private var pret = false
    private var moteur = ""

    /** true = lecture directe par le moteur (si la méthode « fichier » ne marche pas). */
    private var modeDirect = false

    private val enSynthese = LinkedHashMap<String, Pair<File, String>>()
    private val enDirect = HashSet<String>()
    private val aJouer = ArrayDeque<File>()
    private var lecteur: MediaPlayer? = null
    private var amplificateur: LoudnessEnhancer? = null
    private var compteur = 0
    private var parle = false

    private val attributs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        .build()

    fun demarrer() {
        dossier.mkdirs()
        dossier.listFiles()?.forEach { it.delete() }
        // Le moteur Google a presque toujours une voix française ; sinon moteur par défaut.
        val google = "com.google.android.tts"
        val aGoogle = try {
            ctx.packageManager.getPackageInfo(google, 0)
            true
        } catch (_: Exception) {
            false
        }
        moteur = if (aGoogle) google else ""
        val ecouteur = TextToSpeech.OnInitListener { statut -> main.post { configurer(statut) } }
        tts = if (aGoogle) TextToSpeech(ctx, ecouteur, google) else TextToSpeech(ctx, ecouteur)
    }

    private fun configurer(statut: Int) {
        val t = tts
        if (statut != TextToSpeech.SUCCESS || t == null) {
            surErreur("Synthèse vocale indisponible sur ce téléphone.")
            return
        }
        if (moteur.isBlank()) moteur = t.defaultEngine ?: ""
        var r = t.setLanguage(Locale.FRANCE)
        if (r < 0) r = t.setLanguage(Locale.FRENCH)
        pret = r >= 0
        t.setAudioAttributes(attributs)
        t.setSpeechRate(prefs.debit)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { termine(utteranceId, true) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { termine(utteranceId, false) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { termine(utteranceId, false) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { termine(utteranceId, false, arretVolontaire = true) }
            }
        })
        if (pret) {
            surPret("Voix française prête (moteur : ${nomMoteur()})")
        } else {
            surErreur("Voix française absente sur le moteur ${nomMoteur()} : touchez « Choisir / installer la voix française ».")
        }
    }

    private fun nomMoteur(): String = when {
        moteur.contains("google") -> "Google"
        moteur.contains("samsung") || moteur.contains("SMT") -> "Samsung"
        moteur.isBlank() -> "inconnu"
        else -> moteur
    }

    /** Dit le texte. [forcer] = même si la voix est coupée dans les réglages (bouton de test). */
    fun parler(texte: String, forcer: Boolean = false) {
        val t = tts ?: return
        if (!pret) return
        if (!prefs.voix && !forcer) return
        // Si la voix prend du retard sur le film, on saute les phrases en attente.
        if (enSynthese.size + aJouer.size + enDirect.size >= 2) viderAttente()
        val id = "phrase${compteur++}"
        if (modeDirect) {
            parlerDirect(texte, id)
            return
        }
        val f = File(dossier, "$id.wav")
        enSynthese[id] = Pair(f, texte)
        val r = try {
            t.synthesizeToFile(texte, Bundle(), f, id)
        } catch (e: Exception) {
            Log.w(TAG, "synthesizeToFile", e)
            TextToSpeech.ERROR
        }
        if (r != TextToSpeech.SUCCESS) {
            enSynthese.remove(id)
            basculerDirect("synthèse en fichier refusée")
            parlerDirect(texte, id)
            return
        }
        signalerDebut()
    }

    private fun parlerDirect(texte: String, id: String) {
        val t = tts ?: return
        enDirect.add(id)
        val r = t.speak(texte, TextToSpeech.QUEUE_ADD, null, id)
        if (r != TextToSpeech.SUCCESS) {
            enDirect.remove(id)
            surErreur("La voix n'a pas pu parler (erreur du moteur ${nomMoteur()}).")
            return
        }
        signalerDebut()
    }

    private fun basculerDirect(raison: String) {
        if (!modeDirect) {
            Log.w(TAG, "Passage en lecture directe : $raison")
            modeDirect = true
        }
    }

    private fun termine(id: String?, ok: Boolean, arretVolontaire: Boolean = false) {
        if (id == null) return
        if (enDirect.remove(id)) {
            if (!ok && !arretVolontaire) surErreur("Le moteur de voix ${nomMoteur()} a signalé une erreur.")
            verifierFin()
            return
        }
        val entree = enSynthese.remove(id)
        if (entree == null) {
            File(dossier, "$id.wav").delete() // phrase sautée entre-temps
            return
        }
        val (f, texte) = entree
        if (!ok || !f.exists() || f.length() < 100) {
            f.delete()
            if (!arretVolontaire) {
                basculerDirect("fichier de voix vide")
                parlerDirect(texte, id)
            } else {
                verifierFin()
            }
            return
        }
        aJouer.addLast(f)
        jouerSuivant()
    }

    private fun jouerSuivant() {
        if (lecteur != null) return
        val f = aJouer.removeFirstOrNull()
        if (f == null) {
            verifierFin()
            return
        }
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(attributs)
            mp.setDataSource(f.absolutePath)
            mp.prepare()
            mp.setVolume(1f, 1f)
            amplificateur = try {
                LoudnessEnhancer(mp.audioSessionId).also {
                    it.setTargetGain(prefs.forceVoix * 100)
                    it.setEnabled(true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "amplificateur indisponible", e)
                null
            }
            mp.setOnCompletionListener { finLecture(f) }
            mp.setOnErrorListener { _, quoi, extra ->
                Log.w(TAG, "MediaPlayer erreur $quoi/$extra")
                finLecture(f)
                true
            }
            lecteur = mp
            mp.start()
        } catch (e: Exception) {
            Log.w(TAG, "lecture du fichier de voix", e)
            f.delete()
            libererLecteur()
            basculerDirect("lecture du fichier impossible")
            jouerSuivant()
        }
    }

    private fun finLecture(f: File) {
        libererLecteur()
        f.delete()
        jouerSuivant()
    }

    private fun libererLecteur() {
        try {
            amplificateur?.release()
        } catch (_: Exception) {
        }
        amplificateur = null
        try {
            lecteur?.release()
        } catch (_: Exception) {
        }
        lecteur = null
    }

    private fun viderAttente() {
        if (enSynthese.isNotEmpty() || enDirect.isNotEmpty()) {
            tts?.stop()
            enSynthese.values.forEach { it.first.delete() }
            enSynthese.clear()
            enDirect.clear()
        }
        aJouer.forEach { it.delete() }
        aJouer.clear()
    }

    private fun signalerDebut() {
        if (!parle) {
            parle = true
            surDebut()
        }
    }

    private fun verifierFin() {
        if (parle && lecteur == null && aJouer.isEmpty() && enSynthese.isEmpty() && enDirect.isEmpty()) {
            parle = false
            surFin()
        }
    }

    /** Coupe immédiatement la voix. */
    fun taire() {
        viderAttente()
        try {
            lecteur?.stop()
        } catch (_: Exception) {
        }
        libererLecteur()
        verifierFin()
    }

    fun changerDebit() {
        tts?.setSpeechRate(prefs.debit)
    }

    fun changerForce() {
        try {
            amplificateur?.setTargetGain(prefs.forceVoix * 100)
        } catch (_: Exception) {
        }
    }

    fun fermer() {
        taire()
        tts?.shutdown()
        tts = null
        dossier.listFiles()?.forEach { it.delete() }
    }

    companion object {
        private const val TAG = "VoixFrancaise"
    }
}
