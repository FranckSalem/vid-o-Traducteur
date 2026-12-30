package com.francksalem.videotraducteur

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Joue la voix française de l'interprète en direct (son 24 kHz, 16 bits, mono).
 *
 * - Canal « alarme » en doublage fort (volume indépendant du film), sinon « média ».
 * - Amplification (force de la voix) comme la voix du téléphone.
 * - Jamais captée par l'application elle-même (pas d'écho).
 * - Si la voix prend du retard sur le film, elle accélère un peu (sans changer le ton),
 *   au lieu de sauter des phrases.
 */
class LecteurDirect(
    private val prefs: Prefs,
    private val surParle: (Boolean) -> Unit,
) {
    @Volatile var canal: Int = VoixFrancaise.CANAL_MEDIA

    private val file = LinkedBlockingQueue<ByteArray>()
    private val octetsEnFile = AtomicInteger(0)
    @Volatile private var actif = false
    @Volatile private var aVider = false
    private var fil: Thread? = null

    private var piste: AudioTrack? = null
    private var canalPiste = -1
    private var amplificateur: LoudnessEnhancer? = null
    private var vitesse = 1f

    fun demarrer() {
        actif = true
        fil = Thread({ boucle() }, "voix-direct").also { it.start() }
    }

    fun jouer(pcm: ByteArray) {
        if (!actif || !prefs.voix || pcm.isEmpty()) return
        file.add(pcm)
        octetsEnFile.addAndGet(pcm.size)
    }

    /** Coupe ce qui reste à dire (bouton voix coupée). */
    fun taire() {
        file.clear()
        octetsEnFile.set(0)
        aVider = true
    }

    fun changerForce() {
        try {
            amplificateur?.setTargetGain(prefs.forceVoix * 100)
        } catch (_: Exception) {
        }
    }

    fun fermer() {
        actif = false
        file.clear()
        fil?.interrupt()
        fil = null
    }

    private fun boucle() {
        var parle = false
        var videsDeSuite = 0
        try {
            while (actif) {
                val m = file.poll(250, TimeUnit.MILLISECONDS)
                if (aVider) {
                    aVider = false
                    piste?.let {
                        try {
                            it.pause()
                            it.flush()
                            it.play()
                        } catch (_: Exception) {
                        }
                    }
                }
                if (m == null) {
                    videsDeSuite++
                    if (parle && videsDeSuite >= 3) {
                        parle = false
                        surParle(false)
                    }
                    continue
                }
                videsDeSuite = 0
                val reste = octetsEnFile.addAndGet(-m.size).coerceAtLeast(0)
                if (!parle) {
                    parle = true
                    surParle(true)
                }
                val p = pisteOk() ?: continue
                regler(p, reste / OCTETS_PAR_SECONDE.toFloat())
                // Plus de 15 s de retard : on rattrape le film (rare, connexion très irrégulière).
                if (reste > OCTETS_PAR_SECONDE * 15) {
                    while (octetsEnFile.get() > OCTETS_PAR_SECONDE * 6) {
                        val vieux = file.poll() ?: break
                        octetsEnFile.addAndGet(-vieux.size)
                    }
                }
                var fait = 0
                while (fait < m.size && actif && !aVider) {
                    val w = p.write(m, fait, m.size - fait)
                    if (w <= 0) break
                    fait += w
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(TAG, "lecture", e)
        } finally {
            libererPiste()
            if (parle) surParle(false)
        }
    }

    /** Accélère un peu la voix quand elle est en retard sur le film. */
    private fun regler(p: AudioTrack, retard: Float) {
        val voulu = when {
            retard > 8f -> 1.3f
            retard > 4f -> 1.2f
            retard > 2f -> 1.1f
            else -> 1f
        }
        if (voulu == vitesse) return
        vitesse = voulu
        try {
            p.playbackParams = PlaybackParams().setSpeed(voulu).setPitch(1f)
        } catch (e: Exception) {
            Log.w(TAG, "vitesse", e)
        }
    }

    private fun pisteOk(): AudioTrack? {
        val c = canal
        piste?.let { if (canalPiste == c) return it }
        libererPiste()
        return try {
            val attributs = AudioAttributes.Builder()
                .setUsage(if (c == VoixFrancaise.CANAL_FORT) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(FREQUENCE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val min = AudioTrack.getMinBufferSize(FREQUENCE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val p = AudioTrack.Builder()
                .setAudioAttributes(attributs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(min * 2, OCTETS_PAR_SECONDE / 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            amplificateur = try {
                LoudnessEnhancer(p.audioSessionId).also {
                    it.setTargetGain(prefs.forceVoix * 100)
                    it.enabled = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "amplification", e)
                null
            }
            p.play()
            vitesse = 1f
            canalPiste = c
            piste = p
            p
        } catch (e: Exception) {
            Log.e(TAG, "piste audio", e)
            null
        }
    }

    private fun libererPiste() {
        try {
            amplificateur?.release()
        } catch (_: Exception) {
        }
        amplificateur = null
        try {
            piste?.stop()
        } catch (_: Exception) {
        }
        try {
            piste?.release()
        } catch (_: Exception) {
        }
        piste = null
        canalPiste = -1
    }

    companion object {
        private const val TAG = "LecteurDirect"
        private const val FREQUENCE = 24_000
        private const val OCTETS_PAR_SECONDE = FREQUENCE * 2
    }
}
