package com.subflow.sources

import com.subflow.models.ContentType
import com.subflow.models.LangCatalog
import com.subflow.models.Release
import com.subflow.models.SubtitleCandidate
import com.subflow.utils.Net
import org.json.JSONObject

/**
 * SubSource REST API v1. Needs a free key from subsource.net/api-docs, sent as the
 * X-API-Key header. Skipped without one. Good Turkish coverage.
 */
class SubSourceSource(private val apiKey: String? = null) : SubtitleSource {
    override val name = "SubSource"
    override val tier = 1

    private val api = "https://api.subsource.net/api/v1"
    private val auth: Map<String, String>
        get() = apiKey?.let { mapOf("X-API-Key" to it) } ?: emptyMap()

    override val trustsOwnLanguageTag: Boolean get() = true

    override fun prefers(release: Release) =
        release.type == ContentType.FILM || release.type == ContentType.SERIES

    override suspend fun search(release: Release, log: suspend (String) -> Unit): List<SubtitleCandidate> {
        if (apiKey == null) return emptyList()
        val query = buildString {
            append("$api/movies/search?searchType=text&q=").append(java.net.URLEncoder.encode(release.title, "UTF-8"))
            append("&type=").append(if (release.type == ContentType.FILM) "movie" else "series")
            release.season?.let { append("&season=$it") }
            release.year?.let { append("&year=$it") }
        }
        val (searchBody, searchError) = Net.getStringDetailed(query, auth)
        if (searchBody == null) {
            log(com.subflow.utils.L10n.t(com.subflow.R.string.log_source_error, name, searchError ?: "?"))
            return emptyList()
        }
        val found = runCatching { JSONObject(searchBody).optJSONArray("data") }.getOrNull() ?: return emptyList()
        val movie = (0 until found.length()).mapNotNull { found.optJSONObject(it) }
            .filter { release.season == null || it.optInt("season", release.season) == release.season }
            .maxByOrNull { m ->
                val titleScore = maxOf(
                    com.subflow.pipeline.ContentIdentity.fuzzyMatch(release.title, m.optString("title")),
                    com.subflow.pipeline.ContentIdentity.fuzzyMatch(release.title, m.optString("alternateTitle"))
                )
                titleScore * 100 + if (release.year != null && m.optInt("releaseYear") == release.year) 20 else 0
            } ?: return emptyList()
        val movieId = movie.optLong("movieId", 0L).takeIf { it > 0 } ?: return emptyList()
        val movieTitle = movie.optString("title").ifBlank { release.title }

        val target = release.targetLang
        val out = mutableListOf<SubtitleCandidate>()
        for ((code, langName) in listOf(target to LangCatalog.englishName(target).lowercase(), "en" to "english").distinct()) {
            val (body, _) = Net.getStringDetailed("$api/subtitles?movieId=$movieId&language=$langName", auth)
            val data = body?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() } ?: continue
            for (i in 0 until data.length()) {
                val sub = data.optJSONObject(i) ?: continue
                val id = sub.optLong("subtitleId", 0L).takeIf { it > 0 } ?: continue
                val infos = sub.optJSONArray("releaseInfo")
                val releaseName = (0 until (infos?.length() ?: 0)).map { infos!!.optString(it) }
                    .firstOrNull { it.isNotBlank() }
                val title = releaseName ?: buildString {
                    append(movieTitle)
                    release.season?.let { append(" S%02d".format(java.util.Locale.ROOT, it)) }
                }
                out += SubtitleCandidate(
                    sourceName = name, title = title, language = code,
                    downloadUrl = "$api/subtitles/$id/download",
                    headers = auth,
                    score = matchScore(release, title) + if (code == target) 10 else 0
                )
            }
            if (out.any { it.language == target }) break
        }
        return out.sortedByDescending { it.score }
    }
}
