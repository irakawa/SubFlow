package com.subflow.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class VadAlignTest {

    private val frames = 24 * 60 * 100

    private fun cuesFrom(bits: BooleanArray, shiftMs: Long = 0): List<SyncEngine.SrtCue> {
        val cues = mutableListOf<SyncEngine.SrtCue>()
        var i = 0
        while (i < bits.size) {
            if (!bits[i]) { i++; continue }
            val start = i
            while (i < bits.size && bits[i]) i++
            cues += SyncEngine.SrtCue(cues.size + 1, start * 10L + shiftMs, i * 10L + shiftMs, "x")
        }
        return cues
    }

    private fun speech(seed: Int, density: Double): BooleanArray {
        val r = Random(seed)
        val out = BooleanArray(frames)
        var i = 0
        while (i < frames) {
            val talk = r.nextDouble() < density
            val len = 150 + r.nextInt(250)
            for (k in i until minOf(frames, i + len)) out[k] = talk
            i += len
        }
        return out
    }

    @Test
    fun `an unrelated subtitle on dense speech does not clear the gate`() {
        val audio = speech(1, 0.88)
        assertNull(VadSync.align(audio, cuesFrom(speech(2, 0.5))))
    }

    @Test
    fun `a matching subtitle is found with its offset`() {
        val audio = speech(3, 0.6)
        val aligned = VadSync.align(audio, cuesFrom(audio, shiftMs = -2000))
        assertNotNull(aligned)
        assertEquals(1.0, aligned!!.scaleFactor, 0.0)
        assertEquals(2000L, aligned.offsetMs)
    }
}
