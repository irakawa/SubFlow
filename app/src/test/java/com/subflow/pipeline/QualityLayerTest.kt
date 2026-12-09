package com.subflow.pipeline

import com.subflow.models.Release
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityLayerTest {

    private val post = PostProcessor("tr")

    @Test
    fun `turkish reduplication survives the grammar pass`() {
        assertEquals("Yavaş yavaş gel.", post.fixGrammar("yavaş yavaş gel."))
        assertEquals("Hadi hadi, çabuk çabuk!", post.fixGrammar("Hadi hadi, çabuk çabuk!"))
    }

    @Test
    fun `an object before sahip olmak is not cut off`() {
        assertEquals("Bir köpeğe sahip olmak istiyorum.", post.fixGrammar("Bir köpeğe sahip olmak istiyorum."))
        assertEquals("Hiçbir şeye sahip değilim.", post.fixGrammar("Hiçbir şeye sahip değilim."))
    }

    @Test
    fun `hyphenated words are not stutters`() {
        assertEquals("X-Men burada.", StutterPreserver.apply("X-Men are here.", "X-Men burada."))
        assertEquals("Dosyaları bana gönder.", StutterPreserver.apply("E-mail me the files.", "Dosyaları bana gönder."))
    }

    @Test
    fun `a real stutter is still restored`() {
        assertEquals("B-bana bakma!", StutterPreserver.apply("D-don't look at me!", "Bana bakma!"))
        assertEquals("N-ne yapıyorsun?", StutterPreserver.apply("W-what are you doing?", "Ne yapıyorsun?"))
        assertEquals("A-aptal!", StutterPreserver.apply("B-baka!", "Aptal!"))
    }

    @Test
    fun `a capitalised word used as a name in the source is protected`() {
        assertTrue("Dick" in MegaDictionary.namesIn("Get in the car, Dick."))
        assertTrue("Dick" in MegaDictionary.namesIn("Dick, come here."))
        assertFalse("Dick" in MegaDictionary.namesIn("Dick move, man."))
    }

    @Test
    fun `ass drawings are dropped and cues come out in time order`() {
        val ass = """
            [Script Info]
            [Events]
            Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,Second
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,First\hline
            Dialogue: 0,0:00:01.00,0:00:09.00,Sign,,0,0,0,,{\p1}m 0 0 l 100 0 100 100
        """.trimIndent()
        val cues = SyncEngine.parseSrt(com.subflow.utils.FileUtils.assToSrt(ass))
        assertEquals(listOf("First line", "Second"), cues.map { it.text })
    }

    @Test
    fun `simultaneous cues are not trimmed to nothing`() {
        val srt = "1\n00:00:01,000 --> 00:00:05,000\nTop sign\n\n2\n00:00:01,000 --> 00:00:03,000\nDialogue\n\n" +
            "3\n00:00:04,800 --> 00:00:06,000\nNext\n"
        val cues = SyncEngine.parseSrt(SyncEngine.validateAndSync(Release(title = "x"), "x.srt", srt).content)
        assertEquals(5000L, cues.first { it.text == "Top sign" }.endMs)
        assertEquals(3000L, cues.first { it.text == "Dialogue" }.endMs)
    }
}
