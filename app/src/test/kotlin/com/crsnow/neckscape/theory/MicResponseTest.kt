package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

class MicResponseTest {
    @Test fun `reads a measurement microphone's calibration file`() {
        val umik = """
            "Sens Factor =-1.378dB, SERNO: 7000000"
            * a comment
            Freq(Hz)  SPL(dB)  Phase(degrees)
            10.054	-7.4	12.1
            20.0	-3.0	3.0
            1000.0	0.0	0.0
            20000	-2.5	-4
        """.trimIndent()
        val r = MicResponse.parse(umik)
        assertNotNull(r)
        assertEquals(4, r!!.points)
        // The opposite of the deviation, from 1 kHz.
        assertEquals(3.0, r.correctionDb(20.0), 1e-9)
        assertEquals(0.0, r.correctionDb(1000.0), 1e-9)
        assertEquals(2.5, r.correctionDb(20_000.0), 1e-9)
        // Halfway between 20 Hz and 1 kHz on a log scale.
        assertEquals(1.5, r.correctionDb(20.0 * 50.0.pow(0.5)), 1e-9)
        // Past the ends, the end values.
        assertEquals(7.4, r.correctionDb(5.0), 1e-9)
        assertEquals(2.5, r.correctionDb(30_000.0), 1e-9)
    }

    @Test fun `commas, semicolons, unsorted points and repeats are read`() {
        val r = MicResponse.parse("1000,0\n100;-4\n100;-9\n50, -6, 10")!!
        assertEquals(3, r.points)
        assertEquals(4.0, r.correctionDb(100.0), 1e-9)
        assertEquals(6.0, r.correctionDb(50.0), 1e-9)
        assertEquals(r.toText(), MicResponse.parse(r.toText())!!.toText())
    }

    @Test fun `a comma is the decimal point where something else parts the numbers`() {
        for (text in listOf("Freq(Hz);SPL(dB)\n20,5;-3,2;0,1\n1000;0,0\n20000,0;-2,5", "20,5\t-3,2\n1000,0\t0\n20000 -2,5 12,5")) {
            val r = MicResponse.parse(text)!!
            assertEquals(3, r.points)
            assertEquals(3.2, r.correctionDb(20.5), 1e-9)
            assertEquals(2.5, r.correctionDb(20_000.0), 1e-9)
        }
    }

    @Test fun `a correction is held to its limit and a file without points is refused`() {
        val r = MicResponse.parse("20 -60\n1000 0")!!
        assertEquals(MicResponse.MAX_DB, r.correctionDb(20.0), 1e-9)
        assertNull(MicResponse.parse(""))
        assertNull(MicResponse.parse("just words\nand more"))
        assertNull(MicResponse.parse("100 3"))
    }

    @Test fun `a long file is thinned`() {
        val text = (1..5000).joinToString("\n") { "${10 + it * 4} ${it % 7 - 3}" }
        assertEquals(MicResponse.MAX_POINTS, MicResponse.parse(text)!!.points)
    }

    @Test fun `correcting for a microphone's weak low end leaves the pitch where it was`() {
        val rate = 44_100
        val f0 = 41.2  // a bass's low E, its fundamental and first partials where a phone hears little
        val n = PitchDetector.frameFor(f0).let { it + it / 8 }
        val rnd = Random(3)
        val x = FloatArray(n) { i ->
            val t = i.toDouble() / rate
            var v = 0.0
            for (h in 1..12) v += 0.2 / h * sin(2 * PI * f0 * h * t) * exp(-t * 0.8)
            (v + rnd.nextDouble(-1e-4, 1e-4)).toFloat()
        }
        val plain = PitchDetector(PitchDetector.frameFor(f0)).detect(x, rate, minHz = 30.0)
        val corrected = PitchDetector(PitchDetector.frameFor(f0)).apply {
            micResponse = MicResponse.parse("30 -18\n60 -12\n120 -6\n250 -2\n1000 0\n8000 1")
        }.detect(x, rate, minHz = 30.0)
        assertNotNull(plain)
        assertNotNull(corrected)
        assertEquals(plain!!.hz, corrected!!.hz, 0.01)
        assertEquals(f0, corrected.hz, 0.05)
    }
}
