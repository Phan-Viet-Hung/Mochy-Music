// the languages picked for AI listening: one or more, Vietnamese by default, stored as a comma separated list

package com.mochyy.mochymusic.lyrics

import java.util.Locale

object AiListenLanguages {
    const val Default = "vi"

    data class Option(val code: String, val label: String)

    // native names so the row reads the same in every app language
    val options = listOf(
        Option("vi", "Tiếng Việt"),
        Option("en", "English"),
        Option("zh", "中文"),
        Option("ja", "日本語"),
        Option("ko", "한국어"),
        Option("fr", "Français"),
        Option("es", "Español"),
        Option("pt", "Português"),
        Option("de", "Deutsch"),
        Option("it", "Italiano"),
        Option("ru", "Русский"),
        Option("uk", "Українська"),
        Option("th", "ไทย"),
        Option("id", "Bahasa Indonesia"),
        Option("ms", "Bahasa Melayu"),
        Option("tl", "Filipino"),
        Option("tr", "Türkçe"),
        Option("ar", "العربية"),
        Option("hi", "हिन्दी"),
        Option("nl", "Nederlands"),
        Option("pl", "Polski"),
        Option("sv", "Svenska"),
    )

    private fun clean(codes: Collection<String>): List<String> = codes
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotBlank() }
        .distinct()

    fun parse(raw: String?): List<String> =
        clean(raw.orEmpty().split(',')).ifEmpty { listOf(Default) }

    fun serialize(codes: Collection<String>): String =
        clean(codes).ifEmpty { listOf(Default) }.joinToString(",")

    fun includesVietnamese(codes: List<String>): Boolean =
        codes.any { it.substringBefore('-') == "vi" }

    /** The writing system the picked languages share, or null when they mix scripts or one is unknown. */
    fun expectedScript(codes: List<String>): String? {
        val scripts = codes.map { LyricsFinder.scriptOfLanguage(it) }
        // a language whose script is not mapped would otherwise be ignored and a mixed pick could look uniform
        if (scripts.any { it == null }) return null
        return scripts.filterNotNull().distinct().singleOrNull()
    }
}
