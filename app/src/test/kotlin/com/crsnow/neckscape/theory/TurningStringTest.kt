package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** A string being turned: how fast its pitch moves ([PitchSpeed]), and the tuner keeping up with it ([TurningString]). */
class TurningStringTest {
    private val rate = 44100
    private val e2 = 82.4069
    private val a2 = 110.0
    private val e1 = 41.2034

    /**
     * A string at [f0], stiff by [b], its pitch moved by [cents] and its level by [db] as it sounds, over white
     * noise at [noiseDbfs]. Its fundamental is weak under 120 Hz, as a phone hears it.
     */
    private fun string(
        f0: Double, seconds: Double, b: Double = 1e-4, partials: IntRange = 1..20, noiseDbfs: Double = -80.0, seed: Int = 1,
        db: (Double) -> Double = { 0.0 }, cents: (Double) -> Double,
    ): FloatArray {
        val n = (seconds * rate).toInt()
        // Cycles of a 1 Hz string so far, its pitch moved.
        val turns = DoubleArray(n)
        for (i in 1 until n) turns[i] = turns[i - 1] + 2.0.pow(cents((i - 0.5) / rate) / 1200) / rate
        val random = Random(seed)
        val out = DoubleArray(n)
        for (h in partials) {
            val f = h * f0 * sqrt(1 + b * h * h)
            if (f > 8000) break
            val r = (f / 120).pow(4)
            val level = abs(sin(PI * h * 0.13)) / h * r / sqrt(1 + r * r)
            val start = random.nextDouble() * 2 * PI
            for (i in out.indices) out[i] += level * exp(-i * (1 + 0.15 * h) / (4.0 * rate)) * sin(2 * PI * f * turns[i] + start)
        }
        val scale = 0.1 / out.maxOf { abs(it) }
        val noise = 10.0.pow(noiseDbfs / 20) * sqrt(12.0)
        return FloatArray(n) { (out[it] * scale * 10.0.pow(db(it.toDouble() / rate) / 20) + noise * (random.nextDouble() - 0.5)).toFloat() }
    }

    private fun quiet(seconds: Double = 0.5) = Random(4).let { r -> FloatArray((seconds * rate).toInt()) { ((r.nextDouble() - 0.5) * 2e-4).toFloat() } }

    @Test fun `a string's partials say how fast it's moving`() {
        for (f0 in listOf(e1, e2, a2, 196.0, 659.3)) for (speed in listOf(-120.0, -25.0, 0.0, 10.0, 60.0, 200.0)) {
            val x = string(f0, 0.3) { speed * it }
            val now = f0 * 2.0.pow(speed * (0.3 - PitchDetector.FRAME / 2.0 / rate) / 1200)
            val reader = PitchSpeed(rate)
            val heard = reader.read(x, Pitch(now * sqrt(1 + 1e-4), 1e-4, 12))
            assertNotNull("$f0 Hz at $speed cents a second", heard)
            assertEquals("$f0 Hz", speed, heard!!, 2.0 + 0.03 * abs(speed))
            assertTrue("$f0 Hz at $speed: sure to ${reader.error}", reader.error < 6)
        }
    }

    @Test fun `noise has no speed that counts`() {
        val random = Random(9)
        val x = FloatArray(PitchDetector.FRAME) { ((random.nextDouble() - 0.5) * 0.1).toFloat() }
        val reader = PitchSpeed(rate)
        val heard = reader.read(x, Pitch(a2, 0.0, 8))
        assertTrue("heard $heard, give or take ${reader.error}", heard == null || abs(heard) < 3 * reader.error)
    }

    /** What a tracker shows and the pitch at that moment, in cents from [f0], at each analysis: (seconds, shown, true, settled). */
    private class Shown(val at: Double, val shown: Double, val truth: Double, val sure: Boolean)

    private fun track(f0: Double, lowest: Double, x: FloatArray, cents: (Double) -> Double): List<Shown> {
        val tracker = PitchTracker(rate, lowest)
        val lead = quiet()
        tracker.feed(lead)
        val out = ArrayList<Shown>()
        tracker.onFrame = { f ->
            val t = (f.sample - lead.size).toDouble() / rate
            f.hz?.let { out += Shown(t, cents(it, f0), cents(t), f.sure) }
        }
        tracker.feed(x)
        return out
    }

    @Test fun `the needle keeps up with a peg being turned and stops with it`() {
        // Half a second's turn of 40 cents, begun a second after the pluck: the middle of the last five readings trailed it by 25.
        for ((f0, lowest) in listOf(a2 to e2, e2 to e2, e1 to e1)) for (way in listOf(1, -1)) {
            val turn = { t: Double -> way * 40 * ((t - 1) / 0.5).coerceIn(0.0, 1.0) }
            val shown = track(f0, lowest, string(f0, 2.2, cents = turn), turn)
            val stiff = 1200 * kotlin.math.log2(sqrt(1 + 1e-4))
            fun off(s: Shown) = way * (s.shown - stiff - s.truth)
            val turning = shown.filter { it.at in 1.25..1.5 }
            val stopped = shown.filter { it.at in 1.5..2.2 }
            val name = "%.0f Hz turned %s".format(f0, if (way > 0) "up" else "down")
            assertTrue("$name: ${turning.minOf(::off)} behind", turning.minOf(::off) > -6)
            assertTrue("$name: ${stopped.maxOf(::off)} past", stopped.maxOf(::off) < 6)
            assertTrue("$name: settled while turning", turning.count { it.sure } >= turning.size / 2)
            assertEquals("$name, stopped", 0.0, shown.last().let(::off), 0.7)
            assertTrue("$name: within 2 cents soon after", shown.filter { it.at > 1.7 }.all { abs(off(it)) < 2 })
        }
    }

    @Test fun `a string being damped doesn't throw the needle`() {
        // A finger laid on it a second and a half in: silent within a tenth of a second, its pitch bending as it goes.
        for ((f0, lowest) in listOf(73.03 to 30.87, a2 to e2, 138.7 to 30.87)) for (bend in listOf(90, -90)) {
            val damped = { t: Double -> ((t - 1.5) / 0.1).coerceIn(0.0, 1.0) }
            val x = string(f0, 2.2, db = { t -> damped(t).let { if (it < 1) -45 * it else -120.0 } }) { bend * damped(it).pow(2) }
            val shown = track(f0, lowest, x) { 0.0 }.filter { it.at > 0.6 }
            assertTrue("$f0 Hz was heard", shown.count { it.at < 1.5 } > 10)
            val worst = shown.maxOf { abs(it.shown) }
            assertTrue("$f0 Hz bending $bend cents as it's damped: shown $worst cents off", worst < 8)
        }
    }

    @Test fun `a string at rest is left to the middle of its last readings`() {
        val still = { _: Double -> 0.0 }
        val tracker = PitchTracker(rate, e2)
        tracker.feed(quiet())
        var moving = 0
        var frames = 0
        tracker.onFrame = { if (it.hz != null) { frames++; if (tracker.speed != 0.0) moving++ } }
        tracker.feed(string(a2, 3.0, cents = still))
        assertTrue("$frames readings", frames > 50)
        assertEquals("readings of a still string taken as moving", 0, moving)
    }

    /** Readings every [PitchTracker.HOP] of a pitch moving as [cents] says, each true a frame's middle ago, and what they come to. */
    private fun follow(count: Int, noise: Double = 0.0, cents: (Double) -> Double): List<Double> {
        val turning = TurningString(rate)
        val random = Random(2)
        val back = 4608
        val recent = ArrayDeque<Reading>()
        return List(count) { i ->
            val now = 20000L + i * PitchTracker.HOP
            val t = (now - back).toDouble() / rate
            val speed = (cents(t + 0.01) - cents(t - 0.01)) / 0.02
            recent.addLast(Reading(a2 * 2.0.pow((cents(t) + noise * (random.nextDouble() - 0.5)) / 1200), now - back, speed, 0.5))
            if (recent.size > PitchTracker.MEDIAN_OF) recent.removeFirst()
            cents(turning.pitch(recent, now), a2) - cents(now.toDouble() / rate)
        }
    }

    @Test fun `a steady turn is shown where it is, not where it was`() {
        val off = follow(20) { 60 * it }
        assertTrue("$off", off.drop(3).all { abs(it) < 1.5 })
    }

    @Test fun `vibrato isn't chased`() {
        // Carried on at the speed of the moment, a pitch swinging 15 cents five times a second would be shown swinging far wider.
        val swing = { t: Double -> 15 * sin(2 * PI * 5 * t) }
        val shown = follow(80, cents = swing).mapIndexed { i, off -> off + swing((20000.0 + i * PitchTracker.HOP) / rate) }
        assertTrue("shown swinging to ${shown.drop(8).maxOf { abs(it) }}", shown.drop(8).all { abs(it) <= 15.0 })
    }

    @Test fun `a new note forgets the last one's turning`() {
        val turning = TurningString(rate)
        val readings = List(4) { Reading(a2 * 2.0.pow(it * 5.0 / 1200), it * 2048L, 108.0, 0.5) }
        turning.pitch(readings, 4 * 2048L)
        assertTrue(turning.speed > 50)
        turning.reset()
        assertEquals(0.0, turning.speed, 0.0)
        val next = Reading(146.83, 20000L)
        assertEquals(146.83, turning.pitch(listOf(next), 24608L), 1e-9)
        assertEquals(0.0, turning.speed, 0.0)
        assertEquals(0.0, turning.spread, 0.0)
    }

    @Test fun `with nothing heard there is no speed`() {
        val tracker = PitchTracker(rate, e2)
        tracker.feed(quiet(1.0))
        assertNull(tracker.hz)
        assertEquals(0.0, tracker.speed, 0.0)
    }
}
