package com.francksalem.videotraducteur

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Voix française « renforcée ».
 *
 * - Essaie chaque moteur de voix du téléphone (Google, puis Samsung, puis les autres)
 *   et choisit une voix française DÉJÀ INSTALLÉE (pas une voix « en ligne »).
 * - Le texte est synthétisé dans un petit fichier puis joué avec un amplificateur
 *   (LoudnessEnhancer) → la voix parle plus fort que le film.
 * - Si cela échoue : lecture directe par le moteur ; si le moteur échoue encore,
 *   passage automatique au moteur suivant, et la phrase est redite.
 *
 * La voix est jouée comme un média (même volume que le film), marquée « ne pas capturer » :
 * l'application ne réécoute jamais sa propre voix.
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
    private var ferme = false

    private val moteursAEssayer = ArrayDeque<String>()
    private var moteur = ""
    private var nomVoix = ""
    private val raisons = mutableListOf<String>()
    private var aRedire: String? = null

    /** true = lecture directe par le moteur (si la méthode « fichier » ne marche pas). */
    private var modeDirect = false

    private val enSynthese = LinkedHashMap<String, Pair<File, String>>()
    private val enDirect = LinkedHashMap<String, String>()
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

    // -------------------------------------------------------------------------------------
    // Choix du moteur et de la voix
    // -------------------------------------------------------------------------------------

    fun demarrer() {
        dossier.mkdirs()
        dossier.listFiles()?.forEach { it.delete() }
        val services = try {
            ctx.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        } catch (_: Exception) {
            emptyList()
        }
        val paquets = services.mapNotNull { it.serviceInfo?.packageName }.distinct()
            .sortedBy { ordreMoteur(it) }
        moteursAEssayer.clear()
        moteursAEssayer.addAll(paquets)
        if (moteursAEssayer.isEmpty()) moteursAEssayer.add("") // moteur par défaut
        essayerMoteurSuivant(null)
    }

    private fun ordreMoteur(p: String): Int = when {
        p == "com.google.android.tts" -> 0
        p.contains("samsung", ignoreCase = true) || p.contains("SMT") -> 1
        else -> 2
    }

    private fun essayerMoteurSuivant(raison: String?) {
        if (ferme) return
        raison?.let { raisons.add(it) }
        viderAttente()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        pret = false
        modeDirect = false
        val suivant = moteursAEssayer.removeFirstOrNull()
        if (suivant == null) {
            verifierFin()
            surErreur(
                "Aucune voix française utilisable (" + raisons.joinToString(" ; ") + "). " +
                    "Ouvrez Vidéo Traducteur › « Installer / choisir la voix française » et téléchargez « Français (France) »."
            )
            return
        }
        moteur = suivant
        val ecouteur = TextToSpeech.OnInitListener { statut -> main.post { configurer(statut) } }
        tts = try {
            if (suivant.isBlank()) TextToSpeech(ctx, ecouteur) else TextToSpeech(ctx, ecouteur, suivant)
        } catch (e: Exception) {
            null
        }
        if (tts == null) main.post { essayerMoteurSuivant("${nomMoteur()} : ne démarre pas") }
    }

    private fun configurer(statut: Int) {
        val t = tts ?: return
        if (statut != TextToSpeech.SUCCESS) {
            essayerMoteurSuivant("${nomMoteur()} : ne démarre pas")
            return
        }
        if (moteur.isBlank()) moteur = t.defaultEngine ?: ""

        val toutes: Set<Voice>? = try {
            t.voices
        } catch (_: Exception) {
            null
        }
        if (!toutes.isNullOrEmpty()) {
            val v = choisirVoix(toutes)
            if (v == null) {
                essayerMoteurSuivant("${nomMoteur()} : pas de voix française installée")
                return
            }
            if (t.setVoice(v) != TextToSpeech.SUCCESS) {
                essayerMoteurSuivant("${nomMoteur()} : voix française refusée")
                return
            }
            nomVoix = v.name
        } else {
            var r = t.setLanguage(Locale.FRANCE)
            if (r < 0) r = t.setLanguage(Locale.FRENCH)
            if (r < 0) {
                essayerMoteurSuivant("${nomMoteur()} : pas de voix française")
                return
            }
            nomVoix = "fr"
        }

        t.setAudioAttributes(attributs)
        t.setSpeechRate(prefs.debit)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { termine(utteranceId, true, 0) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { termine(utteranceId, false, TextToSpeech.ERROR) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { termine(utteranceId, false, errorCode) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { termine(utteranceId, false, 0, arretVolontaire = true) }
            }
        })
        pret = true
        surPret("Voix française prête : ${nomMoteur()}")
        aRedire?.let {
            aRedire = null
            parler(it, forcer = true)
        }
    }

    /** Voix française installée sur le téléphone, de préférence hors ligne, France, bonne qualité. */
    private fun choisirVoix(toutes: Set<Voice>): Voice? =
        toutes.filter { v ->
            v.locale?.language == "fr" &&
                v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
        }.sortedWith(
            compareBy<Voice>(
                { if (it.isNetworkConnectionRequired) 1 else 0 },
                { if (it.locale?.country == "FR") 0 else 1 },
                { -it.quality },
            )
        ).firstOrNull()

    private fun nomMoteur(): String = when {
        moteur == "com.google.android.tts" -> "Google"
        moteur.contains("samsung", ignoreCase = true) || moteur.contains("SMT") -> "Samsung"
        moteur.isBlank() -> "moteur par défaut"
        else -> moteur
    }

    private fun texteErreur(code: Int): String = when (code) {
        TextToSpeech.ERROR_NETWORK, TextToSpeech.ERROR_NETWORK_TIMEOUT -> "voix en ligne sans connexion"
        TextToSpeech.ERROR_NOT_INSTALLED_YET -> "voix pas encore téléchargée"
        TextToSpeech.ERROR_OUTPUT -> "sortie audio refusée"
        TextToSpeech.ERROR_SYNTHESIS -> "échec de synthèse"
        TextToSpeech.ERROR_SERVICE -> "moteur indisponible"
        TextToSpeech.ERROR_INVALID_REQUEST -> "demande refusée"
        else -> "erreur $code"
    }

    // -------------------------------------------------------------------------------------
    // Parler
    // -------------------------------------------------------------------------------------

    /** Dit le texte. [forcer] = même si la voix est coupée dans les réglages (bouton de test). */
    fun parler(texte: String, forcer: Boolean = false) {
        if (!prefs.voix && !forcer) return
        val t = tts
        if (t == null || !pret) {
            aRedire = texte // sera dit dès que la voix sera prête
            return
        }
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
            modeDirect = true
            parlerDirect(texte, id)
            return
        }
        signalerDebut()
    }

    private fun parlerDirect(texte: String, id: String) {
        val t = tts ?: return
        enDirect[id] = texte
        val r = t.speak(texte, TextToSpeech.QUEUE_ADD, null, id)
        if (r != TextToSpeech.SUCCESS) {
            enDirect.remove(id)
            aRedire = texte
            essayerMoteurSuivant("${nomMoteur()} : refuse de parler")
            return
        }
        signalerDebut()
    }

    private fun termine(id: String?, ok: Boolean, code: Int, arretVolontaire: Boolean = false) {
        if (id == null) return
        val texteDirect = enDirect.remove(id)
        if (texteDirect != null) {
            if (!ok && !arretVolontaire) {
                // Le moteur n'arrive pas à parler : on passe au suivant et on redit la phrase.
                aRedire = texteDirect
                essayerMoteurSuivant("${nomMoteur()} : ${texteErreur(code)}")
                return
            }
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
            if (arretVolontaire) {
                verifierFin()
            } else {
                modeDirect = true
                parlerDirect(texte, "direct${compteur++}")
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
            modeDirect = true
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
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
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
        aRedire = null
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
        ferme = true
        taire()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        dossier.listFiles()?.forEach { it.delete() }
    }

    companion object {
        private const val TAG = "VoixFrancaise"
    }
}
