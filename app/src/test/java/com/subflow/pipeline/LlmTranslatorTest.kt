package com.subflow.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmTranslatorTest {

    @Test
    fun `numbered reply is read back in order`() {
        val reply = "Here you go:\n1. Bu ne lan?\n2) Siktir git, Bogdan.\n3. Tamam."
        assertEquals(listOf("Bu ne lan?", "Siktir git, Bogdan.", "Tamam."), LlmTranslator.parse(reply, 3))
    }

    @Test
    fun `a reply missing a line is rejected`() {
        assertNull(LlmTranslator.parse("1. Bir\n3. Üç", 3))
    }

    @Test
    fun `quality check catches the failure kinds it is meant to`() {
        val src = listOf(
            "Fuck you, Bogdan.",
            "<i>Where are you going?</i>",
            "Thank you, Akaishi-san.",
            "I told you to stay here.",
            "What do you want from me?",
            "Okay."
        )
        val out = listOf(
            "Git buradan, Bogdan.",
            "Nereye gidiyorsun?",
            "Teşekkürler, Akaishi.",
            "",
            "What do you want from me?",
            "Tamam."
        )
        val issues = LlmTranslator.problems(src, out, "en", "tr")
        assertEquals(setOf(0, 1, 2, 3, 4), issues.keys)
    }

    @Test
    fun `a clean line is not flagged`() {
        val issues = LlmTranslator.problems(
            listOf("Shit, turn on channel three.", "Thank you, Akaishi-san."),
            listOf("Hay siktir, üçüncü kanalı aç.", "Teşekkürler, Akaishi-san."),
            "en", "tr"
        )
        assertTrue(issues.isEmpty())
    }

    @Test
    fun `inflected turkish profanity counts as harsh`() {
        val issues = LlmTranslator.problems(
            listOf("Watch this. Makes them shit.", "Fuck this."),
            listOf("Şuna bak. Altlarına sıçıyorlar.", "Sikeyim böyle işi."),
            "en", "tr"
        )
        assertTrue(issues.isEmpty())
    }

    @Test
    fun `a line that is the same in both languages is not untranslated`() {
        val src = listOf("Akaishi-san!", "Heisenberg!", "Mm-hmm. Mm-hmm.")
        assertTrue(LlmTranslator.problems(src, src, "en", "tr").isEmpty())
        assertTrue(src.none { LlmTranslator.looksUntranslated(it, it) })
    }

    @Test
    fun `a reply missing a few lines keeps the rest and leaves gaps to repair`() {
        val reply = (1..10).filter { it != 4 }.joinToString("\n") { "$it. satır $it" }
        val out = LlmTranslator.parse(reply, 10)
        assertEquals("", out!![3])
        assertEquals("satır 5", out[4])
    }
}
