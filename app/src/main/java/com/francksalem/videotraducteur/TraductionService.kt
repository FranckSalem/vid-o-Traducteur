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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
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
import kotlin.math.abs

/**
 * Cœur de l'application :
 * son de la vidéo (capture interne) → reconnaissance anglaise (Vosk)
 * → traduction française (ML Kit) → fenêtre flottante + voix française renforcée.
 *
 * Mode doublage : le film est baissé en permanence (atténuation Android),
 * et le son capté est rehaussé automatiquement pour que la reconnaissance reste bonne.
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
    private var voix: VoixFrancaise? = null
    private var traducteur: Translator? = null
    private var threadAudio: Thread? = null
    @Volatile
    private var actif = false
    private var arretFait = false

    // Affichage
    private var traductionPartielleEnCours = false
    private var dernierePartielle = 0L
    private var generation = 0
    private var finaleVisibleJusqua = 0L

    // Traduction en ligne (IA) : répliques précédentes pour garder le sens
    private var enLigne: TraducteurEnLigne? = null
    private val contexte = ArrayDeque<Pair<String, String>>()

    // Son du film (atténuation)
    private var focus: AudioFocusRequest? = null
    private var voixEnCours = false
    private var pertesFocus = 0
    private var debutPertes = 0L

    // Rehausse automatique du son capté (thread audio uniquement)
    private var gain = 1f
    private var crete = 0f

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
        if (Build.VERSION.SDK_INT >= 30) {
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
        voix = VoixFrancaise(
            this, prefs,
            surDebut = {
                voixEnCours = true
                appliquerModeVideo()
            },
            surFin = {
                voixEnCours = false
                appliquerModeVideo()
            },
            surErreur = { msg ->
                overlay?.alerteVoix("🔇 $msg")
                toast(msg)
            },
            surPret = { overlay?.alerteVoix(null) },
        ).also { it.demarrer() }
        prefs.sp.registerOnSharedPreferenceChangeListener(this)
        appliquerModeVideo()

        threadAudio = Thread({ boucleAudio(mp) }, "capture-audio").also { it.start() }
    }

    // ---------------------------------------------------------------------------------------
    // Son du film : baissé par l'atténuation automatique d'Android
    // ---------------------------------------------------------------------------------------

    private val ecouteurFocus = AudioManager.OnAudioFocusChangeListener { changement ->
        if (changement == AudioManager.AUDIOFOCUS_LOSS) {
            focus = null
            // Le film a repris la main (lecture relancée…) : on le rebaisse.
            if (enMarche && prefs.modeVideo == Prefs.VIDEO_TOUJOURS_BAS) {
                val t = SystemClock.elapsedRealtime()
                if (t - debutPertes > 30_000) {
                    debutPertes = t
                    pertesFocus = 0
                }
                pertesFocus++
                if (pertesFocus <= 6) main.postDelayed({ if (enMarche) appliquerModeVideo() }, 400)
            }
        }
    }

    private fun appliquerModeVideo() {
        val baisser = when (prefs.modeVideo) {
            Prefs.VIDEO_TOUJOURS_BAS -> true
            Prefs.VIDEO_BAS_PENDANT_VOIX -> voixEnCours
            else -> false
        }
        if (baisser && enMarche) prendreFocus() else rendreFocus()
    }

    private fun prendreFocus() {
        if (focus != null) return
        val am = getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(ecouteurFocus, main)
            .build()
        if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = req
    }

    private fun rendreFocus() {
        val f = focus ?: return
        getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(f)
        focus = null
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
            .excludeUid(Process.myUid()) // ne jamais réécouter notre propre voix française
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

                rehausser(tampon, n)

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
                        // Couper plus tôt = la voix française arrive plus vite.
                        val tropLongue = mots >= 18 ||
                            (debutPhrase > 0 && maintenant - debutPhrase > 7_000 && mots >= 5)
                        if (tropLongue) {
                            // Les films parlent souvent sans pause : on coupe la phrase nous-mêmes.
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

    private fun echantillon(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)

    private fun contientDuSon(b: ByteArray, n: Int): Boolean {
        var i = 0
        while (i + 1 < n) {
            val s = echantillon(b, i)
            if (s > 60 || s < -60) return true
            i += 2
        }
        return false
    }

    /**
     * Rehausse automatique : le film baissé arrive faible, on le remonte
     * (jusqu'à ×10) avant la reconnaissance, sans toucher à ce que vous entendez.
     */
    private fun rehausser(b: ByteArray, n: Int) {
        var max = 0
        var i = 0
        while (i + 1 < n) {
            val s = abs(echantillon(b, i))
            if (s > max) max = s
            i += 2
        }
        crete = if (max > crete) max.toFloat() else crete * 0.97f + max * 0.03f
        if (crete < 250f) return // silence : on n'amplifie pas le souffle
        val vise = (14000f / crete).coerceIn(1f, 10f)
        gain = gain * 0.8f + vise * 0.2f
        if (gain <= 1.05f) return
        i = 0
        while (i + 1 < n) {
            val v = (echantillon(b, i) * gain).toInt().coerceIn(-32768, 32767)
            b[i] = (v and 0xFF).toByte()
            b[i + 1] = ((v shr 8) and 0xFF).toByte()
            i += 2
        }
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
        enLigne = TraducteurEnLigne(prefs)
        majPastille(null)
    }

    private fun iaActive(): Boolean = prefs.enLigne && prefs.cleApi.isNotBlank()

    /** Petit indicateur dans le bandeau : IA en ligne (vert) ou hors ligne (gris/orange). */
    private fun majPastille(r: TraducteurEnLigne.Resultat?) {
        val o = overlay ?: return
        when {
            !iaActive() -> o.pastille("Traduction hors ligne", 0xB3FFFFFF.toInt())
            r == null || r.etat == TraducteurEnLigne.Etat.OK -> o.pastille("IA en ligne", 0xFF86EFAC.toInt())
            r.etat == TraducteurEnLigne.Etat.IGNORE -> {}
            else -> o.pastille("Hors ligne : " + TraducteurEnLigne.messageEtat(r), 0xFFFDBA74.toInt())
        }
    }

    /** Traduction hors ligne (ML Kit), rapide, utilisée pour l'aperçu et en secours. */
    private fun traduireHorsLigne(en: String, fin: (String?) -> Unit) {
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
        if (en.isBlank()) return
        val t = SystemClock.elapsedRealtime()
        if (t < finaleVisibleJusqua) return // laisser lire la phrase finale
        if (traductionPartielleEnCours || t - dernierePartielle < 700) return
        traductionPartielleEnCours = true
        dernierePartielle = t
        val gen = generation
        traduireHorsLigne(en) { fr ->
            traductionPartielleEnCours = false
            if (gen == generation && !fr.isNullOrBlank() && enMarche &&
                SystemClock.elapsedRealtime() >= finaleVisibleJusqua
            ) {
                overlay?.sousTitre(fr, provisoire = true)
            }
        }
    }

    private fun surPhraseFinale(brut: String) {
        if (!enMarche) return
        generation++
        val en = nettoyer(brut) ?: return
        overlay?.anglais(en)
        val mots = en.split(' ').size
        val ia = enLigne
        if (iaActive() && ia != null && mots >= 3) {
            // Aperçu immédiat hors ligne, puis la version IA (fidèle au sens) remplace et parle.
            traduireHorsLigne(en) { fr ->
                if (!fr.isNullOrBlank() && enMarche) overlay?.sousTitre(fr, provisoire = true)
            }
            ia.traduire(en, contexte.toList()) { r ->
                main.post {
                    if (!enMarche) return@post
                    majPastille(r)
                    val fr = r.texte
                    when {
                        fr == "-" -> {}
                        !fr.isNullOrBlank() -> publier(en, fr)
                        else -> traduireHorsLigne(en) { secours -> publier(en, secours) }
                    }
                }
            }
        } else {
            traduireHorsLigne(en) { fr -> publier(en, fr) }
        }
    }

    /** Phrase finale : affichée en blanc, gardée en contexte, puis dite par la voix. */
    private fun publier(en: String, fr: String?) {
        if (fr.isNullOrBlank() || !enMarche) return
        contexte.addLast(en to fr)
        while (contexte.size > 5) contexte.removeFirst()
        finaleVisibleJusqua = SystemClock.elapsedRealtime() + 1_500
        overlay?.sousTitre(fr, provisoire = false)
        voix?.parler(fr)
    }

    /** Majuscule + point : la traduction est meilleure avec une vraie phrase. */
    private fun nettoyer(texte: String): String? {
        val mots = texte.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (mots.isEmpty() || mots.all { it.lowercase() in remplissage }) return null
        val phrase = mots.joinToString(" ").replace(Regex("\\bi\\b"), "I")
        return phrase.replaceFirstChar { it.uppercase() } + "."
    }

    // ---------------------------------------------------------------------------------------
    // Réglages modifiés pendant la traduction
    // ---------------------------------------------------------------------------------------

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        when (key) {
            Prefs.K_DEBIT -> voix?.changerDebit()
            Prefs.K_FORCE_VOIX -> voix?.changerForce()
            Prefs.K_TAILLE, Prefs.K_ANGLAIS, Prefs.K_LIGNES, Prefs.K_OPACITE -> overlay?.appliquerReglages()
            Prefs.K_EN_LIGNE, Prefs.K_CLE -> majPastille(null)
            Prefs.K_MODE_VIDEO -> {
                pertesFocus = 0
                appliquerModeVideo()
            }
            Prefs.K_VOIX -> {
                overlay?.majBoutonVoix()
                if (!prefs.voix) voix?.taire()
            }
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
        voix?.fermer()
        voix = null
        rendreFocus()
        traducteur?.close()
        traducteur = null
        enLigne?.fermer()
        enLigne = null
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
