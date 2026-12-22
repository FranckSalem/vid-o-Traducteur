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
 * AAC ≈ 32 kbit/s (≈ 15 Mo par heure de film), avec un secours en WAV.
 */
object EncodeurAudio {

    data class Audio(val donnees: ByteArray, val type: String)

    fun compresser(pcm: ByteArray, frequence: Int): Audio {
        val aac = try {
            aacAdts(pcm, frequence)
        } catch (e: Exception) {
            Log.w("EncodeurAudio", "AAC impossible, envoi en WAV", e)
            null
        }
        return if (aac != null && aac.isNotEmpty()) Audio(aac, "audio/aac") else Audio(wav(pcm, frequence), "audio/wav")
    }

    private fun aacAdts(pcm: ByteArray, frequence: Int): ByteArray? {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, frequence, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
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
