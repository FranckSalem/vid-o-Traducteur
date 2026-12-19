package com.francksalem.videotraducteur

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Modèle de reconnaissance vocale anglaise (Vosk, hors ligne, ≈ 40 Mo).
 * Téléchargé une seule fois puis gardé dans la mémoire de l'application.
 */
object VoskModel {

    private const val URL_MODELE =
        "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

    private fun dossier(ctx: Context) = File(ctx.filesDir, "vosk-en")
    private fun marqueur(ctx: Context) = File(dossier(ctx), "chemin.txt")

    fun estPret(ctx: Context): Boolean = chemin(ctx) != null

    /** Chemin du dossier du modèle, ou null s'il n'est pas installé. */
    fun chemin(ctx: Context): String? {
        val m = marqueur(ctx)
        if (!m.exists()) return null
        val p = m.readText().trim()
        return if (File(p, "am").isDirectory) p else null
    }

    /**
     * Télécharge et installe le modèle. Bloquant : à appeler hors du thread principal.
     * [progression] reçoit 0..100 pendant le téléchargement, puis -1 pendant l'installation.
     */
    fun telecharger(ctx: Context, progression: (Int) -> Unit) {
        val dossier = dossier(ctx)
        dossier.deleteRecursively()
        dossier.mkdirs()
        val zip = File(ctx.cacheDir, "modele-en.zip")

        var url = URL(URL_MODELE)
        var conn: HttpURLConnection
        var redirections = 0
        while (true) {
            conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code in 300..399 && redirections < 5) {
                val destination = conn.getHeaderField("Location")
                conn.disconnect()
                url = URL(url, destination)
                redirections++
                continue
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                throw IOException("le serveur a répondu $code")
            }
            break
        }

        val total = conn.contentLengthLong
        conn.inputStream.use { entree ->
            zip.outputStream().use { sortie ->
                val tampon = ByteArray(64 * 1024)
                var lu = 0L
                var dernier = -1
                while (true) {
                    val n = entree.read(tampon)
                    if (n < 0) break
                    sortie.write(tampon, 0, n)
                    lu += n
                    if (total > 0) {
                        val p = (lu * 100 / total).toInt()
                        if (p != dernier) {
                            dernier = p
                            progression(p)
                        }
                    }
                }
            }
        }
        conn.disconnect()

        progression(-1)
        val racine = dossier.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zip))).use { zis ->
            var entree = zis.nextEntry
            while (entree != null) {
                val f = File(dossier, entree.name)
                if (!f.canonicalPath.startsWith(racine)) throw IOException("archive invalide")
                if (entree.isDirectory) {
                    f.mkdirs()
                } else {
                    f.parentFile?.mkdirs()
                    FileOutputStream(f).use { zis.copyTo(it) }
                }
                zis.closeEntry()
                entree = zis.nextEntry
            }
        }
        zip.delete()

        val modele = dossier.walkTopDown().firstOrNull { it.isDirectory && File(it, "am").isDirectory }
            ?: throw IOException("modèle introuvable dans l'archive")
        marqueur(ctx).writeText(modele.absolutePath)
    }
}
