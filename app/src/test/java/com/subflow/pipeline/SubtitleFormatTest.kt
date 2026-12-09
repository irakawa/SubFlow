package com.subflow.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleFormatTest {

    @Test
    fun `cues without an index line are still read`() {
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:03.000 align:start position:10%
            First line

            00:00:04.500 --> 00:00:06.000
            Second line
        """.trimIndent()
        val cues = SyncEngine.parseSrt(vtt)
        assertEquals(listOf("First line", "Second line"), cues.map { it.text })
        assertEquals(1000L, cues[0].startMs)
        assertEquals(6000L, cues[1].endMs)
    }

    @Test
    fun `indexed srt still parses the same way`() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nA\n\n2\n00:00:03,000 --> 00:00:04,000\nB\nC\n"
        val cues = SyncEngine.parseSrt(srt)
        assertEquals(listOf(1, 2), cues.map { it.index })
        assertEquals("B\nC", cues[1].text)
    }

    @Test
    fun `dialogue cues get one speaker per line again`() {
        assertEquals(
            "- Bekle.\n- Hayır, dinle beni.",
            SyncEngine.reflow("- Wait.\n- No, listen to me.", "- Bekle. - Hayır, dinle beni.")
        )
    }

    @Test
    fun `a long two-line cue is wrapped near the middle`() {
        val out = SyncEngine.reflow(
            "I told you to stay here\nand wait for me.",
            "Sana burada kalıp beni beklemeni söylemiştim, anladın mı?"
        )
        val lines = out.split('\n')
        assertEquals(2, lines.size)
        assertEquals("Sana burada kalıp beni beklemeni söylemiştim, anladın mı?", lines.joinToString(" "))
    }

    @Test
    fun `a long line is wrapped even when the source was one line`() {
        val out = SyncEngine.reflow(
            "And so, my fellow Americans, ask not what your country can do for you.",
            "Öyleyse, Amerikalı yurttaşlarım, ülkenizin sizin için ne yapabileceğini sormayın."
        )
        assertEquals(2, out.split('\n').size)
    }

    @Test
    fun `single-line sources and short lines are left alone`() {
        assertEquals("Nereye gidiyorsun?", SyncEngine.reflow("Where are you going?", "Nereye gidiyorsun?"))
        assertEquals("Kısa satır.", SyncEngine.reflow("Short\nline.", "Kısa satır."))
    }

    @Test
    fun `deepl gets the language codes it accepts`() {
        assertEquals("TR", TranslationEngine.deeplTarget("tr"))
        assertEquals("EN-US", TranslationEngine.deeplTarget("en"))
        assertEquals("PT-PT", TranslationEngine.deeplTarget("pt"))
        assertEquals("https://api-free.deepl.com", TranslationEngine.deeplHost("abc:fx"))
        assertEquals("https://api.deepl.com", TranslationEngine.deeplHost("abc"))
    }
}
