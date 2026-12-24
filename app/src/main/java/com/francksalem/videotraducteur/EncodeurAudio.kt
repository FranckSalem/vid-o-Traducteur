package com.francksalem.videotraducteur

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Compresse un extrait sonore (PCM 16 bits mono) avant de l'envoyer à l'IA :
 * AAC 16 kHz, 24 kbit/s (≈ 6 Mo/h de parole) ou 12 kbit/s en économie, secours en WAV.
 */
object EncodeurAudio {

    data class Audio(val donnees: ByteArray, val type: String)

    private const val FREQ_ENVOI = 16_000

    /**
     * Prépare l'extrait pour l'envoi : silences du début et de la fin retirés,
     * passage en 16 kHz (largement suffisant pour la voix), compression AAC.
     * [debit] en bit/s : 24 000 (normal) ou 12 000 (économie, connexion faible).
     */
    fun compresser(pcm: ByteArray, frequence: Int, debit: Int = 24_000): Audio {
        val court = rogner(pcm, frequence)
        val voix16 = reechantillonner(court, frequence, FREQ_ENVOI)
        for (d in intArrayOf(debit, 16_000, 24_000).distinct()) {
            val aac = try {
                aacAdts(voix16, FREQ_ENVOI, d)
            } catch (e: Exception) {
                Log.w("EncodeurAudio", "AAC $d impossible", e)
                null
            }
            if (aac != null && aac.size > 100) return Audio(aac, "audio/aac")
        }
        return Audio(wav(voix16, FREQ_ENVOI), "audio/wav")
    }

    /** Retire le silence au début et à la fin (en gardant 0,25 s de marge). */
    fun rogner(pcm: ByteArray, frequence: Int): ByteArray {
        val trame = (frequence / 50) * 2 // 20 ms
        if (pcm.size < trame * 10) return pcm
        fun fort(debutOctet: Int): Boolean {
            var i = debutOctet
            val fin = minOf(debutOctet + trame, pcm.size - 1)
            while (i + 1 < fin) {
                val s = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
                if (s > 1_800 || s < -1_800) return true
                i += 2
            }
            return false
        }
        var debut = 0
        while (debut + trame < pcm.size && !fort(debut)) debut += trame
        var fin = pcm.size - trame
        while (fin > debut && !fort(fin)) fin -= trame
        if (debut >= fin) return pcm
        val marge = (frequence / 4) * 2
        val a = (debut - marge).coerceAtLeast(0) and 1.inv()
        val b = (fin + trame + marge).coerceAtMost(pcm.size) and 1.inv()
        return if (b - a < pcm.size) pcm.copyOfRange(a, b) else pcm
    }

    /** Change la fréquence d'échantillonnage (moyenne des échantillons voisins = filtre simple). */
    fun reechantillonner(pcm: ByteArray, depuis: Int, vers: Int): ByteArray {
        if (depuis == vers) return pcm
        val nEntree = pcm.size / 2
        val nSortie = (nEntree.toLong() * vers / depuis).toInt()
        val sortie = ByteArray(nSortie * 2)
        val pas = depuis.toDouble() / vers
        for (j in 0 until nSortie) {
            val debut = (j * pas).toInt()
            val fin = minOf(((j + 1) * pas).toInt().coerceAtLeast(debut + 1), nEntree)
            var somme = 0
            for (i in debut until fin) {
                somme += (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
            }
            val v = (somme / (fin - debut)).coerceIn(-32768, 32767)
            sortie[2 * j] = (v and 0xFF).toByte()
            sortie[2 * j + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return sortie
    }

    private fun aacAdts(pcm: ByteArray, frequence: Int, debit: Int): ByteArray? {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, frequence, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, debit)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val sortie = ByteArrayOutputStream()
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var pos = 0
            var finEntree = false
            var temps = 0L
            var tours = 0
            while (tours++ < 20_000) {
                if (!finEntree) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx) ?: return null
                        buf.clear()
                        val n = minOf(buf.remaining(), pcm.size - pos) and 1.inv()
                        if (n <= 0) {
                            codec.queueInputBuffer(idx, 0, 0, temps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            finEntree = true
                        } else {
                            buf.put(pcm, pos, n)
                            codec.queueInputBuffer(idx, 0, n, temps, 0)
                            pos += n
                            temps += (n / 2) * 1_000_000L / frequence
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        val b = codec.getOutputBuffer(o)
                        if (b != null) {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val trame = ByteArray(info.size)
                            b.get(trame)
                            sortie.write(enteteAdts(info.size, frequence))
                            sortie.write(trame)
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            codec.release()
        }
        return sortie.toByteArray()
    }

    private fun enteteAdts(taille: Int, frequence: Int): ByteArray {
        val longueur = taille + 7
        val indice = when (frequence) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4; 32000 -> 5
            24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
            else -> 8
        }
        val profil = 2 // AAC LC
        val canaux = 1
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            (((profil - 1) shl 6) or (indice shl 2) or (canaux shr 2)).toByte(),
            (((canaux and 3) shl 6) or (longueur shr 11)).toByte(),
            ((longueur and 0x7FF) shr 3).toByte(),
            (((longueur and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    private fun wav(pcm: ByteArray, frequence: Int): ByteArray {
        val entete = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        entete.put("RIFF".toByteArray())
        entete.putInt(36 + pcm.size)
        entete.put("WAVE".toByteArray())
        entete.put("fmt ".toByteArray())
        entete.putInt(16)
        entete.putShort(1.toShort()) // PCM
        entete.putShort(1.toShort()) // mono
        entete.putInt(frequence)
        entete.putInt(frequence * 2)
        entete.putShort(2.toShort())
        entete.putShort(16.toShort())
        entete.put("data".toByteArray())
        entete.putInt(pcm.size)
        return entete.array() + pcm
    }
}
