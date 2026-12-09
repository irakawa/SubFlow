package com.subflow.models

// languages the free translation providers can handle
data class TargetLang(
    val code: String,        // ISO 639-1, for translation APIs
    val threeLetter: String, // for ffmpeg / BSPlayer
    val englishName: String, // for site scraping filters
    val nativeName: String   // shown in the UI
)

object LangCatalog {

    val supported: List<TargetLang> = listOf(
        TargetLang("tr", "tur", "Turkish", "Türkçe"),
        TargetLang("en", "eng", "English", "English"),
        TargetLang("de", "ger", "German", "Deutsch"),
        TargetLang("es", "spa", "Spanish", "Español"),
        TargetLang("fr", "fre", "French", "Français"),
        TargetLang("it", "ita", "Italian", "Italiano"),
        TargetLang("pt", "por", "Portuguese", "Português"),
        TargetLang("ru", "rus", "Russian", "Русский"),
        TargetLang("ar", "ara", "Arabic", "العربية"),
        TargetLang("id", "ind", "Indonesian", "Bahasa Indonesia"),
        TargetLang("pl", "pol", "Polish", "Polski"),
        TargetLang("nl", "dut", "Dutch", "Nederlands")
    )

    fun byCode(code: String): TargetLang =
        supported.firstOrNull { it.code == code } ?: supported.first()

    fun englishName(code: String): String = byCode(code).englishName

    fun threeLetter(code: String): String = byCode(code).threeLetter

    fun nativeName(code: String): String = byCode(code).nativeName

    fun codeFor(value: String?): String? = when (value?.trim()?.lowercase()) {
        "tr", "tur", "turkish", "türkçe" -> "tr"
        "en", "eng", "english" -> "en"
        "ja", "jp", "jpn", "japanese", "japonca" -> "ja"
        "zh", "cn", "zho", "chi", "chinese", "mandarin", "çince" -> "zh"
        "ko", "kr", "kor", "korean", "korece" -> "ko"
        "de", "ger", "deu", "german" -> "de"
        "es", "spa", "spanish" -> "es"
        "fr", "fre", "fra", "french" -> "fr"
        "it", "ita", "italian" -> "it"
        "pt", "por", "portuguese" -> "pt"
        "ru", "rus", "russian" -> "ru"
        "ar", "ara", "arabic" -> "ar"
        "id", "ind", "indonesian" -> "id"
        "pl", "pol", "polish" -> "pl"
        "nl", "dut", "nld", "dutch" -> "nl"
        else -> null
    }

    fun englishNameOrCode(code: String): String =
        supported.firstOrNull { it.code == code }?.englishName ?: when (code) {
            "ja" -> "Japanese"
            "zh" -> "Chinese"
            "ko" -> "Korean"
            else -> code
        }
}
