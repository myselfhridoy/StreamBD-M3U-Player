package com.streambd.iptv.data.vod

data class ParsedSeries(
    val series: String,
    val season: Int?,
    val episode: Int?,
    val title: String,
)

/** ⚠ নামযুক্ত গ্রুপ (`(?<name>…)` + `groups["name"]`) এখানে চলবে না: Matcher.start(String) API 26+, TX3 (API 25)-এ NoSuchMethodError। নম্বরযুক্ত গ্রুপই রাখো। */
object SeriesTitleParser {

    private val patterns = listOf(
        Regex(
            """^(.+?)[\s._-]*[Ss](\d{1,2})[\s._-]*[Ee](\d{1,3})\b[\s._:-]*(.*)$""",
        ),
        Regex(
            """^(.+?)[\s._-]+(\d{1,2})[xX](\d{1,3})\b[\s._:-]*(.*)$""",
        ),
        Regex(
            """^(.+?)\s+[Ss]eason\s+(\d{1,2})\s+[Ee]pisode\s+(\d{1,3})\b[\s._:-]*(.*)$""",
            RegexOption.IGNORE_CASE,
        ),
    )

    fun parse(rawName: String): ParsedSeries {
        val name = rawName.trim()
        for (pattern in patterns) {
            val match = pattern.find(name) ?: continue
            val series = match.groups[1]?.value
                ?.trim()
                ?.trimEnd('-', '.', '_', ' ')
                ?.trim()
                .orEmpty()
            if (series.isBlank()) continue

            val season = match.groups[2]?.value?.toIntOrNull()
            val episode = match.groups[3]?.value?.toIntOrNull()
            val title = match.groups[4]?.value
                ?.trim()
                ?.trimStart('-', '.', ':', ' ')
                ?.trim()
                .orEmpty()
            return ParsedSeries(series, season, episode, title.ifBlank { name })
        }
        return ParsedSeries(name, null, null, name)
    }
}
