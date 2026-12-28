package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** What the tuner reads of a note plucked while another string rings on: [RingingStrings], [PluckRise] and the wait for a second reading. */
class RingingStringsTest {
    private val rate = PluckSynth.SAMPLE_RATE
    private fun hz(midi: Int) = 440.0 * 2.0.pow((midi - 69) / 12.0)

    private val b3 = 59
    private val e4 = 64
    private val e3 = 52
    private val e2 = 40

    /** A string plucked at [from] s and stopped at [until], [db] dBFS at its loudest and dying away by [fall] dB a second. */
    private class Plucked(val midi: Int, val from: Double, val until: Double = 1e9, val db: Double = -30.0, val fall: Double = 8.0)

    /** [seconds] of the [strings] in a quiet room: ten partials each, the high ones shorter, and the pick's click. */
    private fun play(seconds: Double, vararg strings: Plucked): FloatArray {
        val random = Random(3)
        val x = DoubleArray((seconds * rate).toInt()) { 5e-5 * (random.nextDouble() - 0.5) * sqrt(12.0) }
        for (s in strings) {
            val start = (s.from * rate).toInt()
            val end = minOf(x.size, (s.until * rate).toInt())
            val level = 10.0.pow(s.db / 20) / 2
            for (h in 1..10) {
                val phase = random.nextDouble() * 2 * PI
                val decay = s.fall / 20 * ln(10.0) * (1 + 0.1 * h) / rate
                for (i in start until end) {
                    val fade = minOf(1.0, (end - i) / 200.0)
                    x[i] += level / h * exp(-decay * (i - start)) * sin(2 * PI * h * hz(s.midi) * i / rate + phase) * fade
                }
            }
            for (i in start until minOf(x.size, start + rate / 100)) x[i] += level * (random.nextDouble() - 0.5) * exp(-(i - start) / (0.002 * rate))
        }
        return FloatArray(x.size) { x[it].toFloat() }
    }

    /** Each reading of [x], and when: null for a blank. */
    private fun readings(x: FloatArray): List<Pair<Double, Double?>> {
        val tracker = PitchTracker(rate)
        return (PitchTracker.HOP..x.size step PitchTracker.HOP).map { end ->
            tracker.feed(x.copyOfRange(end - PitchTracker.HOP, end))
            end.toDouble() / rate to tracker.hz
        }
    }

    private fun isNote(hz: Double?, midi: Int, within: Double = 50.0) = hz != null && abs(cents(hz, hz(midi))) < within

    /** That every reading of [x] from [from] s is one of the [notes] or blank, and every one from [from] + 0.35 s to [to] the first of them. */
    private fun assertReads(x: FloatArray, from: Double, to: Double, vararg notes: Int) {
        for ((t, heard) in readings(x)) {
            if (t < from) continue
            assertTrue("$heard Hz at $t s", heard == null || notes.any { isNote(heard, it) })
            if (t in from + 0.35..to) assertTrue("$heard Hz at $t s", isNote(heard, notes[0], 3.0))
        }
    }

    @Test fun `the next string is read over the last one ringing, not the pitch they share`() {
        // Together a guitar's open B and E are the 3rd and 4th harmonics of its low E.
        assertReads(play(2.5, Plucked(b3, 0.5), Plucked(e4, 1.3)), 1.3, 2.5, e4, b3)
    }

    @Test fun `a string plucked again over the next one is read again`() {
        assertReads(play(3.3, Plucked(b3, 0.5), Plucked(e4, 1.3), Plucked(b3, 2.1)), 2.1, 3.3, b3, e4)
    }

    @Test fun `a low note plucked after its octave is a note of its own`() {
        // As a string is after its 12th-fret harmonic, or a fretted 12th: checking a guitar's intonation.
        assertReads(play(2.5, Plucked(e3, 0.5, until = 1.3), Plucked(e2, 1.3)), 1.3, 2.5, e2, e3)
    }

    @Test fun `an octave plucked after its low note is read as itself`() {
        assertReads(play(2.5, Plucked(e2, 0.5, until = 1.3), Plucked(e3, 1.3)), 1.3, 2.5, e3, e2)
    }

    @Test fun `an octave plucked over its low note still ringing is read as itself`() {
        // Every harmonic of the octave is the low note's too, so the two together read as the low one.
        assertReads(play(2.5, Plucked(e2, 0.5), Plucked(e3, 1.3)), 1.3, 2.5, e3, e2)
    }

    @Test fun `so is a twelfth`() {
        assertReads(play(2.5, Plucked(e2, 0.5), Plucked(b3, 1.3)), 1.3, 2.5, b3, e2)
    }

    @Test fun `a string plucked again isn't its octave, louder or quieter`() {
        for (db in listOf(-24.0, -30.0, -36.0)) assertReads(play(2.5, Plucked(e2, 0.5), Plucked(e2, 1.3, db = db)), 1.3, 2.5, e2)
    }

    @Test fun `a pluck after a frame with no peaks is read as it is`() {
        val ringing = RingingStrings(8192, rate)
        val peaks = (1..6).map { PitchDetector.Peak(it * 110.0, -40.0 - it) }
        repeat(6) { ringing.choose(null, 110.0, emptyList(), it * 2048L) { null } }
        ringing.plucked(110.0, 6 * 2048L)
        assertEquals(110.0, ringing.choose(Pitch(110.0, partials = 6), 110.0, peaks, 7 * 2048L) { null }!!.hz, 1e-9)
        assertEquals(110.0, ringing.choose(Pitch(110.0, partials = 6), 110.0, emptyList(), 8 * 2048L) { null }!!.hz, 1e-9)
    }

    @Test fun `once an octave over it is stopped, the low note is shown again`() {
        val heard = readings(play(4.5, Plucked(e2, 0.5, fall = 3.0), Plucked(e3, 1.3, until = 2.3)))
        assertTrue("the octave is read", heard.filter { it.first in 1.7..2.3 }.all { isNote(it.second, e3, 5.0) })
        assertTrue("what's left is read", heard.filter { it.first > 3.3 }.all { isNote(it.second, e2, 3.0) })
    }

    @Test fun `once a short note is gone, the string left ringing is shown again`() {
        val heard = readings(play(4.5, Plucked(b3, 0.5, fall = 3.0), Plucked(e4, 1.3, fall = 70.0)))
        assertTrue("the short note is read", heard.any { (t, hz) -> t in 1.3..2.2 && isNote(hz, e4, 5.0) })
        assertTrue("what's left is read", heard.filter { it.first > 3.5 }.all { isNote(it.second, b3, 3.0) })
        assertTrue("nothing else is", heard.all { (_, hz) -> hz == null || isNote(hz, b3) || isNote(hz, e4) })
    }

    @Test fun `a low note misread an octave up is put right as soon as it reads right`() {
        // With no pluck between, one note known: the low one isn't a pitch two strings share.
        val frame = 16384
        val ringing = RingingStrings(frame, rate)
        val low = 41.2
        // As a phone hears a double bass's low E: the second harmonic the loudest, the first and the odd ones weak.
        val peaks = listOf(2 to -40, 4 to -46, 6 to -52, 3 to -58, 5 to -64, 1 to -66).map { (h, db) -> PitchDetector.Peak(h * low, db.toDouble()) }
        var now = 0L
        fun read(hz: Double, shown: Double?): Double? {
            now += PitchTracker.HOP
            return ringing.choose(Pitch(hz, partials = 4), shown, peaks, now) { null }?.hz
        }
        repeat(20) { read(2 * low, shown = 2 * low) }
        assertEquals(low, read(low, shown = 2 * low)!!, 1e-9)
        // And after having been right first: the slip isn't another string's note.
        repeat(20) { read(low, shown = low) }
        repeat(5) { assertEquals(2 * low, read(2 * low, shown = low)!!, 1e-9) }
        repeat(3) { read(2 * low, shown = 2 * low) }
        assertEquals(low, read(low, shown = 2 * low)!!, 1e-9)
    }

    @Test fun `a low pitch that one more string would make isn't taken for the note shown misread`() {
        // A bass's G still shown, its C plucked and not noticed: the 3rd and 4th harmonics of a C two octaves down.
        val ringing = RingingStrings(16384, rate)
        val shared = 32.7
        val peaks = listOf(4, 3, 8, 6, 9, 12).mapIndexed { i, h -> PitchDetector.Peak(h * shared, -40.0 - 4 * i) }
        var now = 0L
        fun read(hz: Double, shown: Double?): Double? {
            now += PitchTracker.HOP
            return ringing.choose(Pitch(hz, partials = 12), shown, peaks, now) { null }?.hz
        }
        repeat(2) { read(3 * shared, shown = 3 * shared) }
        assertEquals(null, read(shared, shown = 3 * shared))
    }

    @Test fun `a new note is shown only once two readings agree`() {
        val x = play(2.5, Plucked(b3, 0.5), Plucked(e4, 1.3))
        val tracker = PitchTracker(rate)
        var shown: Double? = null
        var lastHeard: Double? = null
        var changes = 0
        tracker.onFrame = { f ->
            val now = f.hz
            if (now != null && (shown == null || abs(cents(now, shown!!)) > 50)) {
                changes++
                assertTrue("shown $now on one reading, after $lastHeard", lastHeard != null && abs(cents(lastHeard!!, now)) < 50)
            }
            shown = now
            lastHeard = f.heard?.hz
        }
        tracker.feed(x)
        assertEquals(2, changes)
    }

    @Test fun `a pluck is noticed over a string still ringing, but not a string dying away, a peg turned, or rumble`() {
        fun rises(x: FloatArray): List<Double> {
            val rise = PluckRise(rate)
            return (0..x.size - PitchTracker.HOP step PitchTracker.HOP).filter { rise.hop(x, it) }.map { it.toDouble() / rate }
        }
        val plucks = rises(play(2.5, Plucked(b3, 0.5), Plucked(e4, 1.3, db = -36.0)))
        for (at in listOf(0.5, 1.3)) assertTrue("$plucks", plucks.any { it in at - 0.05..at + 0.1 })
        assertTrue("$plucks", plucks.all { t -> listOf(0.5, 1.3).any { t in it - 0.05..it + 0.1 } })

        var phase = 0.0
        val random = Random(5)
        val turned = FloatArray(2 * rate) { i ->
            phase += 2 * PI * hz(e3) * 2.0.pow(0.25 * i / rate) / rate
            (0.02 * (sin(phase) + 0.6 * sin(2 * phase) + 0.4 * sin(3 * phase)) + 1e-4 * (random.nextDouble() - 0.5)).toFloat()
        }
        assertEquals(emptyList<Double>(), rises(turned))

        // A bump: 40 Hz, louder than any of the plucks, coming on over a twentieth of a second and dying away.
        val bump = play(1.5).also { x ->
            for (i in rate until x.size) {
                val t = (i - rate).toDouble() / rate
                x[i] += (0.1 * (1 - cos(PI * minOf(1.0, t / 0.05))) / 2 * exp(-t / 0.1) * sin(2 * PI * 40 * t)).toFloat()
            }
        }
        assertEquals(emptyList<Double>(), rises(bump))
    }
}
