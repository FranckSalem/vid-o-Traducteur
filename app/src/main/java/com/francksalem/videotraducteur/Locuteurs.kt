package com.francksalem.videotraducteur

import org.json.JSONObject
import kotlin.math.sqrt

/**
 * Reconnaît « qui parle » : chaque réplique donne une empreinte de voix (vecteur Vosk) ;
 * on la compare aux personnes déjà entendues (similarité cosinus).
 * Personne 1, 2, 3, 4 → numéros 0 à 3.
 */
class Locuteurs {
    private val centres = mutableListOf<FloatArray>()
    private val comptes = mutableListOf<Int>()
    var dernier = 0
        private set

    /** Numéro de la personne qui parle dans ce résultat Vosk (JSON avec « spk »). */
    fun identifier(json: String): Int {
        val v = lireEmpreinte(json) ?: return dernier
        normaliser(v)
        var meilleur = -1
        var sim = -2f
        for (i in centres.indices) {
            val s = produit(centres[i], v)
            if (s > sim) {
                sim = s
                meilleur = i
            }
        }
        val id = when {
            meilleur >= 0 && sim >= SEUIL -> meilleur
            centres.size < MAX -> {
                centres.add(v.copyOf())
                comptes.add(0)
                centres.size - 1
            }
            else -> meilleur
        }
        // Le centre de cette personne s'affine au fil des répliques.
        val c = centres[id]
        val n = comptes[id].coerceAtMost(20)
        for (k in c.indices) c[k] = (c[k] * n + v[k]) / (n + 1)
        normaliser(c)
        comptes[id] = comptes[id] + 1
        dernier = id
        return id
    }

    private fun lireEmpreinte(json: String): FloatArray? = try {
        val o = JSONObject(json)
        val trames = o.optInt("spk_frames", 0)
        val a = o.optJSONArray("spk")
        if (a == null || a.length() == 0 || trames < 40) {
            null
        } else {
            FloatArray(a.length()) { a.optDouble(it, 0.0).toFloat() }
        }
    } catch (_: Exception) {
        null
    }

    private fun normaliser(v: FloatArray) {
        var s = 0f
        for (x in v) s += x * x
        val n = sqrt(s)
        if (n > 0f) for (i in v.indices) v[i] /= n
    }

    private fun produit(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        val n = minOf(a.size, b.size)
        for (i in 0 until n) s += a[i] * b[i]
        return s
    }

    companion object {
        private const val SEUIL = 0.5f
        private const val MAX = 4

        /** Couleur des sous-titres de chaque personne. */
        val COULEURS = intArrayOf(
            0xFFFFFFFF.toInt(), // personne 1 : blanc
            0xFF7DD3FC.toInt(), // personne 2 : bleu clair
            0xFF86EFAC.toInt(), // personne 3 : vert clair
            0xFFF9A8D4.toInt(), // personne 4 : rose
        )

        fun couleur(id: Int): Int = COULEURS[id.coerceAtLeast(0) % COULEURS.size]
    }
}
