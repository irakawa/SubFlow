package com.subflow.sources

import com.subflow.models.ContentType
import com.subflow.models.Release
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class SubDLSourceTest {
    private val source = SubDLSource()

    @Test fun `catalogue selection uses title type and year`() {
        val doc = Jsoup.parse("""
            <a href="/subtitle/wrong/show"><h3>Show (2010)</h3><div>movie</div></a>
            <a href="/subtitle/right/show"><h3>Show (2010)</h3><div>tv</div></a>
        """, "https://subdl.com")
        val selected = source.selectTitlePage(doc,
            Release(title = "Show", year = 2010, type = ContentType.SERIES))
        assertEquals("https://subdl.com/subtitle/right/show", selected?.url)
    }

    @Test fun `public rows keep generic pack unverified until archive inspection`() {
        val doc = Jsoup.parse("""
            <div data-language="turkish"><li data-row data-episode-from data-episode-to>
              <h4>Complete season</h4>
              <a href="https://dl.subdl.com/subtitle/pack.zip">download</a>
            </li></div>
        """, "https://subdl.com")
        val release = Release(title = "Show", season = 1, episode = 6, type = ContentType.SERIES)
        val candidate = source.parsePublicRows(doc, release, "tr", "https://subdl.com/page").single()
        assertTrue(candidate.title.contains("S01"))
        assertFalse(candidate.title.contains("E06"))
    }

    @Test fun `season above twenty follows the real catalogue link`() {
        val doc = Jsoup.parse("""
            <a href="/subtitle/id/show/actual-season-route">Season 21</a>
        """, "https://subdl.com")
        assertEquals(
            "https://subdl.com/subtitle/id/show/actual-season-route",
            source.seasonUrl(doc, "https://subdl.com/subtitle/id/show", 21)
        )
    }

    @Test fun `language normalizer accepts original Japanese and rejects unrelated language`() {
        val release = Release(title = "Anime", originalLanguage = "ja", targetLang = "tr")
        assertEquals("tr", source.normalizeLanguage("Turkish", release))
        assertEquals("ja", source.normalizeLanguage("Japanese", release))
        assertEquals("en", source.normalizeLanguage("English", release))
        assertEquals(null, source.normalizeLanguage("Spanish", release))
    }

    @Test fun `public rows reject a page whose declared language does not match`() {
        val doc = Jsoup.parse("""
            <div data-language="english"><li data-row data-episode-from="6" data-episode-to="6">
              <a href="https://dl.subdl.com/subtitle/wrong.zip">download</a>
            </li></div>
        """, "https://subdl.com")
        val release = Release(title = "Show", season = 1, episode = 6, type = ContentType.SERIES)
        assertTrue(source.parsePublicRows(doc, release, "tr", "https://subdl.com/page").isEmpty())
    }

    @Test fun `keyless public search walks catalogue season and all preferred languages`() = runBlocking {
        val release = Release(
            title = "Show", season = 1, episode = 6, type = ContentType.SERIES,
            targetLang = "tr", originalLanguage = "ja"
        )
        fun languagePage(language: String, id: String) = """
            <div data-language="$language"><li data-row data-episode-from="6" data-episode-to="6">
              <h4>Show.S01E06.WEB-DL</h4>
              <a href="https://dl.subdl.com/subtitle/$id.zip">download</a>
            </li></div>
        """
        val subject = SubDLSource(fetchString = { url -> when {
            "/search/" in url -> "<a href='/subtitle/id/show'><h3>Show (2020)</h3><div>tv</div></a>"
            url.endsWith("/subtitle/id/show") -> "<a href='/subtitle/id/show/first-season'>Season 1</a>"
            url.endsWith("/turkish") -> languagePage("turkish", "tr")
            url.endsWith("/japanese") -> languagePage("japanese", "ja")
            url.endsWith("/english") -> languagePage("english", "en")
            else -> null
        } })

        val results = subject.search(release) {}

        assertEquals(setOf("tr", "ja", "en"), results.map { it.language }.toSet())
        assertTrue(results.all { it.downloadUrl?.startsWith("https://dl.subdl.com/") == true })
    }
}
