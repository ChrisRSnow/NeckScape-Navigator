package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.pow

class PitchMatchTest {
    /** The pitch of MIDI note [midi] with A4 at [a4]. */
    private fun note(midi: Int, a4: Double) = a4 * 2.0.pow((midi - 69) / 12.0)

    @Test fun `any note gives the concert pitch it was tuned to`() {
        for ((midi, a4) in listOf(69 to 438.6, 64 to 442.3, 40 to 431.0, 88 to 445.5)) {
            val match = PitchMatch(440.0)
            val hz = note(midi, a4)
            repeat(PitchMatch.READINGS - 1) { assertNull(match.add(hz, true)) }
            val m = match.add(hz, true)!!
            assertEquals(midi, m.midi)
            assertEquals(a4, m.a4, 1e-6)
        }
        // Read an octave out, it's still the same concert pitch.
        val match = PitchMatch(440.0)
        val m = (1..PitchMatch.READINGS).firstNotNullOf { match.add(note(69, 438.6) / 2, true) }
        assertEquals(438.6, m.a4, 1e-6)
        assertEquals("A3", m.note)
    }

    @Test fun `only settled readings of one note count`() {
        val match = PitchMatch(440.0)
        repeat(100) { assertNull(match.add(438.0, false)) }
        repeat(PitchMatch.READINGS - 1) { assertNull(match.add(438.0, true)) }
        // The note dies away, or another is played: it starts again.
        assertNull(match.add(null, false))
        repeat(PitchMatch.READINGS - 1) { assertNull(match.add(438.0, true)) }
        assertNull(match.add(note(71, 438.0), true))
        repeat(PitchMatch.READINGS - 2) { assertNull(match.add(note(71, 438.0), true)) }
        assertNotNull(match.add(note(71, 438.0), true))
    }

    @Test fun `the note is named by the concert pitch it's compared with`() {
        // A baroque A, 415 Hz: a G sharp at 440, the A itself once the tuner is set near it.
        val at440 = PitchMatch(440.0)
        assertEquals(68, (1..PitchMatch.READINGS).firstNotNullOf { at440.add(415.3, true) }.midi)
        val at415 = PitchMatch(415.0)
        val m = (1..PitchMatch.READINGS).firstNotNullOf { at415.add(416.2, true) }
        assertEquals(69, m.midi)
        assertEquals(416.2, m.a4, 1e-9)
    }
}
