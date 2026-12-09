package com.subflow.sources

import com.subflow.models.ContentType
import com.subflow.models.LangCatalog
import com.subflow.models.Release
import com.subflow.models.SubtitleCandidate
import com.subflow.utils.Net
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONObject

/**
 * SubDL API when keyed, otherwise its public server-rendered catalogue.
 */
class SubDLSource(
    private val apiKey: String? = null,
    private val fetchString: suspend (String) -> String? = { Net.getString(it) }
) : SubtitleSource {
    override val name = "SubDL"
    // a key unlocks the full api, so bump to tier 1
    override val tier = if (apiKey != null) 1 else 2

    override val trustsOwnLanguageTag: Boolean get() = true

    override fun prefers(release: Release) = release.type in setOf(
        ContentType.FILM, ContentType.SERIES, ContentType.ANIMATION
    )

    override suspend fun search(release: Release, log: suspend (String) -> Unit): List<SubtitleCandidate> =
        if (apiKey != null) searchApi(release, log) else searchPublic(release)

    private fun wantedLanguages(release: Release): List<String> = buildList {
        add(release.targetLang)
        LangCatalog.codeFor(release.originalLanguage)?.let { if (it !in this) add(it) }
        if ("en" !in this) add("en")
    }

    private suspend fun searchApi(release: Release, log: suspend (String) -> Unit): List<SubtitleCandidate> {
        val params = buildString {
            append("https://api.subdl.com/api/v1/subtitles?api_key=$apiKey")
            append("&languages=" + wantedLanguages(release).joinToString(",") { it.uppercase() })
            append("&film_name=" + java.net.URLEncoder.encode(release.title, "UTF-8"))
            append("&type=" + if (release.type == ContentType.FILM) "movie" else "tv")
            release.season?.let { append("&season_number=$it") }
            release.episode?.let { append("&episode_number=$it") }
            release.year?.let { append("&year=$it") }
        }
        val body = fetchString(params) ?: return emptyList()
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (!json.optBoolean("status", false)) {
            log("SubDL: " + json.optString("error", "?"))
            return emptyList()
        }
        val subs = json.optJSONArray("subtitles") ?: return emptyList()
        return buildList {
            for (i in 0 until subs.length()) {
                val item = subs.optJSONObject(i) ?: continue
                val title = item.optString("release_name")
                val language = normalizeLanguage(item.optString("language"), release) ?: continue
                val url = item.optString("url")
                if (url.isBlank()) continue
                add(SubtitleCandidate(
                    sourceName = name, title = title, language = language,
                    downloadUrl = if (url.startsWith("http")) url else "https://dl.subdl.com$url",
                    score = matchScore(release, title) + languageBonus(language, release)
                ))
            }
        }.sortedByDescending { it.score }
    }

    private suspend fun searchPublic(release: Release): List<SubtitleCandidate> {
        val query = java.net.URLEncoder.encode(release.title, "UTF-8").replace("+", "%20")
        val searchHtml = fetchString("https://subdl.com/search/$query") ?: return emptyList()
        val match = selectTitlePage(Jsoup.parse(searchHtml, "https://subdl.com"), release)
            ?: return emptyList()
        val titleHtml = fetchString(match.url) ?: return emptyList()
        val contentUrl = seasonUrl(Jsoup.parse(titleHtml, "https://subdl.com"), match.url, release.season)
        val out = mutableListOf<SubtitleCandidate>()
        for (code in wantedLanguages(release)) {
            val slug = LangCatalog.englishNameOrCode(code).lowercase().replace(' ', '-')
            val pageUrl = "$contentUrl/$slug"
            val html = fetchString(pageUrl) ?: continue
            out += parsePublicRows(
                Jsoup.parse(html, "https://subdl.com"), release, code, pageUrl, match.title
            ).take(12)
        }
        return out.distinctBy { it.downloadUrl }.sortedByDescending { it.score }
    }

    internal data class TitlePage(val title: String, val year: Int?, val type: String, val url: String)

    internal fun selectTitlePage(doc: Document, release: Release): TitlePage? {
        val candidates = doc.select("a[href^=/subtitle/]").mapNotNull { a ->
            val heading = a.selectFirst("h3")?.text()?.trim() ?: return@mapNotNull null
            val title = heading.replace(Regex("\\s*\\((?:19|20)\\d{2}\\)\\s*$"), "").trim()
            val year = Regex("\\((19|20)\\d{2}\\)\\s*$").find(heading)?.value
                ?.filter(Char::isDigit)?.toIntOrNull()
            val type = a.select("div").firstOrNull { it.text() == "movie" || it.text() == "tv" }
                ?.text().orEmpty()
            TitlePage(title, year, type, a.absUrl("href"))
        }.distinctBy { it.url }
        val wantedType = if (release.type == ContentType.FILM) "movie" else "tv"
        return candidates
            .filter { it.type.isBlank() || it.type == wantedType }
            .filter { release.year == null || it.year == null || kotlin.math.abs(it.year - release.year) <= 1 }
            .maxByOrNull {
                (com.subflow.pipeline.ContentIdentity.fuzzyMatch(release.title, it.title) * 100).toInt() +
                    (if (it.type == wantedType) 20 else 0) +
                    (if (release.year != null && it.year == release.year) 20 else 0)
            }
            ?.takeIf { com.subflow.pipeline.ContentIdentity.fuzzyMatch(release.title, it.title) >= 0.72f }
    }

    internal fun seasonUrl(doc: Document, baseUrl: String, season: Int?): String {
        if (season == null) return baseUrl.trimEnd('/')
        val suffix = "${ordinal(season)}-season"
        return doc.select("a[href]").firstOrNull {
            it.attr("href").trimEnd('/').endsWith("/$suffix") ||
                Regex("\\bseason\\s*0?$season\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.text()) ||
                Regex("\\b0?$season(?:st|nd|rd|th)\\s+season\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.text())
        }?.absUrl("href")?.trimEnd('/') ?: if (season <= 20) "$baseUrl/$suffix" else baseUrl.trimEnd('/')
    }

    internal fun parsePublicRows(
        doc: Document,
        release: Release,
        language: String,
        pageUrl: String,
        catalogueTitle: String = release.title
    ): List<SubtitleCandidate> {
        val matchingContainers = doc.select("[data-language]").filter {
            LangCatalog.codeFor(it.attr("data-language")) == language
        }
        return matchingContainers.flatMap { it.select("[data-row]") }.mapNotNull { row ->
        val from = row.attr("data-episode-from").toIntOrNull()
        val to = row.attr("data-episode-to").toIntOrNull() ?: from
        val wanted = release.episode
        if (wanted != null && from != null && to != null && wanted !in from..to) return@mapNotNull null
        val download = row.selectFirst("a[href^=https://dl.subdl.com/subtitle/]")?.absUrl("href")
            ?: return@mapNotNull null
        val rowName = row.selectFirst("h4")?.text()?.trim().orEmpty()
        val quality = row.parents().firstOrNull { it.hasAttr("data-quality") }
            ?.attr("data-quality").orEmpty()
        val hearingImpaired = row.select("use[href=#sub-i-hi]").isNotEmpty()
        val identityName = buildString {
            append(catalogueTitle)
            release.season?.let { append(" S%02d".format(java.util.Locale.ROOT, it)) }
            if (wanted != null && from == wanted && to == wanted) {
                append("E%02d".format(java.util.Locale.ROOT, wanted))
            }
            if (rowName.isNotBlank()) append(' ').append(rowName)
            if (quality.isNotBlank() && !rowName.contains(quality, true)) append(' ').append(quality)
        }
        SubtitleCandidate(
            sourceName = name, title = identityName, language = language,
            pageUrl = pageUrl, downloadUrl = download,
            score = matchScore(release, identityName) + languageBonus(language, release) -
                (if (hearingImpaired) 4 else 0)
        )
        }.sortedByDescending { it.score }
    }

    internal fun normalizeLanguage(rawValue: String, release: Release): String? {
        val code = LangCatalog.codeFor(rawValue) ?: return null
        return code.takeIf { it in wantedLanguages(release) }
    }

    private fun languageBonus(language: String, release: Release): Int = when (language) {
        release.targetLang -> 12
        LangCatalog.codeFor(release.originalLanguage) -> 6
        "en" -> 3
        else -> 0
    }

    private fun ordinal(n: Int): String = when (n) {
        1 -> "first"; 2 -> "second"; 3 -> "third"; 4 -> "fourth"; 5 -> "fifth"
        6 -> "sixth"; 7 -> "seventh"; 8 -> "eighth"; 9 -> "ninth"; 10 -> "tenth"
        11 -> "eleventh"; 12 -> "twelfth"; 13 -> "thirteenth"; 14 -> "fourteenth"
        15 -> "fifteenth"; 16 -> "sixteenth"; 17 -> "seventeenth"; 18 -> "eighteenth"
        19 -> "nineteenth"; 20 -> "twentieth"
        else -> "${n}th"
    }
}
