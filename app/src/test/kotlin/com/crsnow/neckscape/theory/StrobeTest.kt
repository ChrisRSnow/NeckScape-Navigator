package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class StrobeTest {
    private val rate = 44100
    private val e2 = 82.40689

    /** Partials as (Hz, amplitude), fading by e every [decay] seconds (0: steady), over white noise at [noiseDbfs]. */
    private fun sound(seconds: Double, partials: List<Pair<Double, Double>>, decay: Double = 0.0, noiseDbfs: Double? = null): FloatArray {
        val random = Random(7)
        val noise = noiseDbfs?.let { 10.0.pow(it / 20) } ?: 0.0
        return FloatArray((seconds * rate).toInt()) { i ->
            val t = i.toDouble() / rate
            val env = if (decay > 0) exp(-t / decay) else 1.0
            var s = 0.0
            for ((hz, a) in partials) s += a * sin(2 * PI * hz * t)
            (s * env + noise * (random.nextDouble() * 2 - 1) * sqrt(3.0)).toFloat()
        }
    }

    /** A stiff string: partials h·f0·√(1 + B·h²), the first at [first] Hz, amplitude 1/h (none for those in [missing]). */
    private fun string(first: Double, b: Double, count: Int, level: Double = 0.3, missing: Set<Int> = emptySet()): List<Pair<Double, Double>> {
        val f0 = first / sqrt(1 + b)
        return (1..count).filter { it !in missing }.map { h -> h * f0 * sqrt(1 + b * h * h) to level / h }
    }

    private class Trace(val t: DoubleArray, val note: DoubleArray, val bands: List<DoubleArray>, val clarity: DoubleArray)

    /** Feeds [x] a block at a time to a strobe (and a tracker for its floor and stiffness, if [withTracker]). */
    private fun run(x: FloatArray, target: Double, withTracker: Boolean, configure: (Strobe) -> Unit = {}): Trace {
        val strobe = Strobe(rate).apply { targetHz = target }
        configure(strobe)
        val tracker = if (withTracker) PitchTracker(rate, e2 / 2) else null
        if (tracker != null) strobe.noise = tracker::noiseDb
        val t = ArrayList<Double>()
        val note = ArrayList<Double>()
        val bands = List(strobe.bandPartials.size) { ArrayList<Double>() }
        val clarity = ArrayList<Double>()
        var i = 0
        while (i + 1024 <= x.size) {
            val block = x.copyOfRange(i, i + 1024)
            tracker?.feed(block)
            if (tracker != null) strobe.stiffness = tracker.stiffnessAt(target)
            strobe.feed(block)
            i += 1024
            val v = strobe.view!!
            t += i.toDouble() / rate
            note += v.note.phase
            v.bands.forEachIndexed { j, band -> bands[j] += band.phase }
            clarity += v.note.clarity
        }
        return Trace(t.toDoubleArray(), note.toDoubleArray(), bands.map { it.toDoubleArray() }, clarity.toDoubleArray())
    }

    /** The phase's slope over [from]..[to] seconds, Hz: least squares. */
    private fun slope(t: DoubleArray, phase: DoubleArray, from: Double, to: Double): Double {
        val idx = t.indices.filter { t[it] in from..to }
        val mt = idx.sumOf { t[it] } / idx.size
        val mp = idx.sumOf { phase[it] } / idx.size
        return idx.sumOf { (t[it] - mt) * (phase[it] - mp) } / idx.sumOf { (t[it] - mt) * (t[it] - mt) }
    }

    private fun centsOff(target: Double, beat: Double) = 1200 * ln((target + beat) / target) / ln(2.0)

    @Test
    fun `a pure tone's beat is its distance from the target`() {
        for (c in listOf(-3.0, -0.5, 0.0, 0.3, 2.0)) {
            val hz = 440 * 2.0.pow(c / 1200)
            val trace = run(sound(3.0, listOf(hz to 0.3)), 440.0, withTracker = false)
            assertEquals("note band at $c cents", c, centsOff(440.0, slope(trace.t, trace.note, 1.0, 3.0)), 0.01)
            assertEquals("1st partial's band at $c cents", c, centsOff(440.0, slope(trace.t, trace.bands[0], 1.0, 3.0)), 0.01)
        }
    }

    @Test
    fun `sharp turns it forward, flat back`() {
        val sharp = run(sound(2.0, listOf(441.0 to 0.3)), 440.0, withTracker = false)
        val flat = run(sound(2.0, listOf(439.0 to 0.3)), 440.0, withTracker = false)
        assertEquals(1.0, slope(sharp.t, sharp.note, 0.8, 2.0), 0.001)
        assertEquals(-1.0, slope(flat.t, flat.note, 0.8, 2.0), 0.001)
    }

    @Test
    fun `a stiff low string reads its first partial, even with no fundamental`() {
        val b = 4e-4
        for (c in listOf(0.0, 1.5, -0.7)) {
            val first = e2 * 2.0.pow(c / 1200)
            for (missing in listOf(emptySet(), setOf(1), setOf(1, 2))) {
                val trace = run(sound(4.0, string(first, b, 24, missing = missing), noiseDbfs = -70.0), e2, withTracker = true)
                assertEquals("$c cents, without partials $missing", c, centsOff(e2, slope(trace.t, trace.note, 1.5, 4.0)), 0.05)
            }
            // The 4th partial's band turns at that partial's own beat: a stiff string's run sharp.
            val trace = run(sound(4.0, string(first, b, 24), noiseDbfs = -70.0), e2, withTracker = true)
            val fourth = 4 * first / sqrt(1 + b) * sqrt(1 + 16 * b)
            assertEquals(fourth - 4 * e2, slope(trace.t, trace.bands[2], 1.5, 4.0), 0.002)
        }
    }

    @Test
    fun `the fit finds the first partial when the stiffness isn't known`() {
        val b = 4e-4
        val first = e2 * 2.0.pow(0.8 / 1200)
        val x = sound(4.0, string(first, b, 12, missing = setOf(1)), noiseDbfs = -70.0)
        // A free fit (the app trusts the tracker's stiffness a little, which isn't measured here).
        val fitted = run(x, e2, withTracker = false) { it.stiffnessTrust = 0.0 }
        assertEquals(0.8, centsOff(e2, slope(fitted.t, fitted.note, 1.5, 4.0)), 0.3)
        // Without the fit, the upper partials' stiffness would pull it far sharp.
        val unfitted = run(x, e2, withTracker = false) { it.fitStiffness = false }
        assertTrue(centsOff(e2, slope(unfitted.t, unfitted.note, 1.5, 4.0)) > 3)
    }

    @Test
    fun `a clear first partial carries the note by itself`() {
        // A G3 whose upper partials a body pulls 1.5 cents sharp of the stiff-string series: the note band
        // follows the clearly heard first partial, not a fit that the upper partials would pull sharp.
        val first = 196.0 * 2.0.pow(-0.6 / 1200)
        val partials = string(first, 0.0, 8).mapIndexed { i, (hz, a) -> (if (i == 0) hz else hz * 2.0.pow(1.5 / 1200)) to a }
        val x = sound(3.0, partials, noiseDbfs = -90.0)
        val alone = run(x, 196.0, withTracker = false)
        assertEquals(-0.6, centsOff(196.0, slope(alone.t, alone.note, 1.0, 3.0)), 0.05)
        val fitOnly = run(x, 196.0, withTracker = false) { it.firstAloneDb = Double.POSITIVE_INFINITY }
        assertTrue(centsOff(196.0, slope(fitOnly.t, fitOnly.note, 1.0, 3.0)) > 0.3)
    }

    @Test
    fun `a fading note holds its reading`() {
        val first = 196.0 * 2.0.pow(-1.2 / 1200)  // G3, 1.2 cents flat
        val trace = run(sound(3.0, string(first, 1.5e-4, 16), decay = 1.0, noiseDbfs = -80.0), 196.0, withTracker = true)
        assertEquals(-1.2, centsOff(196.0, slope(trace.t, trace.note, 0.6, 2.6)), 0.05)
        assertTrue(trace.clarity.last() > 0.5)
    }

    @Test
    fun `the room's noise in a band is measured right, for either frame length`() {
        val sigma = 0.01
        // White noise's power in the strobe's band, as a sine's amplitude² reads: 4σ² × bandwidth / rate.
        val band = 10 * log10(4 * sigma * sigma * Strobe.NOISE_BANDWIDTH_HZ / rate)
        for (lowest in listOf(e2, e2 / 2)) {
            val tracker = PitchTracker(rate, lowest)
            val random = Random(3)
            val seen = HashMap<Int, ArrayList<Double>>()
            for (b in 0 until rate * 6 / 1024) {
                tracker.feed(FloatArray(1024) { ((random.nextDouble() * 2 - 1) * sigma * sqrt(3.0)).toFloat() })
                if (b < 40) continue
                for (hz in listOf(100, 300, 1000, 3000)) tracker.noiseDb(hz.toDouble(), Strobe.NOISE_BANDWIDTH_HZ)?.let {
                    seen.getOrPut(hz) { ArrayList() } += 10.0.pow(it / 10)
                }
            }
            for ((hz, v) in seen) assertEquals("$hz Hz, lowest $lowest Hz", band, 10 * log10(v.average()), 0.75)
        }
    }

    @Test
    fun `noise alone isn't drawn, and no target shows nothing`() {
        val trace = run(sound(2.0, emptyList(), noiseDbfs = -60.0), 220.0, withTracker = true)
        assertTrue("clarity ${trace.clarity.last()}", trace.clarity.last() < 0.2)
        val strobe = Strobe(rate).apply { targetHz = 0.0 }
        strobe.feed(FloatArray(1024))
        assertNull(strobe.view)
    }
}
