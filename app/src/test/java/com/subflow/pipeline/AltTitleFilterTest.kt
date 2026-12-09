package com.subflow.pipeline

import com.subflow.models.ContentType
import com.subflow.models.Release
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AltTitleFilterTest {

    @Test
    fun `an alternate title that is only part of the real title is dropped`() {
        val release = Release(title = "Alert: Missing Persons Unit", type = ContentType.SERIES)
        val titles = runBlocking {
            AltTitles.resolveWith(release) { listOf("Alert", "Alert: Unidade de Pessoas Desaparecidas") }
        }
        assertEquals(listOf("Alert: Unidade de Pessoas Desaparecidas"), titles)
    }

    @Test
    fun `without the fragment the gate no longer accepts unrelated releases`() {
        val release = Release(
            title = "Alert: Missing Persons Unit", season = 2, episode = 5, type = ContentType.SERIES,
            altTitles = listOf("Alert: Unidade de Pessoas Desaparecidas")
        )
        assertFalse(ContentIdentity.titleResembles("[shincaps] Suzumiya Haruhi no Yuuutsu - 05 (w/ tsunami alert)", release))
    }

    @Test
    fun `a failed lookup is not cached as an empty answer`() {
        val release = Release(title = "Some Unique Show Name", type = ContentType.SERIES)
        runBlocking { AltTitles.resolveWith(release) { throw java.io.IOException("HTTP 429") } }
        val second = runBlocking { AltTitles.resolveWith(release) { listOf("Another Name") } }
        assertEquals(listOf("Another Name"), second)
    }
}
