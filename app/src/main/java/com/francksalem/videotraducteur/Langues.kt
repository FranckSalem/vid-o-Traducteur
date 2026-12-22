package com.francksalem.videotraducteur

import com.google.mlkit.nl.translate.TranslateLanguage
import java.util.Locale

/**
 * Langue d'un film.
 * @param vosk  modèle de reconnaissance hors ligne (null = seulement avec l'IA en ligne)
 * @param mlkit langue de la traduction hors ligne (null = pas de traduction hors ligne)
 */
data class Langue(val code: String, val nom: String, val vosk: String?, val mlkit: String?) {
    val horsLignePossible: Boolean get() = vosk != null && mlkit != null
}

object Langues {
    const val AUTO = "auto"

    val liste: List<Langue> = listOf(
        Langue(AUTO, "Détection automatique (IA en ligne)", null, null),
        Langue("en", "Anglais", "vosk-model-small-en-us-0.15", TranslateLanguage.ENGLISH),
        Langue("es", "Espagnol", "vosk-model-small-es-0.42", TranslateLanguage.SPANISH),
        Langue("pt", "Portugais", "vosk-model-small-pt-0.3", TranslateLanguage.PORTUGUESE),
        Langue("de", "Allemand", "vosk-model-small-de-0.15", TranslateLanguage.GERMAN),
        Langue("it", "Italien", "vosk-model-small-it-0.22", TranslateLanguage.ITALIAN),
        Langue("ru", "Russe", "vosk-model-small-ru-0.22", TranslateLanguage.RUSSIAN),
        Langue("zh", "Chinois", "vosk-model-small-cn-0.22", TranslateLanguage.CHINESE),
        Langue("ja", "Japonais", "vosk-model-small-ja-0.22", TranslateLanguage.JAPANESE),
        Langue("ko", "Coréen", "vosk-model-small-ko-0.22", TranslateLanguage.KOREAN),
        Langue("hi", "Hindi", "vosk-model-small-hi-0.22", TranslateLanguage.HINDI),
        Langue("tr", "Turc", "vosk-model-small-tr-0.3", TranslateLanguage.TURKISH),
        Langue("nl", "Néerlandais", "vosk-model-small-nl-0.22", TranslateLanguage.DUTCH),
        Langue("pl", "Polonais", "vosk-model-small-pl-0.22", TranslateLanguage.POLISH),
        Langue("uk", "Ukrainien", "vosk-model-small-uk-v3-nano", TranslateLanguage.UKRAINIAN),
        Langue("vi", "Vietnamien", "vosk-model-small-vn-0.4", TranslateLanguage.VIETNAMESE),
        Langue("fa", "Persan", "vosk-model-small-fa-0.42", TranslateLanguage.PERSIAN),
        Langue("ca", "Catalan", "vosk-model-small-ca-0.4", TranslateLanguage.CATALAN),
        Langue("ar", "Arabe (IA en ligne)", null, TranslateLanguage.ARABIC),
        Langue("sw", "Swahili (IA en ligne)", null, TranslateLanguage.SWAHILI),
        Langue("ln", "Lingala (IA en ligne)", null, null),
        Langue("id", "Indonésien (IA en ligne)", null, TranslateLanguage.INDONESIAN),
        Langue("th", "Thaï (IA en ligne)", null, TranslateLanguage.THAI),
    )

    val anglais: Langue get() = liste[1]

    fun parCode(code: String): Langue = liste.firstOrNull { it.code == code } ?: anglais

    /** Nom français d'un code de langue renvoyé par l'IA (« es » → « espagnol »). */
    fun nomDetecte(code: String?): String {
        if (code.isNullOrBlank()) return ""
        liste.firstOrNull { it.code == code && it.code != AUTO }?.let {
            return it.nom.substringBefore(" (").lowercase(Locale.FRENCH)
        }
        return try {
            Locale(code).getDisplayLanguage(Locale.FRENCH).ifBlank { code }
        } catch (_: Exception) {
            code
        }
    }
}
