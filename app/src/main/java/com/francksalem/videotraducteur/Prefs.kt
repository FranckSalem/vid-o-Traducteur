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

    /** Afficher aussi le texte original (langue du film). */
    var anglais: Boolean
        get() = sp.getBoolean(K_ANGLAIS, false)
        set(v) = sp.edit().putBoolean(K_ANGLAIS, v).apply()

    /** Son du film : [VIDEO_DOUBLAGE_FORT], [VIDEO_TOUJOURS_BAS], [VIDEO_BAS_PENDANT_VOIX] ou [VIDEO_NORMAL]. */
    var modeVideo: Int
        get() = sp.getInt(K_MODE_VIDEO, VIDEO_DOUBLAGE_FORT)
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

    /** Traduction en ligne par l'IA (Gemini). */
    var enLigne: Boolean
        get() = sp.getBoolean(K_EN_LIGNE, false)
        set(v) = sp.edit().putBoolean(K_EN_LIGNE, v).apply()

    /** Clé API Gemini (gardée seulement sur le téléphone). */
    var cleApi: String
        get() = sp.getString(K_CLE, "") ?: ""
        set(v) = sp.edit().putString(K_CLE, v).apply()

    /** Dernier modèle IA qui a fonctionné. */
    var modele: String
        get() = sp.getString(K_MODELE, "") ?: ""
        set(v) = sp.edit().putString(K_MODELE, v).apply()

    /** Réglage de « réflexion » accepté par le modèle [modeleVariante] (voir TraducteurEnLigne). */
    var variante: Int
        get() = sp.getInt(K_VARIANTE, 0)
        set(v) = sp.edit().putInt(K_VARIANTE, v).apply()
    var modeleVariante: String
        get() = sp.getString(K_MODELE_VARIANTE, "") ?: ""
        set(v) = sp.edit().putString(K_MODELE_VARIANTE, v).apply()

    /** Interprète en direct (Gemini Live Translate) plutôt que réplique par réplique. */
    var modeDirect: Boolean
        get() = sp.getBoolean(K_MODE_DIRECT, true)
        set(v) = sp.edit().putBoolean(K_MODE_DIRECT, v).apply()

    /** Interprète en direct : voix de l'IA (imite les acteurs) ou voix française du téléphone. */
    var voixIA: Boolean
        get() = sp.getBoolean(K_VOIX_IA, true)
        set(v) = sp.edit().putBoolean(K_VOIX_IA, v).apply()

    /** Modèle d'interprétation simultanée qui a marché la dernière fois. */
    var modeleDirect: String
        get() = sp.getString(K_MODELE_DIRECT, "") ?: ""
        set(v) = sp.edit().putString(K_MODELE_DIRECT, v).apply()

    /** Placement des réglages accepté par Google pour ce modèle (0 à 2). */
    var varianteDirect: Int
        get() = sp.getInt(K_VARIANTE_DIRECT, 0)
        set(v) = sp.edit().putInt(K_VARIANTE_DIRECT, v).apply()

    /** Modèle IA retenu pour écouter le son (souvent différent de celui du texte). */
    var modeleAudio: String
        get() = sp.getString(K_MODELE_AUDIO, "") ?: ""
        set(v) = sp.edit().putString(K_MODELE_AUDIO, v).apply()

    /** Réglage de « réflexion » accepté par chaque modèle (« modèle=n;modèle2=m »). */
    var variantes: String
        get() = sp.getString(K_VARIANTES, "") ?: ""
        set(v) = sp.edit().putString(K_VARIANTES, v).apply()

    /** Nombre maximum de lignes de sous-titres (1 à 4). */
    var lignesMax: Int
        get() = sp.getInt(K_LIGNES, 2)
        set(v) = sp.edit().putInt(K_LIGNES, v).apply()

    /** Opacité du fond des sous-titres, en % (0 à 95). */
    var opacite: Int
        get() = sp.getInt(K_OPACITE, 55)
        set(v) = sp.edit().putInt(K_OPACITE, v).apply()

    /** Position de la bulle réduite (-1 = par défaut). */
    var bulleX: Int
        get() = sp.getInt(K_BULLE_X, -1)
        set(v) = sp.edit().putInt(K_BULLE_X, v).apply()
    var bulleY: Int
        get() = sp.getInt(K_BULLE_Y, -1)
        set(v) = sp.edit().putInt(K_BULLE_Y, v).apply()

    /** Langue du film (code, ou [Langues.AUTO] pour la détection automatique en ligne). */
    var langue: String
        get() = sp.getString(K_LANGUE, "en") ?: "en"
        set(v) = sp.edit().putString(K_LANGUE, v).apply()

    /** Doublage fort : volume du film pendant la traduction, en % du maximum. */
    var volumeFilm: Int
        get() = sp.getInt(K_VOLUME_FILM, 10)
        set(v) = sp.edit().putInt(K_VOLUME_FILM, v).apply()

    /** Doublage fort : volume de la voix française, en % du maximum. */
    var volumeVoix: Int
        get() = sp.getInt(K_VOLUME_VOIX, 100)
        set(v) = sp.edit().putInt(K_VOLUME_VOIX, v).apply()

    /** Une voix différente pour chaque personne qui parle. */
    var voixParPersonne: Boolean
        get() = sp.getBoolean(K_VOIX_PERSONNE, true)
        set(v) = sp.edit().putBoolean(K_VOIX_PERSONNE, v).apply()

    /** Volumes du téléphone à remettre après la traduction (-1 = rien à remettre). */
    var volumeMediaAvant: Int
        get() = sp.getInt(K_VOL_MEDIA_AVANT, -1)
        set(v) = sp.edit().putInt(K_VOL_MEDIA_AVANT, v).apply()
    var volumeAlarmeAvant: Int
        get() = sp.getInt(K_VOL_ALARME_AVANT, -1)
        set(v) = sp.edit().putInt(K_VOL_ALARME_AVANT, v).apply()

    /** Connexion en ligne : [QUALITE_AUTO], [QUALITE_ECONOMIE] ou [QUALITE_MAX]. */
    var qualiteEnLigne: Int
        get() = sp.getInt(K_QUALITE, QUALITE_AUTO)
        set(v) = sp.edit().putInt(K_QUALITE, v).apply()

    /** L'explication de la fenêtre « Commencer l'enregistrement » a déjà été montrée. */
    var infoCaptureVue: Boolean
        get() = sp.getBoolean(K_INFO_CAPTURE, false)
        set(v) = sp.edit().putBoolean(K_INFO_CAPTURE, v).apply()

    companion object {
        const val QUALITE_AUTO = 0
        const val QUALITE_ECONOMIE = 1
        const val QUALITE_MAX = 2

        const val VIDEO_DOUBLAGE_FORT = 3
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
        const val K_EN_LIGNE = "en_ligne"
        const val K_CLE = "cle_api"
        const val K_MODELE = "modele_ia"
        const val K_LIGNES = "lignes_max"
        const val K_OPACITE = "opacite"
        const val K_BULLE_X = "bulle_x"
        const val K_BULLE_Y = "bulle_y"
        const val K_LANGUE = "langue_film"
        const val K_VOLUME_FILM = "volume_film"
        const val K_VOLUME_VOIX = "volume_voix"
        const val K_VOIX_PERSONNE = "voix_par_personne"
        const val K_VOL_MEDIA_AVANT = "vol_media_avant"
        const val K_VOL_ALARME_AVANT = "vol_alarme_avant"
        const val K_QUALITE = "qualite_en_ligne"
        const val K_VARIANTE = "variante_reflexion"
        const val K_MODELE_AUDIO = "modele_ia_audio"
        const val K_MODE_DIRECT = "mode_direct"
        const val K_VOIX_IA = "voix_ia_direct"
        const val K_MODELE_DIRECT = "modele_direct"
        const val K_VARIANTE_DIRECT = "variante_direct"
        const val K_VARIANTES = "variantes_reflexion"
        const val K_MODELE_VARIANTE = "modele_variante"
    }
}
