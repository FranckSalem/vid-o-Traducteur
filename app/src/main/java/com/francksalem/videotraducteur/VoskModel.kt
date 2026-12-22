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
 * Modèles Vosk hors ligne, téléchargés une seule fois puis gardés dans l'application :
 * un modèle de reconnaissance par langue (≈ 30 à 80 Mo) et le modèle qui distingue
 * les personnes qui parlent (≈ 13 Mo).
 */
object VoskModel {

    private const val BASE = "https://alphacephei.com/vosk/models/"

    /** Identifiant du modèle qui reconnaît les personnes (locuteurs). */
    const val LOCUTEURS = "spk"
    private const val ZIP_LOCUTEURS = "vosk-model-spk-0.4"

    private fun dossier(ctx: Context, id: String) = File(ctx.filesDir, "vosk-$id")
    private fun marqueur(ctx: Context, id: String) = File(dossier(ctx, id), "chemin.txt")

    /** Modèle de reconnaissance prêt pour cette langue ? (défaut : anglais) */
    fun estPret(ctx: Context, id: String = "en"): Boolean = chemin(ctx, id) != null

    /** Chemin du dossier du modèle, ou null s'il n'est pas installé. */
    fun chemin(ctx: Context, id: String = "en"): String? {
        val m = marqueur(ctx, id)
        if (!m.exists()) return null
        val p = m.readText().trim()
        return if (estDossierModele(File(p))) p else null
    }

    private fun estDossierModele(d: File): Boolean =
        d.isDirectory && (File(d, "am").isDirectory || File(d, "mfcc.conf").isFile)

    /** Télécharge le modèle de reconnaissance de la langue [langue]. Bloquant. */
    fun telecharger(ctx: Context, langue: Langue, progression: (Int) -> Unit) {
        val zip = langue.vosk ?: throw IOException("pas de modèle hors ligne pour ${langue.nom}")
        telecharger(ctx, langue.code, zip, progression)
    }

    /** Télécharge le modèle des locuteurs. Bloquant. */
    fun telechargerLocuteurs(ctx: Context, progression: (Int) -> Unit) =
        telecharger(ctx, LOCUTEURS, ZIP_LOCUTEURS, progression)

    /**
     * Télécharge et installe un modèle. Bloquant : à appeler hors du thread principal.
     * [progression] reçoit 0..100 pendant le téléchargement, puis -1 pendant l'installation.
     */
    fun telecharger(ctx: Context, id: String, nomZip: String, progression: (Int) -> Unit) {
        val dossier = dossier(ctx, id)
        dossier.deleteRecursively()
        dossier.mkdirs()
        val zip = File(ctx.cacheDir, "modele-$id.zip")

        var url = URL("$BASE$nomZip.zip")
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

        val modele = dossier.walkTopDown().firstOrNull { estDossierModele(it) }
            ?: throw IOException("modèle introuvable dans l'archive")
        marqueur(ctx, id).writeText(modele.absolutePath)
    }
}
