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

    /** Voix françaises installées (une par personne qui parle, si possible). */
    private var voixFr: List<Voice> = emptyList()
    private var voixActuelle = ""

    /**
     * Canal de sortie : [CANAL_MEDIA] (même volume que le film) ou [CANAL_FORT]
     * (canal indépendant : le film peut être très bas pendant que la voix reste forte).
     */
    var canal: Int = CANAL_MEDIA
        set(v) {
            if (field == v) return
            field = v
            attributs = construireAttributs()
            try {
                tts?.setAudioAttributes(attributs)
            } catch (_: Exception) {
            }
        }

    private var attributs: AudioAttributes = construireAttributs()

    private fun construireAttributs(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(if (canal == CANAL_FORT) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA)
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
            voixFr = voixFrancaises(toutes)
            val v = voixFr.firstOrNull()
            if (v == null) {
                essayerMoteurSuivant("${nomMoteur()} : pas de voix française installée")
                return
            }
            if (t.setVoice(v) != TextToSpeech.SUCCESS) {
                essayerMoteurSuivant("${nomMoteur()} : voix française refusée")
                return
            }
            nomVoix = v.name
            voixActuelle = v.name
        } else {
            voixFr = emptyList()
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

    /**
     * Voix françaises installées sur le téléphone, de la meilleure à la moins bonne
     * (hors ligne d'abord, France d'abord, qualité). Les voix « en ligne » ne sont gardées
     * que s'il n'y a rien d'autre.
     */
    private fun voixFrancaises(toutes: Set<Voice>): List<Voice> {
        val fr = toutes.filter { v ->
            v.locale?.language == "fr" &&
                v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
        }.sortedWith(
            compareBy<Voice>(
                { if (it.isNetworkConnectionRequired) 1 else 0 },
                { if (it.locale?.country == "FR") 0 else 1 },
                { -it.quality },
                { it.name },
            )
        )
        val locales = fr.filter { !it.isNetworkConnectionRequired }
        return if (locales.isNotEmpty()) locales.take(4) else fr.take(4)
    }

    /** Voix, hauteur et vitesse pour la personne [locuteur] (genre donné par l'IA si connu). */
    private fun reglerPour(t: TextToSpeech, locuteur: Int, genre: String?, retard: Int) {
        val k = locuteur.coerceAtLeast(0)
        if (prefs.voixParPersonne && voixFr.size > 1) {
            val v = voixFr[k % voixFr.size]
            if (v.name != voixActuelle) {
                if (t.setVoice(v) == TextToSpeech.SUCCESS) voixActuelle = v.name
            }
        }
        val hauteur = when {
            !prefs.voixParPersonne -> 1f
            genre == "femme" -> 1.12f + 0.04f * (k % 2)
            genre == "homme" -> 0.86f + 0.04f * (k % 2)
            else -> HAUTEURS[k % HAUTEURS.size]
        }
        t.setPitch(hauteur)
        // Conversation rapide : la voix parle un peu plus vite pour suivre le film.
        t.setSpeechRate(prefs.debit * (1f + 0.08f * retard.coerceIn(0, 5)))
    }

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

    /**
     * Dit le texte avec la voix de la personne [locuteur].
     * [forcer] = même si la voix est coupée dans les réglages (bouton de test).
     */
    fun parler(texte: String, forcer: Boolean = false, locuteur: Int = 0, genre: String? = null) {
        if (!prefs.voix && !forcer) return
        val t = tts
        if (t == null || !pret) {
            aRedire = texte // sera dit dès que la voix sera prête
            return
        }
        // Si la voix prend du retard sur le film, elle parle plus vite (au lieu de sauter
        // des phrases) ; on ne vide la file qu'en cas de très gros retard.
        val retard = enSynthese.size + aJouer.size + enDirect.size + (if (lecteur != null) 1 else 0)
        if (retard >= 7) viderAttente()
        reglerPour(t, locuteur, genre, retard = if (retard >= 7) 0 else retard)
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
        const val CANAL_MEDIA = 0
        const val CANAL_FORT = 1

        /** Hauteur de voix par personne quand le genre est inconnu. */
        private val HAUTEURS = floatArrayOf(1.0f, 0.85f, 1.15f, 0.94f)
    }
}
