package com.francksalem.videotraducteur

import android.content.Context
import android.content.SharedPreferences

/** Réglages de l'application, partagés entre l'écran principal et le service. */
class Prefs(context: Context) {

    val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("reglages", Context.MODE_PRIVATE)

    /** Lire la traduction à voix haute. */
    var voix: Boolean
        get() = sp.getBoolean(K_VOIX, true)
        set(v) = sp.edit().putBoolean(K_VOIX, v).apply()

    /** Afficher aussi le texte anglais reconnu. */
    var anglais: Boolean
        get() = sp.getBoolean(K_ANGLAIS, true)
        set(v) = sp.edit().putBoolean(K_ANGLAIS, v).apply()

    /** Son de la vidéo : [VIDEO_TOUJOURS_BAS], [VIDEO_BAS_PENDANT_VOIX] ou [VIDEO_NORMAL]. */
    var modeVideo: Int
        get() = sp.getInt(K_MODE_VIDEO, VIDEO_TOUJOURS_BAS)
        set(v) = sp.edit().putInt(K_MODE_VIDEO, v).apply()

    /** Renfort de volume de la voix française, en dB (0 à 15). */
    var forceVoix: Int
        get() = sp.getInt(K_FORCE_VOIX, 8)
        set(v) = sp.edit().putInt(K_FORCE_VOIX, v).apply()

    /** Taille du texte français (sp). */
    var taille: Float
        get() = sp.getFloat(K_TAILLE, 20f)
        set(v) = sp.edit().putFloat(K_TAILLE, v).apply()

    /** Vitesse de la voix (1.0 = normale). */
    var debit: Float
        get() = sp.getFloat(K_DEBIT, 1.1f)
        set(v) = sp.edit().putFloat(K_DEBIT, v).apply()

    /** Position verticale de la fenêtre flottante (-1 = position par défaut). */
    var positionY: Int
        get() = sp.getInt(K_POS_Y, -1)
        set(v) = sp.edit().putInt(K_POS_Y, v).apply()

    /** L'explication de la fenêtre « Commencer l'enregistrement » a déjà été montrée. */
    var infoCaptureVue: Boolean
        get() = sp.getBoolean(K_INFO_CAPTURE, false)
        set(v) = sp.edit().putBoolean(K_INFO_CAPTURE, v).apply()

    companion object {
        const val VIDEO_TOUJOURS_BAS = 2
        const val VIDEO_BAS_PENDANT_VOIX = 1
        const val VIDEO_NORMAL = 0

        const val K_VOIX = "voix"
        const val K_ANGLAIS = "anglais"
        const val K_MODE_VIDEO = "mode_video"
        const val K_FORCE_VOIX = "force_voix"
        const val K_TAILLE = "taille"
        const val K_DEBIT = "debit"
        const val K_POS_Y = "position_y"
        const val K_INFO_CAPTURE = "info_capture"
    }
}
