package com.francksalem.videotraducteur

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
import org.vosk.SpeakerModel
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Cœur de l'application :
 * son du film (capture interne) → reconnaissance (Vosk, + qui parle)
 * → traduction (IA en ligne qui écoute le son, ou ML Kit hors ligne)
 * → sous-titres flottants + voix française.
 *
 * Doublage fort : le volume du film est baissé, la voix française passe par un canal
 * indépendant et reste forte. Le son capté n'est pas touché par le volume du téléphone.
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

        /** Remet les volumes du téléphone comme avant la traduction (s'il y a lieu). */
        fun restaurerVolumes(ctx: Context, prefs: Prefs) {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            try {
                if (prefs.volumeMediaAvant >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, prefs.volumeMediaAvant, 0)
                if (prefs.volumeAlarmeAvant >= 0) am.setStreamVolume(AudioManager.STREAM_ALARM, prefs.volumeAlarmeAvant, 0)
            } catch (e: Exception) {
                Log.w(TAG, "restaurerVolumes", e)
            }
            prefs.volumeMediaAvant = -1
            prefs.volumeAlarmeAvant = -1
        }
    }

    private class SousSegment(val fin: Int, val texte: String, val locuteur: Int)

    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var overlay: Overlay? = null
    private var voix: VoixFrancaise? = null
    private var traducteur: Translator? = null
    private var enLigne: TraducteurEnLigne? = null
    private var threadAudio: Thread? = null
    @Volatile
    private var actif = false
    private var arretFait = false

    // Langues
    private var langue: Langue = Langues.anglais
    private var langueVosk: Langue = Langues.anglais
    @Volatile
    private var iaAudio = false
    private var derniereLangue: String? = null

    // Affichage
    private var traductionPartielleEnCours = false
    private var dernierePartielle = 0L
    private var generation = 0
    private var finaleVisibleJusqua = 0L
    private val contexte = ArrayDeque<Replique>()

    // Son du film
    private var focus: AudioFocusRequest? = null
    private var voixEnCours = false
    private var pertesFocus = 0
    private var debutPertes = 0L
    private var dernierCasque: Boolean? = null

    // Thread audio uniquement
    private var gain = 1f
    private var crete = 0f
    private val locuteurs = Locuteurs()

    // Interprète en direct (Gemini Live Translate) : écoute continue, rien n'est sauté.
    @Volatile private var direct: InterpreteDirect? = null
    private var lecteurDirect: LecteurDirect? = null
    @Volatile private var directActif = false
    private var directIndisponible = false
    private val frDirect = StringBuilder()
    private val origDirect = StringBuilder()
    private val aDireDirect = StringBuilder()
    private var langueDirect: String? = null
    private var francaisDirectSignale = false
    private var effacerDirect: Runnable? = null
    private var minuterieDire: Runnable? = null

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
                if (data == null) stopSelf() else demarrer(code, data)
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

        // Langue du film et modèle de reconnaissance à utiliser
        langue = Langues.parCode(prefs.langue)
        langueVosk = if (langue.vosk != null && VoskModel.estPret(this, langue.code)) langue else Langues.anglais
        iaAudio = iaActive()

        overlay = Overlay(
            this, prefs,
            onFermer = { arreter() },
            onVoix = { prefs.voix = !prefs.voix },
        ).also {
            try {
                it.afficher()
                it.statut("Chargement de la reconnaissance (${langueVosk.nom.lowercase()})…")
            } catch (e: Exception) {
                Log.e(TAG, "overlay", e)
                toast("Autorisez l'affichage par-dessus les autres applis.")
            }
        }
        verifierLangue()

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
        appliquerVolumes()
        appliquerModeVideo()
        getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(ecouteurAppareils, main)
        surveillerReseau()
        if (iaAudio) enLigne?.prechauffer()
        majDirect()

        threadAudio = Thread({ boucleAudio(mp) }, "capture-audio").also { it.start() }
    }

    private fun iaActive(): Boolean = prefs.enLigne && prefs.cleApi.isNotBlank()

    /** Prévient si la langue choisie demande l'IA en ligne et qu'elle n'est pas active. */
    private fun verifierLangue() {
        val o = overlay ?: return
        val besoinIA = langue.code == Langues.AUTO || langue.vosk == null
        o.alerteVoix(
            when {
                besoinIA && !iaAudio ->
                    "⚠️ « ${langue.nom} » demande le mode En ligne (IA) avec une clé. En attendant : anglais."
                langue.vosk != null && langueVosk.code != langue.code && !iaAudio ->
                    "⚠️ Modèle ${langue.nom.lowercase()} pas encore téléchargé : ouvrez l'application. En attendant : anglais."
                else -> null
            }
        )
    }

    // ---------------------------------------------------------------------------------------
    // Son du film
    // ---------------------------------------------------------------------------------------

    private val ecouteurFocus = AudioManager.OnAudioFocusChangeListener { changement ->
        if (changement == AudioManager.AUDIOFOCUS_LOSS) {
            focus = null
            // Le film a repris la main (lecture relancée…) : on le rebaisse.
            val mode = prefs.modeVideo
            if (enMarche && (mode == Prefs.VIDEO_TOUJOURS_BAS || mode == Prefs.VIDEO_DOUBLAGE_FORT)) {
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

    /** Atténuation d'Android (le film baisse quand on prend la « main » sur le son). */
    private fun appliquerModeVideo() {
        val baisser = when (prefs.modeVideo) {
            // Le volume du film est déjà baissé : inutile d'atténuer aussi le son capté.
            Prefs.VIDEO_DOUBLAGE_FORT -> voix?.canal != VoixFrancaise.CANAL_FORT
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

    /**
     * Doublage fort : volume « média » (le film) très bas, voix française sur le canal
     * « alarme » (indépendant) à volume fort. Avec un casque ou une enceinte Bluetooth,
     * on reste sur l'atténuation simple (sinon la voix sortirait aussi du haut-parleur).
     */
    private fun appliquerVolumes() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val casque = casqueBranche(am)
        dernierCasque = casque
        val fort = enMarche && prefs.modeVideo == Prefs.VIDEO_DOUBLAGE_FORT && !casque
        if (fort) {
            try {
                if (prefs.volumeMediaAvant < 0) {
                    prefs.volumeMediaAvant = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    prefs.volumeAlarmeAvant = am.getStreamVolume(AudioManager.STREAM_ALARM)
                }
                val maxM = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val film = ((maxM * prefs.volumeFilm + 50) / 100).coerceIn(1, maxM)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, film, 0)
                val maxA = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                val fortVoix = ((maxA * prefs.volumeVoix + 50) / 100).coerceIn(1, maxA)
                am.setStreamVolume(AudioManager.STREAM_ALARM, fortVoix, 0)
                voix?.canal = VoixFrancaise.CANAL_FORT
                lecteurDirect?.canal = VoixFrancaise.CANAL_FORT
                appliquerModeVideo()
            } catch (e: Exception) {
                Log.w(TAG, "volumes", e)
                voix?.canal = VoixFrancaise.CANAL_MEDIA
                lecteurDirect?.canal = VoixFrancaise.CANAL_MEDIA
            }
        } else {
            restaurerVolumes(this, prefs)
            voix?.canal = VoixFrancaise.CANAL_MEDIA
            lecteurDirect?.canal = VoixFrancaise.CANAL_MEDIA
        }
    }

    private fun casqueBranche(am: AudioManager): Boolean {
        val types = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            26, // casque Bluetooth LE
            27, // enceinte Bluetooth LE
        )
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
        } catch (_: Exception) {
            false
        }
    }

    private val ecouteurAppareils = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(ajoutes: Array<out AudioDeviceInfo>?) = verifierCasque()
        override fun onAudioDevicesRemoved(retires: Array<out AudioDeviceInfo>?) = verifierCasque()
    }

    private fun verifierCasque() {
        if (!enMarche) return
        val am = getSystemService(AudioManager::class.java) ?: return
        if (casqueBranche(am) != dernierCasque) appliquerVolumes()
    }

    // ---------------------------------------------------------------------------------------
    // Réseau : on sait tout de suite si la connexion tombe ou revient
    // ---------------------------------------------------------------------------------------

    private var ecouteurReseau: ConnectivityManager.NetworkCallback? = null

    private fun surveillerReseau() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val ecouteur = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    val ia = enLigne ?: return@post
                    val revenu = !ia.reseauDisponible
                    ia.reseauDisponible = true
                    if (revenu && iaAudio) {
                        ia.prechauffer()
                        majPastille(null)
                    }
                }
            }

            override fun onLost(network: Network) {
                main.post {
                    enLigne?.reseauDisponible = false
                    if (iaAudio) majPastilleHorsLigne()
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val debit = caps.linkUpstreamBandwidthKbps
                main.post { enLigne?.debitMontant = debit }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(ecouteur, main)
            ecouteurReseau = ecouteur
        } catch (e: Exception) {
            Log.w(TAG, "surveillance réseau", e)
        }
    }

    private fun arreterSurveillanceReseau() {
        val e = ecouteurReseau ?: return
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(e)
        } catch (_: Exception) {
        }
        ecouteurReseau = null
    }

    // ---------------------------------------------------------------------------------------
    // Capture du son + reconnaissance (thread séparé)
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
        var modeleLocuteurs: SpeakerModel? = null
        var reco: Recognizer? = null
        var enregistreur: AudioRecord? = null
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val chemin = VoskModel.chemin(this, langueVosk.code) ?: VoskModel.chemin(this, "en")
                ?: throw IllegalStateException("modèle de reconnaissance absent : ouvrez l'application pour le télécharger")
            modele = Model(chemin)
            modeleLocuteurs = VoskModel.chemin(this, VoskModel.LOCUTEURS)?.let {
                try {
                    SpeakerModel(it)
                } catch (e: Exception) {
                    Log.w(TAG, "modèle des locuteurs", e)
                    null
                }
            }
            val avecLocuteurs = modeleLocuteurs != null
            enregistreur = creerEnregistreur(mp)
                ?: throw IllegalStateException("capture du son impossible sur ce téléphone")
            val frequence = enregistreur.sampleRate
            reco = if (modeleLocuteurs != null) {
                Recognizer(modele, frequence.toFloat(), modeleLocuteurs)
            } else {
                Recognizer(modele, frequence.toFloat())
            }
            enregistreur.startRecording()
            main.post { overlay?.statut("🎧 En écoute… lancez votre film") }

            val parSeconde = frequence * 2
            val tampon = ByteArray(frequence / 10 * 2) // 100 ms de son
            val segment = ByteArrayOutputStream()
            val sous = ArrayList<SousSegment>()
            var dernierFinal = 0L
            var dernierSon = SystemClock.elapsedRealtime()
            var silenceSignale = false
            var debutPhrase = 0L
            var dernierPartiel = ""
            // Aperçu rapide hors ligne seulement si le modèle correspond à la langue du film.
            val apercu = langue.code == langueVosk.code

            /** Envoie à l'IA le début du segment (jusqu'à l'octet [jusqua]). */
            fun envoyer(jusqua: Int) {
                val octets = segment.toByteArray()
                val n = jusqua.coerceIn(0, octets.size)
                val pris = sous.filter { it.fin <= n }
                val restants = sous.filter { it.fin > n }.map { SousSegment(it.fin - n, it.texte, it.locuteur) }
                segment.reset()
                if (n < octets.size) segment.write(octets, n, octets.size - n)
                sous.clear()
                sous.addAll(restants)
                if (n < parSeconde) return // moins d'une seconde : trop court pour être compris
                val partie = octets.copyOfRange(0, n)
                if (!aDeLaParole(partie)) return
                val texte = pris.joinToString(" ") { it.texte }.trim()
                val loc = pris.firstOrNull()?.locuteur ?: locuteurs.dernier
                main.post { surSegmentAudio(partie, frequence, texte, loc) }
            }

            /** Fin d'une réplique détectée par Vosk. */
            fun finVosk(json: String, ia: Boolean) {
                val texte = lireTexte(json, "text")
                val loc = if (avecLocuteurs) locuteurs.identifier(json) else 0
                if (ia) {
                    if (segment.size() == 0) return
                    // Changement de personne : la réplique précédente part seule (conversation).
                    if (sous.isNotEmpty() && loc != sous[0].locuteur) envoyer(sous.last().fin)
                    sous.add(SousSegment(segment.size(), texte, loc))
                    dernierFinal = SystemClock.elapsedRealtime()
                    if (apercu && texte.isNotBlank()) main.post { apercuFinal(texte) }
                    if (segment.size() >= parSeconde * 9 / 2) envoyer(segment.size())
                } else if (texte.isNotBlank()) {
                    main.post { surFinaleHorsLigne(texte, loc) }
                }
            }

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

                // Interprète en direct : tout le son part, en continu. Rien n'est découpé.
                val d = direct
                if (directActif && d != null) {
                    d.envoyer(tampon, n, frequence)
                    if (segment.size() > 0) {
                        segment.reset()
                        sous.clear()
                    }
                    continue
                }

                val ia = iaAudio
                if (ia) segment.write(tampon, 0, n)

                if (reco.acceptWaveForm(tampon, n)) {
                    finVosk(reco.result, ia)
                    dernierPartiel = ""
                    debutPhrase = 0L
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
                            finVosk(reco.finalResult, ia)
                            dernierPartiel = ""
                            debutPhrase = 0L
                        } else if (apercu && partiel.isNotBlank()) {
                            main.post { surPartiel(partiel) }
                        }
                    }
                }

                if (ia) {
                    val duree = segment.size().toFloat() / parSeconde
                    when {
                        // Petit silence après une réplique : on l'envoie.
                        sous.isNotEmpty() && dernierPartiel.isEmpty() && maintenant - dernierFinal > 1_500 ->
                            envoyer(segment.size())
                        // Longue tirade : on coupe.
                        duree >= 10f -> {
                            if (dernierPartiel.isNotEmpty()) {
                                finVosk(reco.finalResult, ia)
                                dernierPartiel = ""
                                debutPhrase = 0L
                            }
                            envoyer(segment.size())
                        }
                        // La reconnaissance du téléphone n'a rien compris (autre langue ?) :
                        // s'il y a des paroles, l'IA écoute quand même ; sinon (musique, silence)
                        // on ne garde que la dernière seconde.
                        sous.isEmpty() && dernierPartiel.isEmpty() && duree > 5f -> {
                            val o = segment.toByteArray()
                            if (aDeLaParole(o)) {
                                envoyer(o.size)
                            } else {
                                segment.reset()
                                segment.write(o, o.size - parSeconde, parSeconde)
                            }
                        }
                    }
                } else if (segment.size() > 0) {
                    segment.reset()
                    sous.clear()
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
            modeleLocuteurs?.close()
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

    /** Assez de son fort dans l'extrait pour qu'il contienne de la parole ? */
    private fun aDeLaParole(b: ByteArray): Boolean {
        var forts = 0
        var i = 0
        while (i + 1 < b.size) {
            if (abs(echantillon(b, i)) > 2_500) forts++
            i += 2
        }
        return forts > b.size / 2 / 200 // au moins 0,5 % d'échantillons forts
    }

    /**
     * Rehausse automatique : le film baissé arrive faible, on le remonte
     * (jusqu'à ×6, avec limiteur doux) avant la reconnaissance, sans toucher à ce que vous entendez.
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
        val vise = (12000f / crete).coerceIn(1f, 6f)
        gain = gain * 0.8f + vise * 0.2f
        if (gain <= 1.05f) return
        i = 0
        while (i + 1 < n) {
            // Limiteur doux : au lieu d'écrêter (son abîmé), on arrondit les pics.
            val x = echantillon(b, i) * gain / 32768.0
            val v = (kotlin.math.tanh(x) * 32767.0).toInt().coerceIn(-32768, 32767)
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
        val source = langueVosk.mlkit ?: TranslateLanguage.ENGLISH
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(source)
            .setTargetLanguage(TranslateLanguage.FRENCH)
            .build()
        traducteur = Translation.getClient(options).also { tr ->
            tr.downloadModelIfNeeded().addOnFailureListener {
                overlay?.statut("Traduction hors ligne indisponible : ouvrez l'application pour la télécharger.")
            }
        }
        enLigne = TraducteurEnLigne(prefs)
        majPastille(null)
    }

    /** Petit indicateur dans le bandeau : IA en ligne (vert) ou hors ligne (gris/orange). */
    private fun majPastille(r: TraducteurEnLigne.Resultat?) {
        val o = overlay ?: return
        when {
            directActif -> {
                val l = langueDirect?.let { Langues.nomDetecte(it) }.orEmpty()
                o.pastille(if (l.isBlank()) "Interprète en direct" else "Interprète en direct · $l", 0xFF86EFAC.toInt())
            }
            !iaAudio -> o.pastille("Hors ligne · ${langueVosk.nom.lowercase()}", 0xB3FFFFFF.toInt())
            r == null -> {
                val l = langueStable?.let { Langues.nomDetecte(it) }.orEmpty()
                o.pastille(if (l.isBlank()) "IA en ligne" else "IA · $l", 0xFF86EFAC.toInt())
            }
            r.etat == TraducteurEnLigne.Etat.OK -> {
                val l = Langues.nomDetecte(r.langue)
                val cnx = enLigne?.resumeConnexion(r.forme).orEmpty()
                val morceaux = listOf("IA", l, cnx).filter { it.isNotBlank() }
                val couleur = if (r.forme == TraducteurEnLigne.Forme.AUDIO) 0xFF86EFAC.toInt() else 0xFFFDE68A.toInt()
                o.pastille(morceaux.joinToString(" · "), couleur)
            }
            r.etat == TraducteurEnLigne.Etat.IGNORE -> {}
            else -> o.pastille("Secours hors ligne : " + TraducteurEnLigne.messageEtat(r), 0xFFFDBA74.toInt())
        }
    }

    /** Traduction hors ligne (ML Kit), rapide : aperçu et secours. */
    private fun traduireHorsLigne(texte: String, fin: (String?) -> Unit) {
        val tr = traducteur ?: return fin(null)
        tr.translate(texte)
            .addOnSuccessListener { fin(it) }
            .addOnFailureListener {
                Log.w(TAG, "traduction", it)
                fin(null)
            }
    }

    private fun surPartiel(texte: String) {
        if (!enMarche) return
        overlay?.anglais(texte)
        val t = SystemClock.elapsedRealtime()
        if (t < finaleVisibleJusqua) return // laisser lire la phrase précédente
        if (traductionPartielleEnCours || t - dernierePartielle < 700) return
        traductionPartielleEnCours = true
        dernierePartielle = t
        val gen = generation
        traduireHorsLigne(texte) { fr ->
            traductionPartielleEnCours = false
            if (gen == generation && !fr.isNullOrBlank() && enMarche &&
                SystemClock.elapsedRealtime() >= finaleVisibleJusqua
            ) {
                overlay?.sousTitre(fr, provisoire = true)
            }
        }
    }

    /** Mode IA : la phrase reconnue hors ligne s'affiche en attendant la version IA. */
    private fun apercuFinal(texte: String) {
        if (!enMarche) return
        generation++
        val propre = nettoyer(texte) ?: return
        traduireHorsLigne(propre) { fr ->
            if (!fr.isNullOrBlank() && enMarche) overlay?.sousTitre(fr, provisoire = true)
        }
    }

    /** Mode hors ligne : réplique reconnue → traduction ML Kit → voix. */
    private fun surFinaleHorsLigne(texte: String, locuteur: Int) {
        if (!enMarche) return
        generation++
        val propre = nettoyer(texte) ?: return
        traduireHorsLigne(propre) { fr -> publier(propre, fr, locuteur, null) }
    }

    /**
     * Une réplique en cours de traduction. L'IA et la traduction du téléphone font la course :
     * si l'IA répond avant [limite], sa version (fidèle au sens) est dite ; sinon la version
     * du téléphone est dite, et la version IA corrige ensuite le sous-titre sans reparler.
     */
    private class Tour(
        val numero: Int,
        val locuteur: Int,
        var original: String,
        val limite: Long,
        val limiteDure: Long,
    ) {
        var frLocal: String? = null
        var localFini = false
        var frIA: String? = null
        var iaFinie = false
        var iaSansParole = false
        var genre: String? = null
        var publie = false
        var publieParIA = false
    }

    private val tours = ArrayDeque<Tour>()
    private val publies = ArrayDeque<Tour>()
    private var numeroTour = 0
    private var dernierAffiche = -1
    private var derniereForme: TraducteurEnLigne.Forme? = null

    /** Mode IA : la réplique part chez l'IA, et en parallèle chez la traduction du téléphone. */
    private fun surSegmentAudio(pcm: ByteArray, frequence: Int, texteVosk: String, locuteur: Int) {
        if (!enMarche) return
        val ia = enLigne ?: return
        val maintenant = SystemClock.elapsedRealtime()
        val local = texteVosk.isNotBlank() && secoursPossible()
        val textePropre = if (local) nettoyer(texteVosk) else null
        val forme = ia.formeConseillee(textePossible = textePropre != null)
        derniereForme = forme
        val delai = if (textePropre != null) ia.delaiConseille(forme) else 15_000L
        val tour = Tour(numeroTour++, locuteur, textePropre ?: texteVosk, maintenant + delai, maintenant + 20_000L)
        tours.addLast(tour)

        // Course n° 1 : traduction du téléphone (immédiate, sans internet)
        if (textePropre != null) {
            traduireHorsLigne(textePropre) { fr ->
                tour.frLocal = fr
                tour.localFini = true
                avancer()
            }
        } else {
            tour.localFini = true
        }

        // Film déjà en français : une réplique sur 3 suffit pour voir si la langue change.
        val francais = langueStable == "fr" && langue.code == Langues.AUTO
        if (francais) segmentsFrancais++
        val interroger = !francais || segmentsFrancais % 3 == 0

        // Course n° 2 : l'IA (si joignable)
        if (ia.disponible() && interroger) {
            val indice = if (langue.code == Langues.AUTO) langueStable ?: langueProbable else langue.code
            ia.traduire(forme, pcm, frequence, textePropre ?: texteVosk, indice, contexte.toList(), locuteur) { r ->
                main.post { reponseIA(tour, r) }
            }
        } else {
            tour.iaFinie = true
            if (interroger) majPastilleHorsLigne()
        }
        main.postDelayed({ avancer() }, delai + 20)
        main.postDelayed({ avancer() }, tour.limiteDure - maintenant + 20)
        avancer()
    }

    private fun reponseIA(tour: Tour, r: TraducteurEnLigne.Resultat) {
        if (!enMarche) return
        majPastille(r)
        if (r.etat == TraducteurEnLigne.Etat.OK) {
            if (!r.langue.isNullOrBlank()) {
                derniereLangue = r.langue
                // Seule l'écoute du son compte pour reconnaître la langue (pas le texte).
                if (r.forme != TraducteurEnLigne.Forme.TEXTE && r.certitude != "basse") {
                    if (langueProbable == null && r.certitude == "haute") langueProbable = r.langue
                    voterLangue(r.langue)
                }
            }
            val fr = r.texte.orEmpty().trim()
            if (fr.isEmpty() || fr == "-") {
                tour.iaSansParole = true
            } else if (r.langue == "fr") {
                // On parle déjà français : sous-titre seulement, pas de doublage.
                tour.iaSansParole = true
                overlay?.sousTitre(fr, provisoire = false, couleur = Locuteurs.couleur(tour.locuteur))
            } else {
                tour.frIA = fr
                tour.genre = r.genre
                r.original?.takeIf { it.isNotBlank() }?.let { tour.original = it }
            }
        }
        tour.iaFinie = true
        if (tour.publie && !tour.publieParIA) corrigerTard(tour) else avancer()
    }

    /** Publie, dans l'ordre, les répliques dont le résultat est prêt (ou dont le délai est passé). */
    private fun avancer() {
        if (!enMarche) return
        val maintenant = SystemClock.elapsedRealtime()
        while (tours.isNotEmpty()) {
            val t = tours.first()
            val decision: String? = when {
                t.frIA != null -> "ia"
                t.iaFinie && t.iaSansParole -> "rien"
                t.iaFinie && t.localFini -> if (t.frLocal.isNullOrBlank()) "rien" else "local"
                maintenant >= t.limite && t.localFini && !t.frLocal.isNullOrBlank() -> "local"
                maintenant >= t.limiteDure -> if (t.frLocal.isNullOrBlank()) "rien" else "local"
                else -> null
            }
            if (decision == null) break
            tours.removeFirst()
            when (decision) {
                "ia" -> {
                    t.publieParIA = true
                    publier(t.original, t.frIA, t.locuteur, t.genre, t.numero)
                }
                "local" -> publier(t.original, t.frLocal, t.locuteur, null, t.numero)
            }
            t.publie = decision != "rien"
            if (t.publie) {
                publies.addLast(t)
                while (publies.size > 4) publies.removeFirst()
            }
        }
    }

    /** L'IA a répondu après que la version du téléphone a été dite : on corrige en silence. */
    private fun corrigerTard(t: Tour) {
        val fr = t.frIA ?: return
        if (t.numero == dernierAffiche) {
            overlay?.sousTitre(fr, provisoire = false, couleur = Locuteurs.couleur(t.locuteur))
        }
        // Le contexte garde la meilleure version, pour mieux traduire la suite.
        val i = contexte.indexOfLast { it.locuteur == t.locuteur && it.original == t.original }
        if (i >= 0) contexte[i] = Replique(t.locuteur, t.original, fr)
    }

    private fun majPastilleHorsLigne() {
        if (directActif) {
            overlay?.pastille("Interprète en direct · réseau perdu", 0xFFFDBA74.toInt())
            return
        }
        val ia = enLigne ?: return
        overlay?.pastille(
            if (!ia.reseauDisponible) "Pas de réseau : secours hors ligne" else "IA en pause : secours hors ligne",
            0xFFFDBA74.toInt(),
        )
    }

    /** Le texte reconnu hors ligne a-t-il un sens (bonne langue) pour servir de secours ? */
    private fun secoursPossible(): Boolean = when {
        // Langue choisie par l'utilisateur et modèle du téléphone dans cette langue : fiable.
        langue.code != Langues.AUTO && langue.code == langueVosk.code -> true
        // Détection automatique : seulement quand l'IA a CONFIRMÉ (plusieurs fois) que le
        // film parle la langue du modèle du téléphone. Sinon, ses mots seraient du hasard.
        langue.code == Langues.AUTO -> langueStable == langueVosk.code
        else -> false
    }

    /** Dernières langues entendues par l'IA (sur le son), pour stabiliser la détection. */
    private val votesLangue = ArrayDeque<String>()
    private var langueStable: String? = null
    private var langueProbable: String? = null
    private var francaisSignale = false
    private var segmentsFrancais = 0

    private fun voterLangue(code: String) {
        votesLangue.addLast(code)
        while (votesLangue.size > 4) votesLangue.removeFirst()
        val (meilleure, nombre) = votesLangue.groupingBy { it }.eachCount().maxByOrNull { it.value }?.toPair() ?: return
        val avant = langueStable
        langueStable = if (nombre >= 2) meilleure else langueStable
        if (langueStable != avant && langueStable != null) majPastille(null)
        if (langueStable == "fr" && !francaisSignale) {
            francaisSignale = true
            overlay?.statut("Ce film est déjà en français : pas de doublage.")
        }
    }

    /** Réplique finale : affichée (couleur de la personne), gardée en contexte, puis dite. */
    private fun publier(original: String, fr: String?, locuteur: Int, genre: String?, numero: Int = -1) {
        if (fr.isNullOrBlank() || !enMarche) return
        dernierAffiche = numero
        contexte.addLast(Replique(locuteur, original, fr))
        while (contexte.size > 6) contexte.removeFirst()
        finaleVisibleJusqua = SystemClock.elapsedRealtime() + 1_500
        overlay?.anglais(original)
        overlay?.sousTitre(fr, provisoire = false, couleur = Locuteurs.couleur(locuteur))
        voix?.parler(fr, locuteur = locuteur, genre = genre)
    }

    // ---------------------------------------------------------------------------------------
    // Interprète en direct (Gemini Live Translate)
    // ---------------------------------------------------------------------------------------

    private fun directVoulu(): Boolean = iaActive() && prefs.modeDirect && !directIndisponible

    /** Démarre ou arrête l'interprète en direct selon les réglages. */
    private fun majDirect() {
        if (!enMarche) return
        if (directVoulu() && direct == null) demarrerDirect()
        else if (!directVoulu() && direct != null) arreterDirect()
    }

    private fun demarrerDirect() {
        frDirect.setLength(0)
        origDirect.setLength(0)
        aDireDirect.setLength(0)
        langueDirect = null
        lecteurDirect = LecteurDirect(prefs) { parle ->
            main.post {
                voixEnCours = parle
                appliquerModeVideo()
            }
        }.also {
            it.canal = voix?.canal ?: VoixFrancaise.CANAL_MEDIA
            it.demarrer()
        }
        direct = InterpreteDirect(prefs, ecouteurDirect).also { it.demarrer() }
        directActif = true
        overlay?.statut("Connexion à l'interprète en direct…")
        majPastille(null)
    }

    private fun arreterDirect() {
        directActif = false
        direct?.arreter()
        direct = null
        lecteurDirect?.fermer()
        lecteurDirect = null
        majPastille(null)
    }

    private val ecouteurDirect = object : InterpreteDirect.Ecouteur {
        override fun surEtat(etat: InterpreteDirect.Etat, detail: String?) {
            main.post { etatDirect(etat, detail) }
        }

        override fun surOriginal(texte: String, langue: String?) {
            main.post { originalDirect(texte, langue) }
        }

        override fun surTraduction(texte: String) {
            main.post { traductionDirect(texte) }
        }

        override fun surVoix(pcm: ByteArray) {
            if (directActif && prefs.voixIA) lecteurDirect?.jouer(pcm)
        }

        override fun surFinTour() {
            main.post { direDirect(tout = true) }
        }
    }

    private fun etatDirect(etat: InterpreteDirect.Etat, detail: String?) {
        if (!enMarche || direct == null) return
        val o = overlay
        when (etat) {
            InterpreteDirect.Etat.CONNEXION ->
                o?.pastille("Interprète en direct · connexion…", 0xFFFDE68A.toInt())
            InterpreteDirect.Etat.PRET -> {
                if (frDirect.isEmpty()) o?.statut("🎧 Interprète en direct prêt : lancez votre film")
                majPastille(null)
            }
            InterpreteDirect.Etat.RECONNEXION ->
                o?.pastille("Interprète en direct · reconnexion…", 0xFFFDE68A.toInt())
            InterpreteDirect.Etat.LENT ->
                o?.statut("Connexion lente : une partie du son n'a pas pu partir. (Réglages › Connexion › Économie)")
            InterpreteDirect.Etat.INDISPONIBLE -> {
                directIndisponible = true
                arreterDirect()
                o?.statut("Interprète en direct indisponible (${detail ?: "erreur"}) : traduction réplique par réplique.")
                majPastille(null)
            }
        }
    }

    private fun originalDirect(texte: String, langue: String?) {
        if (!directActif) return
        if (texte.isNotEmpty()) {
            fusionner(origDirect, texte)
            if (origDirect.length > 500) origDirect.delete(0, origDirect.length - 300)
            overlay?.origineFin(origDirect.toString().trim())
        }
        var code = langue?.substringBefore('-')?.substringBefore('_')?.lowercase()?.takeIf { it.length in 2..3 }
        if (code == "cmn" || code == "yue" || code == "wuu") code = "zh"
        if (code != null && code != langueDirect) {
            langueDirect = code
            majPastille(null)
            if (code == "fr" && !francaisDirectSignale) {
                francaisDirectSignale = true
                overlay?.statut("Ce film parle français : l'interprète se tait.")
            }
        }
    }

    private fun traductionDirect(texte: String) {
        if (!directActif) return
        fusionner(frDirect, texte)
        val affiche = dernieresPhrases(frDirect.toString(), 2)
        if (frDirect.length > 600) {
            frDirect.setLength(0)
            frDirect.append(affiche)
        }
        overlay?.sousTitre(affiche.trim(), provisoire = false, fin = true)
        // Plus rien pendant 7 s : on efface le sous-titre.
        effacerDirect?.let { main.removeCallbacks(it) }
        effacerDirect = Runnable {
            if (directActif) {
                frDirect.setLength(0)
                overlay?.sousTitre("", provisoire = false)
            }
        }.also { main.postDelayed(it, 7_000) }
        if (!prefs.voixIA) {
            fusionner(aDireDirect, texte)
            direDirect(tout = false)
        }
    }

    /** Voix du téléphone (au lieu de la voix de l'IA) : dit chaque phrase terminée. */
    private fun direDirect(tout: Boolean) {
        if (prefs.voixIA || !directActif) {
            aDireDirect.setLength(0)
            return
        }
        minuterieDire?.let { main.removeCallbacks(it) }
        val t = aDireDirect.toString()
        if (t.isBlank()) return
        val fin = if (tout) t.length else t.indexOfLast { it in ".!?…" } + 1
        if (fin > 0) {
            val phrase = t.substring(0, fin).trim()
            aDireDirect.delete(0, fin)
            if (phrase.isNotEmpty()) voix?.parler(phrase)
        }
        // Le reste (phrase pas finie) est dit après une petite pause.
        if (aDireDirect.isNotBlank()) {
            minuterieDire = Runnable { direDirect(tout = true) }.also { main.postDelayed(it, 1_500) }
        }
    }

    /** Ajoute un morceau de texte reçu (Google envoie des morceaux, parfois le texte entier). */
    private fun fusionner(sb: StringBuilder, morceau: String) {
        if (morceau.isEmpty()) return
        val actuel = sb.toString()
        if (actuel.isNotEmpty() && morceau.length > actuel.length && morceau.startsWith(actuel)) {
            sb.setLength(0)
            sb.append(morceau)
            return
        }
        if (sb.isNotEmpty() && sb.last() in ".,!?;:…" && morceau.first().isLetterOrDigit()) sb.append(' ')
        sb.append(morceau)
    }

    private fun dernieresPhrases(texte: String, n: Int): String {
        val phrases = texte.trim().split(Regex("(?<=[.!?…])\\s+")).filter { it.isNotBlank() }
        return phrases.takeLast(n).joinToString(" ")
    }

    /** Nettoyage de la phrase reconnue (majuscule, point ; mots parasites en anglais). */
    private fun nettoyer(texte: String): String? {
        val mots = texte.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (mots.isEmpty()) return null
        if (langueVosk.code != "en") return mots.joinToString(" ")
        if (mots.all { it.lowercase() in remplissage }) return null
        val phrase = mots.joinToString(" ").replace(Regex("\\bi\\b"), "I")
        return phrase.replaceFirstChar { it.uppercase() } + "."
    }

    // ---------------------------------------------------------------------------------------
    // Réglages modifiés pendant la traduction
    // ---------------------------------------------------------------------------------------

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        when (key) {
            Prefs.K_DEBIT -> voix?.changerDebit()
            Prefs.K_FORCE_VOIX -> {
                voix?.changerForce()
                lecteurDirect?.changerForce()
            }
            Prefs.K_MODE_DIRECT -> majDirect()
            Prefs.K_VOIX_IA -> {
                aDireDirect.setLength(0)
                if (!prefs.voixIA) lecteurDirect?.taire()
            }
            Prefs.K_TAILLE, Prefs.K_ANGLAIS, Prefs.K_LIGNES, Prefs.K_OPACITE -> overlay?.appliquerReglages()
            Prefs.K_EN_LIGNE, Prefs.K_CLE -> {
                if (key == Prefs.K_CLE) directIndisponible = false
                iaAudio = iaActive()
                majDirect()
                majPastille(null)
                verifierLangue()
                if (iaAudio) enLigne?.prechauffer()
            }
            Prefs.K_MODE_VIDEO -> {
                pertesFocus = 0
                appliquerVolumes()
                appliquerModeVideo()
            }
            Prefs.K_VOLUME_FILM, Prefs.K_VOLUME_VOIX -> appliquerVolumes()
            Prefs.K_VOIX -> {
                overlay?.majBoutonVoix()
                if (!prefs.voix) {
                    voix?.taire()
                    lecteurDirect?.taire()
                }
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
        try {
            getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(ecouteurAppareils)
        } catch (_: Exception) {
        }
        arreterSurveillanceReseau()
        tours.clear()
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
        arreterDirect()
        effacerDirect?.let { main.removeCallbacks(it) }
        minuterieDire?.let { main.removeCallbacks(it) }
        overlay?.retirer()
        overlay = null
        voix?.fermer()
        voix = null
        rendreFocus()
        restaurerVolumes(this, prefs)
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
            .setContentText("Doublage français en direct")
            .setOngoing(true)
            .setContentIntent(ouvrir)
            .addAction(0, "Arrêter", stop)
            .build()
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }
}
