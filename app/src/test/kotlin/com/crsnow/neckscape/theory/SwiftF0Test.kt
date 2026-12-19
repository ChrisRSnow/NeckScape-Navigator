package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.sin

class SwiftF0Test {
    private val model = SwiftF0Model.bundled

    @Test fun `the bundled model loads`() {
        assertNotNull(model)
    }

    @Test fun `a plucked-string tone is named, and silence isn't`() {
        val rate = 44100
        for (f in listOf(82.41, 110.0, 196.0, 329.63, 659.26)) {
            val stream = SwiftF0Stream(model!!, rate)
            val x = FloatArray(rate) { i ->
                val t = i.toDouble() / rate
                (0.3 * (0.5 * sin(2 * PI * f * t) + 0.4 * sin(4 * PI * f * t) + 0.2 * sin(6 * PI * f * t) + 0.1 * sin(8 * PI * f * t))).toFloat()
            }
            stream.feed(x)
            val last = stream.latest!!
            assertTrue("$f: ${last.hz} conf ${last.confidence}", last.voiced && abs(1200 * log2(last.hz / f)) < 35)
        }
        val quiet = SwiftF0Stream(model!!, rate)
        quiet.feed(FloatArray(rate))
        assertTrue("silence: ${quiet.latest?.confidence}", quiet.latest!!.confidence < 0.5)
    }

    @Test fun `the 16 kHz resampler passes a tone and keeps its level`() {
        val r = Resampler(44100, 16000)
        val out = ArrayList<Float>()
        r.feed(FloatArray(44100) { sin(2 * PI * 1000.0 * it / 44100).toFloat() }) { out += it }
        val tail = out.drop(2000)
        val peak = tail.maxOf { abs(it) }
        assertEquals(1.0, peak.toDouble(), 0.02)
        // About a second of output for a second of input, less the filter's reach.
        assertTrue("${out.size}", out.size in 15900..16000)
    }

    @Test fun `speed`() {
        assumeTrue(System.getProperty("neckscape.swiftf0.bench") != null)
        val rate = 44100
        val x = FloatArray(rate * 20) { (0.2 * sin(2 * PI * 110.0 * it / rate)).toFloat() }
        repeat(2) {
            val s = SwiftF0Stream(model!!, rate)
            val t0 = System.nanoTime()
            for (i in x.indices step 2048) s.feed(x.copyOfRange(i, minOf(x.size, i + 2048)))
            println("20 s of audio in ${(System.nanoTime() - t0) / 1e6} ms")
        }
    }

    /** Against the published ONNX model's answers, from a fixture tools/swiftf0_export.py writes (opt-in). */
    @Test fun `the port matches the published model`() {
        val dir = System.getProperty("neckscape.swiftf0.fixture")?.let(::File)
        assumeTrue("no fixture (-Pneckscape.swiftf0.fixture=<dir>)", dir != null && File(dir, "fixture-audio.f32").exists())
        val a = ByteBuffer.wrap(File(dir, "fixture-audio.f32").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val audio = FloatArray(a.remaining()).also { a.get(it) }
        val e = ByteBuffer.wrap(File(dir, "fixture-expected.f64").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer()
        val expected = DoubleArray(e.remaining()).also { e.get(it) }
        val stream = SwiftF0Stream(model!!, 16000)
        val got = HashMap<Long, SwiftF0Frame>()
        for (i in audio.indices step 256) {
            stream.feed(audio.copyOfRange(i, minOf(audio.size, i + 256)))
            stream.latest?.let { got[it.frame] = it }
        }
        var worstCents = 0.0
        var worstConf = 0.0
        var n = 0
        for ((t, f) in got) {
            val hz = expected[(2 * t).toInt()]
            val conf = expected[(2 * t + 1).toInt()]
            worstConf = maxOf(worstConf, abs(f.confidence - conf))
            if (conf >= 0.5) worstCents = maxOf(worstCents, abs(1200 * log2(f.hz / hz)))
            n++
        }
        println("frames compared $n, worst cents $worstCents, worst confidence $worstConf")
        assertTrue("$n frames", n > 100)
        assertTrue("cents $worstCents", worstCents < 0.5)
        assertTrue("confidence $worstConf", worstConf < 0.002)
    }
}
