package com.francksalem.videotraducteur

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Cœur de l'application :
 * son de la vidéo (capture interne) → reconnaissance anglaise (Vosk)
 * → traduction française (ML Kit) → fenêtre flottante + voix française.
 */
class TraductionService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        const val ACTION_START = "com.francksalem.videotraducteur.DEMARRER"
        const val ACTION_STOP = "com.francksalem.videotraducteur.ARRETER"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CANAL = "traduction"
        private const val NOTIF_ID = 42
        private const val TAG = "VideoTraducteur"

        @Volatile
        var enMarche = false
            private set
    }

    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var overlay: Overlay? = null
    private var tts: TextToSpeech? = null
    private var ttsPret = false
    private var traducteur: Translator? = null
    private var threadAudio: Thread? = null
    @Volatile
    private var actif = false
    private var arretFait = false

    // Affichage
    private val phrasesFr = ArrayDeque<String>()
    private var partielFr = ""
    private var traductionPartielleEnCours = false
    private var dernierePartielle = 0L
    private var generation = 0

    // Voix
    private val enAttente: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private var compteur = 0
    private var focus: AudioFocusRequest? = null

    private val remplissage = setOf("the", "a", "an", "uh", "um", "huh", "oh", "and", "but", "so", "i", "hmm", "mm", "yeah")

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> arreter()
            ACTION_START -> {
                if (enMarche) {
                    // Déjà actif : on confirme simplement le premier plan.
                    try {
                        ServiceCompat.startForeground(this, NOTIF_ID, notification(), typesPremierPlan())
                    } catch (_: Exception) {
                    }
                    return START_NOT_STICKY
                }
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
                if (data == null) {
                    stopSelf()
                } else {
                    demarrer(code, data)
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun typesPremierPlan(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }

    private fun demarrer(code: Int, data: Intent) {
        creerCanal()
        try {
            // Obligatoire AVANT getMediaProjection() sur Android 14+
            ServiceCompat.startForeground(this, NOTIF_ID, notification(), typesPremierPlan())
        } catch (e: Exception) {
            Log.e(TAG, "startForeground", e)
            toast("Impossible de démarrer : ${e.message}")
            stopSelf()
            return
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection", e)
            null
        }
        if (mp == null) {
            toast("Impossible d'accéder au son du téléphone.")
            arreter()
            return
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { arreter() }
            }
        }, main)

        enMarche = true
        actif = true

        overlay = Overlay(
            this, prefs,
            onFermer = { arreter() },
            onVoix = { prefs.voix = !prefs.voix },
        ).also {
            try {
                it.afficher()
                it.statut("Chargement du modèle anglais…")
            } catch (e: Exception) {
                Log.e(TAG, "overlay", e)
                toast("Autorisez l'affichage par-dessus les autres applis.")
            }
        }

        preparerTraducteur()
        preparerVoix()
        prefs.sp.registerOnSharedPreferenceChangeListener(this)

        threadAudio = Thread({ boucleAudio(mp) }, "capture-audio").also { it.start() }
    }

    // ---------------------------------------------------------------------------------------
    // Capture du son + reconnaissance anglaise (thread séparé)
    // ---------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun creerEnregistreur(mp: MediaProjection): AudioRecord? {
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        for (frequence in intArrayOf(16000, 48000, 44100)) {
            try {
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(frequence)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                val min = AudioRecord.getMinBufferSize(
                    frequence, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val ar = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(min * 2, frequence * 2))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
                if (ar.state == AudioRecord.STATE_INITIALIZED) return ar
                ar.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord $frequence Hz", e)
            }
        }
        return null
    }

    private fun boucleAudio(mp: MediaProjection) {
        var modele: Model? = null
        var reco: Recognizer? = null
        var enregistreur: AudioRecord? = null
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val chemin = VoskModel.chemin(this)
                ?: throw IllegalStateException("modèle anglais absent, téléchargez-le dans l'application")
            modele = Model(chemin)
            enregistreur = creerEnregistreur(mp)
                ?: throw IllegalStateException("capture du son impossible sur ce téléphone")
            val frequence = enregistreur.sampleRate
            reco = Recognizer(modele, frequence.toFloat())
            enregistreur.startRecording()
            main.post { overlay?.statut("🎧 En écoute… lancez votre vidéo en anglais") }

            val tampon = ByteArray(frequence / 10 * 2) // 100 ms de son
            var dernierSon = SystemClock.elapsedRealtime()
            var silenceSignale = false
            var debutPhrase = 0L
            var dernierPartiel = ""

            while (actif) {
                val n = enregistreur.read(tampon, 0, tampon.size)
                if (n == AudioRecord.ERROR_DEAD_OBJECT) break
                if (n <= 0) {
                    Thread.sleep(20)
                    continue
                }
                val maintenant = SystemClock.elapsedRealtime()

                if (contientDuSon(tampon, n)) {
                    dernierSon = maintenant
                    if (silenceSignale) {
                        silenceSignale = false
                        main.post { overlay?.statut(null) }
                    }
                } else if (!silenceSignale && maintenant - dernierSon > 10_000) {
                    silenceSignale = true
                    main.post {
                        overlay?.statut("Aucun son reçu. Lancez la vidéo… (Netflix et quelques applis bloquent la capture du son)")
                    }
                }

                if (reco.acceptWaveForm(tampon, n)) {
                    val texte = lireTexte(reco.result, "text")
                    dernierPartiel = ""
                    debutPhrase = 0L
                    if (texte.isNotBlank()) main.post { surPhraseFinale(texte) }
                } else {
                    val partiel = lireTexte(reco.partialResult, "partial")
                    if (partiel != dernierPartiel) {
                        if (dernierPartiel.isEmpty()) debutPhrase = maintenant
                        dernierPartiel = partiel
                        val mots = partiel.split(' ').count { it.isNotBlank() }
                        val tropLongue = mots >= 22 ||
                            (debutPhrase > 0 && maintenant - debutPhrase > 9_000 && mots >= 6)
                        if (tropLongue) {
                            // Les vidéos parlent souvent sans pause : on coupe la phrase nous-mêmes.
                            val texte = lireTexte(reco.finalResult, "text")
                            dernierPartiel = ""
                            debutPhrase = 0L
                            if (texte.isNotBlank()) main.post { surPhraseFinale(texte) }
                        } else {
                            main.post { surPartiel(partiel) }
                        }
                    }
                }
            }
        } catch (e: InterruptedException) {
            // arrêt demandé
        } catch (e: Throwable) {
            Log.e(TAG, "boucleAudio", e)
            main.post { overlay?.statut("Erreur : ${e.message ?: e.javaClass.simpleName}") }
        } finally {
            try {
                enregistreur?.stop()
            } catch (_: Exception) {
            }
            enregistreur?.release()
            reco?.close()
            modele?.close()
        }
    }

    private fun contientDuSon(b: ByteArray, n: Int): Boolean {
        var i = 0
        while (i + 1 < n) {
            val s = (b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)
            if (s > 60 || s < -60) return true
            i += 2
        }
        return false
    }

    private fun lireTexte(json: String, cle: String): String =
        try {
            JSONObject(json).optString(cle, "").trim()
        } catch (_: Exception) {
            ""
        }

    // ---------------------------------------------------------------------------------------
    // Traduction et affichage (thread principal)
    // ---------------------------------------------------------------------------------------

    private fun preparerTraducteur() {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.FRENCH)
            .build()
        traducteur = Translation.getClient(options).also { tr ->
            tr.downloadModelIfNeeded().addOnFailureListener {
                overlay?.statut("Modèle de traduction indisponible : ouvrez l'application pour le télécharger.")
            }
        }
    }

    private fun traduire(en: String, fin: (String?) -> Unit) {
        val tr = traducteur ?: return fin(null)
        tr.translate(en)
            .addOnSuccessListener { fin(it) }
            .addOnFailureListener {
                Log.w(TAG, "traduction", it)
                fin(null)
            }
    }

    private fun surPartiel(en: String) {
        if (!enMarche) return
        overlay?.anglais(en)
        if (en.isBlank()) {
            partielFr = ""
            rafraichir()
            return
        }
        val t = SystemClock.elapsedRealtime()
        if (traductionPartielleEnCours || t - dernierePartielle < 700) return
        traductionPartielleEnCours = true
        dernierePartielle = t
        val gen = generation
        traduire(en) { fr ->
            traductionPartielleEnCours = false
            if (gen == generation && !fr.isNullOrBlank() && enMarche) {
                partielFr = fr
                rafraichir()
            }
        }
    }

    private fun surPhraseFinale(brut: String) {
        if (!enMarche) return
        generation++
        partielFr = ""
        val en = nettoyer(brut)
        if (en == null) {
            rafraichir()
            return
        }
        overlay?.anglais(en)
        traduire(en) { fr ->
            if (fr.isNullOrBlank() || !enMarche) return@traduire
            phrasesFr.addLast(fr)
            while (phrasesFr.size > 2) phrasesFr.removeFirst()
            rafraichir()
            parler(fr)
        }
    }

    /** Majuscule + point : la traduction est meilleure avec une vraie phrase. */
    private fun nettoyer(texte: String): String? {
        val mots = texte.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (mots.isEmpty() || mots.all { it.lowercase() in remplissage }) return null
        val phrase = mots.joinToString(" ").replace(Regex("\\bi\\b"), "I")
        return phrase.replaceFirstChar { it.uppercase() } + "."
    }

    private fun rafraichir() {
        overlay?.francais(phrasesFr.toList(), partielFr)
    }

    // ---------------------------------------------------------------------------------------
    // Voix française
    // ---------------------------------------------------------------------------------------

    private fun preparerVoix() {
        tts = TextToSpeech(this) { statut -> configurerVoix(statut) }
    }

    private fun configurerVoix(statut: Int) {
        val t = tts
        if (statut != TextToSpeech.SUCCESS || t == null) {
            toast("Synthèse vocale indisponible sur ce téléphone.")
            return
        }
        run {
            var r = t.setLanguage(Locale.FRANCE)
            if (r < 0) r = t.setLanguage(Locale.FRENCH)
            ttsPret = r >= 0
            // USAGE_ASSISTANT : la voix française n'est PAS recaptée par l'application.
            t.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            t.setSpeechRate(prefs.debit)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) = finiDeParler(utteranceId)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finiDeParler(utteranceId)
                override fun onError(utteranceId: String?, errorCode: Int) = finiDeParler(utteranceId)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = finiDeParler(utteranceId)
            })
            if (!ttsPret) {
                toast("Voix française absente : installez-la dans Paramètres › Synthèse vocale.")
            }
        }
    }

    private fun parler(fr: String) {
        val t = tts ?: return
        if (!prefs.voix || !ttsPret) return
        val id = "phrase${compteur++}"
        // Si la voix prend trop de retard sur la vidéo, on saute les anciennes phrases.
        val mode = if (enAttente.size >= 2) {
            enAttente.clear()
            TextToSpeech.QUEUE_FLUSH
        } else {
            TextToSpeech.QUEUE_ADD
        }
        enAttente.add(id)
        if (prefs.baisserVideo) prendreFocus()
        t.speak(fr, mode, null, id)
    }

    private fun finiDeParler(id: String?) {
        if (id != null) enAttente.remove(id)
        if (enAttente.isEmpty()) main.post { if (enAttente.isEmpty()) rendreFocus() }
    }

    private fun prendreFocus() {
        if (focus != null) return
        val am = getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = req
    }

    private fun rendreFocus() {
        val f = focus ?: return
        getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(f)
        focus = null
    }

    // ---------------------------------------------------------------------------------------
    // Réglages modifiés pendant la traduction
    // ---------------------------------------------------------------------------------------

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        when (key) {
            Prefs.K_DEBIT -> tts?.setSpeechRate(prefs.debit)
            Prefs.K_TAILLE -> overlay?.appliquerTaille()
            Prefs.K_ANGLAIS -> overlay?.appliquerAnglais()
            Prefs.K_VOIX -> {
                overlay?.majBoutonVoix()
                if (!prefs.voix) {
                    tts?.stop()
                    enAttente.clear()
                    rendreFocus()
                }
            }
            Prefs.K_BAISSER -> if (!prefs.baisserVideo) rendreFocus()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Arrêt
    // ---------------------------------------------------------------------------------------

    private fun arreter() {
        if (arretFait) return
        arretFait = true
        actif = false
        enMarche = false
        try {
            prefs.sp.unregisterOnSharedPreferenceChangeListener(this)
        } catch (_: Exception) {
        }
        threadAudio?.let {
            try {
                it.join(1500)
            } catch (_: InterruptedException) {
            }
        }
        threadAudio = null
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null
        overlay?.retirer()
        overlay = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        rendreFocus()
        traducteur?.close()
        traducteur = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        arreter()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------
    // Notification
    // ---------------------------------------------------------------------------------------

    private fun creerCanal() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CANAL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CANAL, "Traduction en direct", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, TraductionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val ouvrir = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Vidéo Traducteur est actif")
            .setContentText("Anglais → français en direct")
            .setOngoing(true)
            .setContentIntent(ouvrir)
            .addAction(0, "Arrêter", stop)
            .build()
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }
}
