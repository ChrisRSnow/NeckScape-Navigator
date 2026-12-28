package com.crsnow.neckscape.theory

import com.crsnow.neckscape.theory.PitchDetector.Peak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

class HeldNoteTest {
    private val rate = 44_100
    private val a2 = 110.0

    /** A string at [f] from [from] s to [until], loudest at [level]: its [partials], the odd ones falling [odd] dB a second and the even ones [even]. */
    private class Plucked(
        val f: Double, val from: Double, val until: Double = 1e9, val level: Double = 0.03,
        val odd: Double = 12.0, val even: Double = 12.0, val attack: Double = 0.002, val partials: Int = 10,
    )

    /** [seconds] of the [strings] in a quiet room. */
    private fun play(seconds: Double, vararg strings: Plucked): FloatArray {
        val random = Random(5)
        val x = FloatArray((seconds * rate).toInt()) { (5e-5 * (random.nextDouble() - 0.5) * sqrt(12.0)).toFloat() }
        for (s in strings) for (h in 1..s.partials) {
            val phase = random.nextDouble() * 2 * PI
            val fall = (if (h % 2 == 1) s.odd else s.even) / 20 * ln(10.0)
            for (i in (s.from * rate).toInt() until x.size) {
                val t = i.toDouble() / rate - s.from
                val on = (t / s.attack).coerceAtMost(1.0) * ((s.until - s.from - t) / 0.02).coerceIn(0.0, 1.0)
                if (on > 0) x[i] += (s.level / sqrt(h.toDouble()) * on * exp(-fall * t) * sin(2 * PI * h * s.f * t + phase)).toFloat()
            }
        }
        return x
    }

    /** What the tuner shows over [x], with whether it noticed a pluck: time in s, Hz (null for none), pluck. */
    private fun readings(x: FloatArray): List<Triple<Double, Double?, Boolean>> {
        val tracker = PitchTracker(rate)
        var onset = false
        tracker.onFrame = { onset = it.onset }
        return (PitchTracker.HOP..x.size step PitchTracker.HOP).map { end ->
            tracker.feed(x.copyOfRange(end - PitchTracker.HOP, end))
            Triple(end.toDouble() / rate, tracker.hz, onset)
        }
    }

    private fun near(hz: Double, note: Double) = abs(cents(hz, note)) < 5

    @Test fun `a note dying away isn't read an octave up once its odd harmonics have gone`() {
        val shown = readings(play(3.5, Plucked(a2, 0.5, odd = 45.0, even = 10.0))).filter { it.first > 0.9 }
        for ((t, hz) in shown) assertTrue("$hz Hz at $t s", hz != null && near(hz, a2))
    }

    @Test fun `an octave up on the same string is read, its pluck not noticed`() {
        val x = play(2.5, Plucked(a2, 0.5, until = 1.32), Plucked(2 * a2, 1.3, level = 0.02, attack = 0.03, partials = 5))
        val after = readings(x).filter { it.first > 1.3 }
        assertFalse("a pluck was noticed", after.any { it.third })
        for ((t, hz) in after) if (t > 1.9) assertTrue("$hz Hz at $t s", hz != null && near(hz, 2 * a2))
    }

    /** [HeldNote] with frames made up by hand: the note [a2]'s own harmonics [level] dB over the noise, and [db] the loudest peak's level. */
    private class Frames(val held: HeldNote) {
        var now = 0L
        fun read(hz: Double, shown: Double?, level: Double = 0.0, db: Double = -40.0): Double? {
            now += PitchTracker.HOP
            return held.read(Pitch(hz), shown, listOf(Peak(220.0, db), Peak(440.0, db - 6)), now) { f -> if (f / 110.0 % 2 == 1.0) level else 30.0 }?.hz
        }
    }

    @Test fun `only a note read steadily is kept, and not past a pluck`() {
        val frames = Frames(HeldNote(8192, rate))
        repeat(2) { frames.read(a2, a2) }
        assertEquals(2 * a2, frames.read(2 * a2, a2)!!, 1e-9)
        frames.read(a2, a2)
        assertEquals(a2, frames.read(2 * a2, a2)!!, 1e-9)
        assertEquals(a2, frames.read(3 * a2, a2)!!, 1e-9)
        // Another interval isn't one of its own harmonics.
        assertEquals(1.5 * a2, frames.read(1.5 * a2, a2)!!, 1e-9)
        // It may ring on after the display has cleared.
        assertEquals(a2, frames.read(2 * a2, null)!!, 1e-9)
        frames.held.plucked()
        assertEquals(2 * a2, frames.read(2 * a2, a2)!!, 1e-9)
    }

    @Test fun `a louder octave, or one the note's other harmonics stop for, is another note`() {
        val louder = Frames(HeldNote(8192, rate))
        repeat(5) { louder.read(a2, a2) }
        assertEquals(2 * a2, louder.read(2 * a2, a2, db = -35.0)!!, 1e-9)
        // And stays one while the display takes a few readings to say so.
        repeat(5) { assertEquals(2 * a2, louder.read(2 * a2, a2, db = -50.0)!!, 1e-9) }

        val stopped = Frames(HeldNote(8192, rate))
        repeat(5) { stopped.read(a2, a2, level = 40.0) }
        assertEquals(2 * a2, stopped.read(2 * a2, a2, level = 5.0)!!, 1e-9)
        repeat(9) { assertEquals(2 * a2, stopped.read(2 * a2, a2, level = 5.0)!!, 1e-9) }

        val fading = Frames(HeldNote(8192, rate))
        repeat(5) { fading.read(a2, a2, level = 20.0 - 2 * it) }
        assertEquals(a2, fading.read(2 * a2, a2, level = 9.0)!!, 1e-9)
    }

    @Test fun `the pitch and stiffness kept are the string's own`() {
        // The note an octave up on a string of stiffness B is its even partials: twice the pitch, four times the B.
        val held = HeldNote(8192, rate)
        val peaks = listOf(Peak(220.0, -40.0))
        for (i in 1L..3) held.read(Pitch(a2, 1e-4, 20), a2, peaks, i * PitchTracker.HOP) { 30.0 }
        val pitch = held.read(Pitch(2 * a2, 4e-4, 10), a2, peaks, 4L * PitchTracker.HOP) { 30.0 }!!
        assertEquals(a2, pitch.hz, 1e-9)
        assertEquals(1e-4, pitch.inharmonicity, 1e-12)
        assertEquals(10, pitch.partials)
    }
}
