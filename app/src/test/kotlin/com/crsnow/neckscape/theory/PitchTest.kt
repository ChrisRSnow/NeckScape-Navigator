package com.crsnow.neckscape.theory

import org.junit.Assert.assertEquals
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

class PitchTest {
    private val rate = PluckSynth.SAMPLE_RATE

    private fun hz(midi: Int) = 440.0 * 2.0.pow((midi - 69) / 12.0)

    /** Enough samples for the longer frame, so any detector can take its span from the end. */
    private val length = PitchDetector(PitchDetector.LOW_FRAME).span

    /** What the tuner hears in [x] for an instrument whose lowest string is at [lowest]. */
    private fun hear(x: FloatArray, lowest: Double = hz(40)) = PitchDetector(PitchDetector.frameFor(lowest)).detect(x, rate)

    /**
     * A plucked stiff string as a phone's microphone hears it: partials sharpened by
     * inharmonicity [b] and decaying (the high ones faster), the bass rolled off
     * below [micHz] (fourth order: a low E's fundamental 13 dB down, a bass E1's 37),
     * peaking at [peakDbfs] over white noise at [noiseDbfs], picked [at] of the way along.
     */
    private fun pluck(
        f0: Double, b: Double, seconds: Double = 0.6, peakDbfs: Double = -30.0, noiseDbfs: Double = -85.0,
        micHz: Double = 120.0, partials: IntRange = 1..40, seed: Int = 1, at: Double = 0.13,
    ): FloatArray {
        val random = Random(seed)
        val out = DoubleArray((seconds * rate).toInt())
        for (h in partials) {
            val f = h * f0 * sqrt(1 + b * h * h)
            if (f > 8000) break
            val r = (f / micHz).pow(4)
            val a = abs(sin(PI * h * at)) / h * r / sqrt(1 + r * r)
            val decay = 3.0 * rate / (1 + 0.15 * h)
            val phase = random.nextDouble() * 2 * PI
            for (i in out.indices) out[i] += a * exp(-i / decay) * sin(2 * PI * f * i / rate + phase)
        }
        val scale = 10.0.pow(peakDbfs / 20) / out.maxOf { abs(it) }
        val noise = 10.0.pow(noiseDbfs / 20) * sqrt(12.0)
        return FloatArray(out.size) { (out[it] * scale + noise * (random.nextDouble() - 0.5)).toFloat() }
    }

    /**
     * [seconds] of a quiet room, white noise at [dbfs]: what a tracker hears before the first note, so
     * it knows the room (a note there from the very start would be the room).
     */
    private fun room(seconds: Double = 0.5, dbfs: Double = -85.0, seed: Int = 4): FloatArray {
        val random = Random(seed)
        val noise = 10.0.pow(dbfs / 20) * sqrt(12.0)
        return FloatArray((seconds * rate).toInt()) { (noise * (random.nextDouble() - 0.5)).toFloat() }
    }

    /** A room's rumble as a phone hears it: white noise through four one-pole low-passes at [cornerHz], [dbfs] RMS. */
    private fun rumble(n: Int, dbfs: Double, cornerHz: Double, seed: Int = 6): DoubleArray {
        val random = Random(seed)
        val a = exp(-2 * PI * cornerHz / rate)
        val stages = DoubleArray(4)
        val y = DoubleArray(n) {
            var x = random.nextDouble() - 0.5
            for (k in stages.indices) {
                stages[k] = (1 - a) * x + a * stages[k]
                x = stages[k]
            }
            x
        }
        val gain = 10.0.pow(dbfs / 20) / sqrt(y.sumOf { it * it } / n)
        return DoubleArray(n) { y[it] * gain }
    }

    /** A string-like tone: a fundamental with weaker harmonics (the 2nd strong, as on a guitar), plus noise. */
    private fun tone(f: Double, noise: Double = 0.0, seed: Int = 1): FloatArray {
        val random = Random(seed)
        return FloatArray(length) { i ->
            val t = i.toDouble() / rate
            val s = 0.5 * sin(2 * PI * f * t) + 0.45 * sin(4 * PI * f * t) + 0.2 * sin(6 * PI * f * t) + 0.1 * sin(8 * PI * f * t)
            (0.4 * s + noise * (random.nextDouble() - 0.5)).toFloat()
        }
    }

    @Test fun `every open string of every preset is heard within a cent`() {
        for (tuning in Tunings.all) for (m in tuning.midi) {
            for (offset in listOf(-30.0, 0.0, 12.0)) {
                val f = hz(m) * 2.0.pow(offset / 1200)
                val heard = hear(tone(f), hz(tuning.midi.min()))!!.hz
                assertTrue("${tuning.name} ${m} ${offset}¢: heard ${cents(heard, f)}¢ off", abs(cents(heard, f)) < 1.0)
            }
        }
    }

    @Test fun `noise doesn't throw it off`() {
        for (m in listOf(28, 40, 45, 57, 64)) {
            val heard = hear(tone(hz(m), noise = 0.2, seed = m), hz(m))!!.hz
            assertTrue("midi $m: ${cents(heard, hz(m))}¢", abs(cents(heard, hz(m))) < 3.0)
        }
    }

    @Test fun `the app's own plucked strings are in tune`() {
        // Each sound, from the low E to the top fret: the reference notes the tuner plays have to be right.
        for (instrument in listOf(Instrument.Acoustic, Instrument.Classical, Instrument.Electric)) for (m in 40..88 step 4) {
            val pcm = PluckSynth.render(listOf(NoteEvent(m, 0.0)), ring = 1.0, instrument = instrument)
            val window = FloatArray(PitchDetector().span) { pcm[4000 + it] / 32768f }
            val heard = hear(window)!!.hz
            assertTrue("$instrument midi $m: ${cents(heard, hz(m))}¢", abs(cents(heard, hz(m))) < 1.0)
        }
    }

    @Test fun `an octave slip for a frame or two doesn't move the reading`() {
        val tracker = PitchTracker(rate)
        tracker.feed(room())
        var t = 0
        fun play(f: Double, seconds: Double) {
            val block = FloatArray((seconds * rate).toInt()) { i -> (0.3 * sin(2 * PI * f * (t + i).toDouble() / rate)).toFloat() }
            t += block.size
            tracker.feed(block)
        }
        play(110.0, 0.6)
        play(220.0, 0.08)
        assertTrue("held A2: ${tracker.hz}", abs(cents(tracker.hz!!, 110.0)) < 2)
        play(220.0, 0.6)
        assertTrue("then A3 once it's clearly meant: ${tracker.hz}", abs(cents(tracker.hz!!, 220.0)) < 2)
    }

    @Test fun `silence and noise aren't notes`() {
        assertNull(hear(FloatArray(length)))
        val random = Random(7)
        for (lowest in listOf(hz(40), hz(28))) assertNull(hear(FloatArray(length) { (random.nextDouble() - 0.5).toFloat() }, lowest))
    }

    @Test fun `the FFT matches a plain DFT`() {
        val random = Random(3)
        val x = DoubleArray(64) { random.nextDouble() - 0.5 }
        val re = x.copyOf()
        val im = DoubleArray(64)
        fft(re, im)
        for (k in 0 until 64) {
            val dRe = (0 until 64).sumOf { x[it] * kotlin.math.cos(2 * PI * k * it / 64) }
            val dIm = (0 until 64).sumOf { -x[it] * sin(2 * PI * k * it / 64) }
            assertEquals(dRe, re[k], 1e-9)
            assertEquals(dIm, im[k], 1e-9)
        }
        fft(re, im, inverse = true)
        for (k in 0 until 64) assertEquals(x[k], re[k], 1e-12)
    }

    @Test fun `two real signals' FFTs from one match each on its own`() {
        val random = Random(4)
        val a = DoubleArray(256) { random.nextDouble() - 0.5 }
        val b = DoubleArray(256) { 1e-3 * (random.nextDouble() - 0.5) }
        val (ar, ai) = a.copyOf() to DoubleArray(256)
        val (br, bi) = b.copyOf() to DoubleArray(256)
        fftOfTwo(ar, ai, br, bi)
        for ((x, re, im) in listOf(Triple(a, ar, ai), Triple(b, br, bi))) {
            val r = x.copyOf()
            val i = DoubleArray(256)
            fft(r, i)
            for (k in 0..128) {
                assertEquals(r[k], re[k], 1e-13)
                assertEquals(i[k], im[k], 1e-13)
            }
        }
    }

    @Test fun `the tracker holds steady through noise, follows a new note and goes blank in silence`() {
        val tracker = PitchTracker(rate)
        tracker.feed(room())
        fun play(f: Double, seconds: Double, glitches: Boolean = false) {
            val n = (seconds * rate).toInt()
            val random = Random(5)
            val block = FloatArray(n) { i ->
                val t = i.toDouble() / rate
                val s = 0.3 * sin(2 * PI * f * t) + 0.2 * sin(4 * PI * f * t)
                // Short loud clicks now and then.
                val click = if (glitches && i % 9000 < 200) random.nextDouble() - 0.5 else 0.0
                (s + click).toFloat()
            }
            tracker.feed(block)
        }
        play(110.0, 1.0, glitches = true)
        assertTrue("A2 through clicks: ${tracker.hz}", abs(cents(tracker.hz!!, 110.0)) < 2)
        play(147.0, 0.5)
        assertTrue("then D3: ${tracker.hz}", abs(cents(tracker.hz!!, 147.0)) < 2)
        tracker.feed(FloatArray(rate))
        assertNull(tracker.hz)
    }

    @Test fun `the target string doesn't flicker between two`() {
        val standard = Tunings.all.first()
        // Halfway between A2 and D3 (C3 is 3 semitones above A, 2 below D): held on A if A was the target.
        val c3 = hz(48)
        assertEquals(2, tunerReading(c3, standard).string)
        assertEquals(1, tunerReading(c3, standard, previous = 1).string)
        // Once it's clearly nearer D, it moves.
        assertEquals(2, tunerReading(hz(49), standard, previous = 1).string)
    }

    @Test fun `a string is ticked once it holds in tune`() {
        val standard = Tunings.all.first()
        val tuned = TunedStrings()
        fun at(cents: Double, t: Double) = tuned.update(tunerReading(hz(45) * 2.0.pow(cents / 1200), standard, locked = 1), t)
        assertTrue(!at(3.0, 0.0))
        assertTrue(!at(-2.0, 0.3))
        assertTrue(at(1.0, 0.65))
        assertEquals(setOf(1), tuned.strings)
        // A wobble just past the edge keeps the tick; clearly off loses it.
        at(7.0, 0.8)
        assertEquals(setOf(1), tuned.strings)
        at(25.0, 0.9)
        assertTrue(tuned.strings.isEmpty())
    }

    @Test fun `sweeter tuning offsets move each string's target`() {
        val standard = Tunings.all.first()
        // The B string (index 4) 2 cents flat: a B 2 cents flat reads in tune, a true B reads 2 sharp.
        val sweet = listOf(0.0, 0.0, 0.0, 0.0, -2.0, -2.3)
        val b3 = 440.0 * 2.0.pow((59 - 69) / 12.0)
        assertEquals(0.0, tunerReading(b3 * 2.0.pow(-2 / 1200.0), standard, sweeten = sweet).stringCents, 0.01)
        assertEquals(2.0, tunerReading(b3, standard, sweeten = sweet).stringCents, 0.01)
        // Other strings, and the note's own cents, are untouched.
        assertEquals(0.0, tunerReading(110.0, standard, sweeten = sweet).stringCents, 0.01)
        assertEquals(0.0, tunerReading(b3, standard, sweeten = sweet).noteCents, 0.01)
    }

    @Test fun `a different concert pitch moves the targets and the synth together`() {
        val standard = Tunings.all.first()
        // At A = 442 an A string at 110.5 Hz is in tune; at 440 the same string is 7.8 cents sharp.
        assertEquals(0.0, tunerReading(110.5, standard, a4 = 442.0).stringCents, 0.01)
        assertEquals(7.85, tunerReading(110.5, standard).stringCents, 0.01)
        // And the app plays A at 442 when asked to.
        val pcm = PluckSynth.render(listOf(NoteEvent(69, 0.0)), ring = 1.0, a4 = 442.0)
        val heard = hear(FloatArray(PitchDetector().span) { pcm[4000 + it] / 32768f })!!.hz
        assertTrue("heard $heard", abs(cents(heard, 442.0)) < 1)
    }

    @Test fun `the tuner's bowed strings, and their every string heard`() {
        val (violin, cello, bass) = TunerInstruments.all
        assertEquals(listOf(55, 62, 69, 76), violin.midi)
        assertEquals(listOf(36, 43, 50, 57), cello.midi)
        assertEquals(listOf(28, 33, 38, 43), bass.midi)
        for (t in TunerInstruments.all) for ((s, m) in t.midi.withIndex()) {
            val heard = hear(tone(hz(m) * 2.0.pow(-8 / 1200.0)), hz(t.midi.min()))!!.hz
            val r = tunerReading(heard, t)
            assertEquals("${t.name} string $s", s, r.string)
            assertEquals("${t.name} string $s", -8.0, r.stringCents, 1.0)
        }
        // They're the tuner's alone: the neck's tunings don't include them.
        assertTrue(Tunings.all.none { it.name.startsWith("Violin") || it.name.startsWith("Cello") })
    }

    @Test fun `readings name the note and the string to tune`() {
        val standard = Tunings.all.first()
        val flatA = tunerReading(hz(45) * 2.0.pow(-20 / 1200.0), standard)
        assertEquals("A2", flatA.note)
        assertEquals(1, flatA.string)
        assertEquals(-20.0, flatA.stringCents, 0.01)
        // A sharp G on the D string: the nearest note is G♯3, but locked to D it's 5 semitones up.
        val g = tunerReading(hz(56), standard, locked = 2)
        assertEquals("G♯3", g.note)
        assertEquals(600.0, g.stringCents, 0.01)
        assertEquals("E2", standard.openNote(0))
        assertEquals("E4", standard.openNote(5))
    }

    @Test fun `a note near no string is shown as itself, unless a string is picked`() {
        val standard = Tunings.all.first()
        // A4 from a tone generator, on a guitar: five semitones over the top E, so not "+500 ¢".
        val a = tunerReading(440.0, standard)
        assertTrue(!a.onString)
        assertEquals("A4", a.note)
        assertEquals(0.0, a.cents, 0.01)
        // A 12th-fret E, 3 cents sharp: E5, not "+1203 ¢" against the E string.
        val fretted = tunerReading(hz(76) * 2.0.pow(3 / 1200.0), standard)
        assertTrue(!fretted.onString)
        assertEquals(3.0, fretted.cents, 0.01)
        // An E string a semitone flat is still the E string, to be tuned up; further down it's the note.
        assertTrue(tunerReading(hz(63), standard).onString)
        assertEquals(-100.0, tunerReading(hz(63), standard).cents, 0.01)
        assertTrue(!tunerReading(hz(62) * 2.0.pow(-20 / 1200.0), standard).onString)
        // Picked, it's that string however far: tuning a slack one up from well flat.
        val picked = tunerReading(440.0, standard, locked = 5)
        assertTrue(picked.onString)
        assertEquals(500.0, picked.cents, 0.01)
        // And it neither ticks nor unticks a string.
        val tuned = TunedStrings()
        for (t in 0..10) tuned.update(tunerReading(hz(64), standard), t * 0.1)
        assertEquals(setOf(5), tuned.strings)
        for (t in 11..20) tuned.update(a, t * 0.1)
        assertEquals(setOf(5), tuned.strings)
    }

    @Test fun `bright low strings through a phone's microphone read true, not sharp`() {
        // Stiff strings, the fundamental weak: by the waveform's period (YIN) the low E read
        // 10 cents sharp and a bass's E1 17, until the upper partials had died away.
        for ((name, midi, b) in listOf(
            Triple("guitar E2", 40, 1.1e-4), Triple("drop D", 38, 1.1e-4), Triple("7-string B1", 35, 1.3e-4),
            Triple("cello C2", 36, 5e-5), Triple("bass E1", 28, 1.5e-4),
        )) {
            val heard = hear(pluck(hz(midi), b), hz(midi))!!
            assertEquals(name, 0.0, cents(heard.hz, hz(midi)), 0.5)
            assertEquals("$name B", b, heard.inharmonicity, b * 0.15)
        }
    }

    @Test fun `a missing fundamental is still the note, and a loud 2nd harmonic isn't an octave up`() {
        // A bass E1 and a violin G3 with no fundamental at all.
        assertEquals(0.0, cents(hear(pluck(hz(28), 1.5e-4, partials = 2..40), hz(28))!!.hz, hz(28)), 0.5)
        assertEquals(0.0, cents(hear(pluck(hz(55), 3e-5, partials = 2..30), hz(55))!!.hz, hz(55)), 0.5)
        val f = hz(62)
        val d4 = FloatArray(length) { i -> (0.1 * sin(2 * PI * f * i / rate) + 0.4 * sin(4 * PI * f * i / rate) + 0.1 * sin(6 * PI * f * i / rate)).toFloat() }
        assertEquals(0.0, cents(hear(d4, hz(55))!!.hz, f), 0.5)
    }

    @Test fun `quiet notes from a microphone with no automatic gain are heard`() {
        // A low E at -60 dBFS: under the old fixed gate (-54 dBFS RMS), nothing.
        for (level in listOf(-45.0, -60.0)) {
            val heard = hear(pluck(hz(40), 1.1e-4, peakDbfs = level, noiseDbfs = level - 40))
            assertEquals("$level dBFS", 0.0, cents(heard!!.hz, hz(40)), 0.5)
        }
    }

    @Test fun `a faint hum in a quiet room isn't a note`() {
        val random = Random(9)
        val quiet = 10.0.pow(-102 / 20.0)
        val hum = FloatArray(length) { i ->
            val t = i.toDouble() / rate
            (quiet * (sin(2 * PI * 50 * t) + 0.5 * sin(2 * PI * 100 * t) + 0.3 * sin(2 * PI * 150 * t)) + 1e-6 * (random.nextDouble() - 0.5)).toFloat()
        }
        assertNull(hear(hum))
        // The same hum loud enough to hear is one.
        val loud = FloatArray(length) { hum[it] * 1000 }
        assertEquals(50.0, hear(loud, hz(28))!!.hz, 0.01)
    }

    @Test fun `the phase refinement pins a steady tone between bins`() {
        for (lowest in listOf(hz(40), hz(28))) for (f in listOf(41.2, 82.41, 440.0, 441.37, 1234.56)) {
            val x = FloatArray(length) { i -> (0.5 * sin(2 * PI * f * i / rate)).toFloat() }
            assertEquals("$f Hz", f, hear(x, lowest)!!.hz, 0.001)
        }
    }

    @Test fun `the fit takes the partials, not phantom ones beside them`() {
        // Phantom partials (a guitar's longitudinal modes) at the sums of two partials sit flat of
        // the real partial there, 2 f_8 is 25 Hz under f_16: picked, they'd pull B (and f0) off.
        val f0 = hz(40)
        val b = 2e-4
        fun partial(h: Int) = h * f0 * sqrt(1 + b * h * h)
        val x = FloatArray(length) { i ->
            val t = i.toDouble() / rate
            var s = 0.0
            for (h in 1..30) s += 0.5 / h * sin(2 * PI * partial(h) * t + h)
            for (h in 5..15) s += 0.3 / (2 * h) * sin(2 * PI * 2 * partial(h) * t)
            (0.3 * s).toFloat()
        }
        val heard = hear(x)!!
        assertEquals("the first partial", 0.0, cents(heard.hz, partial(1)), 0.1)
        assertEquals(b, heard.inharmonicity, 0.05 * b)
        assertTrue("${heard.partials} partials", heard.partials >= 25)
    }

    @Test fun `a pluck's bright start through a small speaker isn't read an octave or a twelfth up`() {
        // Heard from a laptop: nothing under the 3rd harmonic, the loudest partials around 1.2 kHz. The
        // eight strongest peaks are all upper partials, so the fundamental comes from their spacing; and
        // scored over a shared band, 2·f0 and 3·f0 don't win on partials the true one wasn't counted for.
        for (midi in listOf(40, 45, 35)) {
            val f0 = hz(midi)
            val x = FloatArray(length) { i ->
                val t = i.toDouble() / rate
                var s = 0.0
                for (h in 3..40) {
                    val f = h * f0 * sqrt(1 + 1e-4 * h * h)
                    s += sin(2 * PI * f * t + h) / (1 + ((f - 1200) / 400).pow(2)) / sqrt(h.toDouble())
                }
                (0.05 * s).toFloat()
            }
            assertEquals("midi $midi", 0.0, cents(hear(x, hz(40))!!.hz, f0), 0.5)
        }
    }

    @Test fun `room rumble beside a missing fundamental doesn't pull the reading`() {
        // A drop-D string with no fundamental (a small speaker) and the room's rumble 2 Hz above where it
        // would be: taken for the fundamental, it read 11 cents sharp. Off the stiff-string line, it's dropped.
        val f0 = hz(38)
        val b = 1.1e-4
        val x = FloatArray(length) { i ->
            val t = i.toDouble() / rate
            var s = 0.4 * sin(2 * PI * (f0 + 2.0) * t)
            for (h in 2..30) s += sin(2 * PI * h * f0 * sqrt(1 + b * h * h) * t + h) / h
            (0.1 * s).toFloat()
        }
        assertEquals(0.0, cents(hear(x, hz(40))!!.hz, f0), 0.5)
    }

    @Test fun `a body resonance a third of the way down doesn't take the note down a twelfth`() {
        // Like a recorded classical guitar's E3 (tools/tuner_corpus.py): beside its partials (the 4th missing),
        // a resonance 9 dB down near a third of the note and a faint one near two thirds. A fundamental
        // a third as high got every partial as its 3rd, 6th, 9th… and the gaps filled: it read 54 Hz.
        val f0 = 163.3
        val parts = mapOf(1 to 1.0, 2 to 0.48, 3 to 0.17, 5 to 0.008, 6 to 0.009)
        val x = FloatArray(length) { i ->
            val t = i.toDouble() / rate
            var s = 0.35 * sin(2 * PI * 53.8 * t) + 0.0116 * sin(2 * PI * 113.0 * t + 1)
            for ((h, a) in parts) s += a * sin(2 * PI * h * f0 * t + h)
            (0.01 * s).toFloat()
        }
        assertEquals(0.0, cents(hear(x)!!.hz, f0), 1.0)
    }

    @Test fun `a note only just starting in the frame waits until it fills half`() {
        val detector = PitchDetector(PitchDetector.FRAME)
        val note = pluck(hz(45), 1e-4, seconds = 1.0, peakDbfs = -30.0)
        // The pluck a quarter of a frame from the end: a short burst, not read yet.
        val late = FloatArray(detector.span) { i -> if (i < detector.span - detector.frame / 4) 0f else note[i - (detector.span - detector.frame / 4)] }
        assertNull(detector.detect(late, rate))
        assertTrue(detector.onset)
        // Three quarters in: read true.
        val filled = FloatArray(detector.span) { i -> if (i < detector.span - 3 * detector.frame / 4) 0f else note[i - (detector.span - 3 * detector.frame / 4)] }
        assertEquals(0.0, cents(detector.detect(filled, rate)!!.hz, hz(45)), 1.0)
        assertTrue(!detector.onset)
    }

    @Test fun `a new pluck takes over from the last note at once, with nothing wrong between`() {
        val tracker = PitchTracker(rate)
        tracker.feed(room())
        val old = pluck(hz(40), 1.1e-4, seconds = 1.0, peakDbfs = -45.0)
        val new = pluck(hz(45), 1e-4, seconds = 1.0, peakDbfs = -30.0, seed = 2)
        var t = 0.0
        var switched = Double.NaN
        for (x in listOf(old, new)) for (start in x.indices step 1024) {
            tracker.feed(x.copyOfRange(start, minOf(x.size, start + 1024)))
            t += 1024.0 / rate
            val heard = tracker.hz ?: continue
            // Settled, it's within 2 cents; just after a pluck it may be a few off, but it's never another note.
            val near = listOf(40, 45).firstOrNull { abs(cents(heard, hz(it))) < if (tracker.sure) 2.0 else 10.0 }
            assertTrue("$heard Hz at $t s", near != null)
            if (near == 45 && switched.isNaN()) switched = t - 1.0
        }
        // The first reading after the pluck takes over (0.21 s in): the frame the pluck has only just
        // filled is held back, as read it was often the wrong note.
        assertTrue("took $switched s", switched < 0.25)
    }

    @Test fun `a steady note is settled, a wavering one isn't`() {
        fun settledShare(cents: (Double) -> Double): Double {
            val tracker = PitchTracker(rate, hz(45))
            val lead = room()
            tracker.feed(lead)
            var frames = 0
            var sure = 0
            tracker.onFrame = { if (it.sample > lead.size + rate) { frames++; if (it.sure) sure++ } }
            var phase = 0.0
            val x = FloatArray(3 * rate) { i ->
                phase += 2 * PI * hz(45) * 2.0.pow(cents(i.toDouble() / rate) / 1200) / rate
                (0.2 * sin(phase) + 0.15 * sin(2 * phase) + 0.05 * sin(3 * phase)).toFloat()
            }
            tracker.feed(x)
            return sure.toDouble() / frames
        }
        assertEquals("steady", 1.0, settledShare { 0.0 }, 0.0)
        // A string still swinging after a hard pluck, or a peg being turned: ±15 cents twice a second.
        val wavering = settledShare { t -> 15 * sin(2 * PI * 2 * t) }
        assertTrue("wavering, settled ${"%.2f".format(wavering)} of the time", wavering < 0.3)
    }

    @Test fun `a fading bass string down to three partials keeps its stiffness, so doesn't read sharp`() {
        // A phone hears a bass E1 without its fundamental; once all but the 2nd to 4th partials have died,
        // there are too few to fit the string's stiffness, and taken as unstiff it reads 2.5 cents sharp.
        val b = 4e-4
        val tracker = PitchTracker(rate, hz(28))
        tracker.feed(room())
        tracker.feed(pluck(hz(28), b, seconds = 1.5, partials = 2..40))
        assertEquals("ringing", 0.0, cents(tracker.hz!!, hz(28)), 0.5)
        val faded = pluck(hz(28), b, seconds = 2.0, peakDbfs = -45.0, partials = 2..4, seed = 2)
        tracker.feed(faded)
        assertEquals("faded", 0.0, cents(tracker.hz!!, hz(28)), 0.5)
        // Without the stiffness it had: the reading the test guards against.
        val plain = PitchDetector(PitchDetector.LOW_FRAME).detect(faded.copyOfRange(faded.size - length, faded.size), rate)!!
        assertTrue("unstiff ${cents(plain.hz, hz(28))}", cents(plain.hz, hz(28)) > 1.5)
    }

    @Test fun `the low instruments get the longer frame`() {
        assertEquals(PitchDetector.FRAME, PitchDetector.frameFor(hz(40)))
        assertEquals(PitchDetector.FRAME, PitchDetector.frameFor(hz(38)))
        for (low in listOf(36, 35, 28)) assertEquals(PitchDetector.LOW_FRAME, PitchDetector.frameFor(hz(low)))
    }

    @Test fun `the tracker settles on a quiet, bright low E soon after the pluck and never strays`() {
        for ((midi, b) in listOf(40 to 1.1e-4, 28 to 1.5e-4)) {
            val tracker = PitchTracker(rate, hz(midi))
            tracker.feed(room())
            val x = pluck(hz(midi), b, seconds = 2.0, peakDbfs = -45.0)
            var settled = Double.NaN
            for (start in x.indices step 1024) {
                tracker.feed(x.copyOfRange(start, minOf(x.size, start + 1024)))
                val heard = tracker.hz ?: continue
                val t = (start + 1024.0) / rate
                // The first reading or two, from a frame the pluck has only just filled, can be a few cents
                // off (an onset this abrupt, from silence): shown dimmed until three readings agree.
                assertEquals("midi $midi at $t s", 0.0, cents(heard, hz(midi)), if (tracker.sure) 1.0 else 10.0)
                if (settled.isNaN() && tracker.sure) settled = t
            }
            assertTrue("midi $midi settled at $settled s", settled < if (midi < 30) 0.7 else 0.5)
        }
    }

    @Test fun `a phone's room rumble isn't read as a low note`() {
        // Rumble far over the hiss above it, as a phone hears a room. Against one median for the whole
        // spectrum (the hiss), the rumble's own ripples stood out as partials, and a bass tuner read 54-70 Hz.
        val random = Random(8)
        val hiss = 10.0.pow(-100 / 20.0) * sqrt(12.0)
        for (dbfs in listOf(-65.0, -45.0)) for (corner in listOf(40.0, 60.0)) {
            val low = rumble(length, dbfs, corner)
            val x = FloatArray(length) { (low[it] + hiss * (random.nextDouble() - 0.5)).toFloat() }
            val heard = PitchDetector(PitchDetector.LOW_FRAME).detect(x, rate, minHz = hz(28) / sqrt(2.0))
            assertNull("$dbfs dBFS below $corner Hz: ${heard?.hz}", heard)
        }
    }

    @Test fun `a low string being turned is followed as quickly as a guitar string`() {
        // A cello's G string turned up 30 cents over 0.3 s. The long frame alone took 0.35 s after the
        // peg stopped to read the new pitch; the guitar's frame takes 0.23 s.
        val f1 = hz(43)
        val f2 = f1 * 2.0.pow(30 / 1200.0)
        val tracker = PitchTracker(rate, hz(36))
        tracker.feed(room())
        var phase = 0.0
        val x = FloatArray((2.5 * rate).toInt()) { i ->
            val t = i.toDouble() / rate
            phase += 2 * PI * f1 * 2.0.pow(30 * ((t - 1.0) / 0.3).coerceIn(0.0, 1.0) / 1200) / rate
            (0.01 * (sin(phase) + 0.6 * sin(2 * phase) + 0.4 * sin(3 * phase) + 0.3 * sin(4 * phase))).toFloat()
        }
        var on = Double.NaN
        for (start in x.indices step 1024) {
            tracker.feed(x.copyOfRange(start, minOf(x.size, start + 1024)))
            val t = (start + 1024.0) / rate
            val near = tracker.hz?.let { abs(cents(it, f2)) < 2 } ?: false
            if (t > 1.3 && near && on.isNaN()) on = t - 1.3
            if (t > 1.3 && !near) on = Double.NaN
        }
        assertTrue("on the new pitch $on s after the peg stopped", on < 0.28)
    }

    @Test fun `the room's hum doesn't start a reading or take over from a fading note, but a pluck does`() {
        // A G2 hum in the room (a fridge, a fan), clear enough to read, then a low E plucked over it that
        // dies away into it: nothing until the pluck, then only E2, never G2.
        val random = Random(12)
        val hiss = 10.0.pow(-85 / 20.0) * sqrt(12.0)
        val hum = FloatArray(5 * rate) { i ->
            val phase = 2 * PI * hz(43) * i / rate
            (10.0.pow(-60 / 20.0) * (sin(phase) + 0.5 * sin(2 * phase) + 0.3 * sin(3 * phase)) + hiss * (random.nextDouble() - 0.5)).toFloat()
        }
        val pluckAt = rate
        val e = pluck(hz(40), 1.1e-4, seconds = 4.0, peakDbfs = -35.0, noiseDbfs = -120.0)
        for (i in e.indices) hum[pluckAt + i] += e[i]
        val tracker = PitchTracker(rate)
        var first = Double.NaN
        for (start in hum.indices step 1024) {
            tracker.feed(hum.copyOfRange(start, minOf(hum.size, start + 1024)))
            val t = (start + 1024.0 - pluckAt) / rate
            val heard = tracker.hz ?: continue
            assertTrue("$heard Hz at $t s", t > 0 && abs(cents(heard, hz(40))) < if (tracker.sure) 2.0 else 10.0)
            if (first.isNaN()) first = t
        }
        assertTrue("E2 after $first s", first < 0.3)
    }

    @Test fun `the sensitivity sets how far over the noise a note must stand`() {
        // A quiet low E over the hiss: the detector says how far its loudest partial stood.
        val x = pluck(hz(40), 1.1e-4, peakDbfs = -60.0, noiseDbfs = -95.0)
        val detector = PitchDetector()
        assertTrue(detector.detect(x, rate) != null)
        val margin = detector.marginDb
        assertTrue("$margin dB over the noise", margin > PitchDetector.OVER_FLOOR_DB)
        assertTrue("a little less needed", detector.detect(x, rate, overFloorDb = margin - 1) != null)
        assertNull("a little more needed", detector.detect(x, rate, overFloorDb = margin + 1))
        assertTrue("still measured", abs(detector.marginDb - margin) < 1e-9)
        assertNull("nothing to measure in silence", PitchDetector().apply { detect(FloatArray(length), rate) }.marginDb.takeUnless { it.isNaN() })

        // The tracker's setting: set beyond what the note reaches, it isn't shown.
        val deaf = PitchTracker(rate).apply { overFloorDb = 70.0 }
        deaf.feed(room())
        deaf.feed(pluck(hz(40), 1.1e-4, seconds = 1.0, peakDbfs = -45.0))
        assertNull(deaf.hz)
        assertTrue("heard, but under 70 dB over the noise: ${deaf.marginDb}", deaf.marginDb < 70.0)
    }

    @Test fun `a very stiff string, such as a mandolin's fretted at the 12th, reads its first partial, not sharp`() {
        // At half its length a mandolin's G string is four times as stiff: its 4th partial already 3 % sharp,
        // past where a fundamental's harmonics are looked for, so its stiffness has to be followed up the series.
        // (Before, the reading was the lowest few partials' average, flitting between true and 6-12 cents sharp.)
        for (b in listOf(1e-3, 3e-3, 5e-3)) for (at in listOf(0.13, 0.2, 0.3)) {
            val f1 = hz(67) * sqrt(1 + b)
            val tracker = PitchTracker(rate, hz(55))
            tracker.feed(room())
            val x = pluck(hz(67), b, seconds = 1.5, peakDbfs = -35.0, at = at)
            var sure = 0
            for (start in 0 until x.size - 1024 step 1024) {
                tracker.feed(x.copyOfRange(start, start + 1024))
                val heard = tracker.hz ?: continue
                if (!tracker.sure) continue
                sure++
                assertEquals("B $b, picked at $at, ${start.toDouble() / rate} s in", 0.0, cents(heard, f1), 0.5)
            }
            assertTrue("B $b, picked at $at: settled for $sure readings", sure > 15)
        }
    }

    @Test fun `a room tone is left out unless a partial is much louder there`() {
        // A steady G3 buzz (three harmonics) at −60 dBFS over the hiss: a note, unless they're the room's tones.
        val random = Random(14)
        fun g3(dbfs: Double) = FloatArray(length) { i ->
            val phase = 2 * PI * hz(55) * i / rate
            (10.0.pow(dbfs / 20) * (sin(phase) + 0.6 * sin(2 * phase) + 0.4 * sin(3 * phase)) +
                10.0.pow(-85 / 20.0) * sqrt(12.0) * (random.nextDouble() - 0.5)).toFloat()
        }
        val detector = PitchDetector()
        assertEquals(hz(55), detector.detect(g3(-60.0), rate)!!.hz, 0.01)
        val tones = detector.heardPeaks.filter { it.db > -80 }
        assertEquals("${tones.map { it.hz }}", 3, tones.size)
        assertNull("the room's", detector.detect(g3(-60.0), rate, roomTones = tones))
        assertEquals("still heard, for learning", 3, detector.heardPeaks.count { it.db > -80 })
        assertNull("not much louder", detector.detect(g3(-56.0), rate, roomTones = tones))
        assertEquals("a string ${PitchDetector.ROOM_TONE_DB} dB louder there is kept", hz(55), detector.detect(g3(-50.0), rate, roomTones = tones)!!.hz, 0.01)
    }

    @Test fun `the room's steady tones are learned between notes and kept through them, not a fading one`() {
        // Mains hum at 100 and 150 Hz and a fan's 118 Hz, as loud as a quiet note, and a tone at 330 Hz
        // fading 6 dB a second (a string dying away); then a low E plucked over it all.
        val random = Random(13)
        val hiss = 10.0.pow(-85 / 20.0) * sqrt(12.0)
        val hum = 10.0.pow(-70 / 20.0)
        val x = FloatArray(6 * rate) { i ->
            val t = i.toDouble() / rate
            (hum * (sin(2 * PI * 100 * t) + 0.6 * sin(2 * PI * 150 * t + 1) + 0.7 * sin(2 * PI * 118 * t + 2)) +
                10.0.pow((-60 - 6 * t) / 20) * sin(2 * PI * 330 * t) + hiss * (random.nextDouble() - 0.5)).toFloat()
        }
        val pluckAt = 3 * rate
        val e = pluck(hz(40), 1.1e-4, seconds = 3.0, peakDbfs = -40.0, noiseDbfs = -120.0)
        for (i in e.indices) x[pluckAt + i] += e[i]
        val tracker = PitchTracker(rate).apply { ignoreRoomTones = true }
        fun feed(from: Double, to: Double) {
            for (start in (from * rate).toInt() until (to * rate).toInt() step 1024) tracker.feed(x.copyOfRange(start, start + 1024))
        }
        feed(0.0, 0.5)
        assertTrue("not steady for long enough yet: ${tracker.roomTones}", tracker.roomTones.isEmpty())
        feed(0.5, 3.0)
        val learned = tracker.roomTones
        assertEquals("$learned", 3, learned.size)
        for ((tone, f) in learned.zip(listOf(100.0, 118.0, 150.0))) assertEquals(f, tone, 0.5)
        assertNull(tracker.hz)
        var sure = 0
        for (start in pluckAt until pluckAt + 2 * rate step 1024) {
            tracker.feed(x.copyOfRange(start, start + 1024))
            val heard = tracker.hz ?: continue
            assertTrue("$heard Hz", abs(cents(heard, hz(40))) < if (tracker.sure) 2.0 else 10.0)
            if (tracker.sure) sure++
        }
        assertTrue("settled on E2 for $sure readings", sure > 30)
        assertEquals("kept through the note", learned, tracker.roomTones)
    }
}
