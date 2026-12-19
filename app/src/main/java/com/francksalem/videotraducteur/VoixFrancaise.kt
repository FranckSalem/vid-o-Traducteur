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
 * Voix française « renforcée » :
 * le texte est d'abord synthétisé dans un petit fichier, puis joué avec un
 * amplificateur (LoudnessEnhancer) pour parler plus fort que le film.
 *
 * Joué en « assistant » (pas « média ») : l'application ne recapte pas sa propre voix.
 * Toutes les méthodes publiques s'appellent depuis le thread principal.
 */
class VoixFrancaise(
    private val ctx: Context,
    private val prefs: Prefs,
    private val surDebut: () -> Unit,
    private val surFin: () -> Unit,
    private val surErreur: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val dossier = File(ctx.cacheDir, "voix")
    private var tts: TextToSpeech? = null
    private var pret = false

    private val enSynthese = LinkedHashMap<String, File>()
    private val aJouer = ArrayDeque<File>()
    private var lecteur: MediaPlayer? = null
    private var amplificateur: LoudnessEnhancer? = null
    private var compteur = 0
    private var parle = false

    private val attributs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun demarrer() {
        dossier.mkdirs()
        dossier.listFiles()?.forEach { it.delete() }
        tts = TextToSpeech(ctx) { statut -> main.post { configurer(statut) } }
    }

    private fun configurer(statut: Int) {
        val t = tts
        if (statut != TextToSpeech.SUCCESS || t == null) {
            surErreur("Synthèse vocale indisponible sur ce téléphone.")
            return
        }
        var r = t.setLanguage(Locale.FRANCE)
        if (r < 0) r = t.setLanguage(Locale.FRENCH)
        pret = r >= 0
        t.setAudioAttributes(attributs)
        t.setSpeechRate(prefs.debit)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { syntheseFinie(utteranceId, true) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { syntheseFinie(utteranceId, false) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { syntheseFinie(utteranceId, false) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { syntheseFinie(utteranceId, false) }
            }
        })
        if (!pret) {
            surErreur("Voix française absente : installez-la dans Paramètres › Synthèse vocale.")
        }
    }

    fun parler(texte: String) {
        val t = tts ?: return
        if (!pret || !prefs.voix) return
        // Si la voix prend du retard sur le film, on saute les phrases en attente.
        if (enSynthese.size + aJouer.size >= 2) viderAttente()
        val id = "phrase${compteur++}"
        val f = File(dossier, "$id.wav")
        enSynthese[id] = f
        val r = t.synthesizeToFile(texte, Bundle(), f, id)
        if (r != TextToSpeech.SUCCESS) {
            enSynthese.remove(id)
            return
        }
        signalerDebut()
    }

    private fun syntheseFinie(id: String?, ok: Boolean) {
        if (id == null) return
        val f = enSynthese.remove(id)
        if (f == null) {
            File(dossier, "$id.wav").delete() // phrase sautée entre-temps
            return
        }
        if (!ok || !f.exists() || f.length() < 100) {
            f.delete()
            verifierFin()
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
            mp.setOnErrorListener { _, _, _ ->
                finLecture(f)
                true
            }
            lecteur = mp
            mp.start()
        } catch (e: Exception) {
            Log.w(TAG, "lecture", e)
            f.delete()
            libererLecteur()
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
        if (enSynthese.isNotEmpty()) {
            tts?.stop()
            enSynthese.values.forEach { it.delete() }
            enSynthese.clear()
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
        if (parle && lecteur == null && aJouer.isEmpty() && enSynthese.isEmpty()) {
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
