package com.crsnow.neckscape.theory

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A pitch heard by [PitchDetector]: the string's fundamental in Hz, its
 * inharmonicity B (how far stiffness sharpens the upper partials; 0 when too few
 * were heard to say) and how many partials were matched.
 */
data class Pitch(val hz: Double, val inharmonicity: Double = 0.0, val partials: Int = 1)

/**
 * Pitch from the harmonic series in the spectrum, not from the waveform's period:
 *
 * - A Hann-windowed FFT of [frame] samples, in dBFS (a full-scale sine is 0 dB).
 *   The noise floor is its median; peaks are the local maxima well above it, each
 *   placed between bins by a parabola, then exactly by how far its phase turned
 *   since a second frame [hop] samples earlier (a phase vocoder: well under a
 *   hundredth of a hertz on a steady tone, where a bin is 5.4 Hz wide).
 * - The fundamental is the candidate (each strong peak ÷ 1–4, and the spacing of
 *   two of them) whose harmonics best explain the strongest peaks, less a penalty
 *   for each gap below its highest match: an octave up explains only the even
 *   harmonics, an octave down leaves the odd ones empty. Every candidate is scored
 *   over the same band. A weak or missing fundamental, as a phone's microphone
 *   hears a low E, a cello's C or a bass string, doesn't matter, nor a pluck's
 *   first moments, when the upper partials are all there is.
 * - Strings are stiff: their partials run sharp, f_h = h·f0·√(1 + B·h²). Fitting
 *   f0 and B to up to [MAX_HARMONIC] partials gives the string's true pitch,
 *   where the period (or an average of the partials) reads a bright low string
 *   several cents sharp until its upper partials die away. Each harmonic takes
 *   the peak nearest its prediction, so phantom partials aren't picked, and one
 *   that won't fit the rest is dropped: a phone hears the room's rumble down
 *   where a low string's fundamental is.
 * - Nothing is reported unless the strongest peak stands [OVER_FLOOR_DB] over the
 *   floor and reaches [GATE_DBFS]: a microphone with no automatic gain is quiet,
 *   so the gate follows the room rather than a fixed loudness.
 */
class PitchDetector(val frame: Int = FRAME) {
    val hop = frame / 8
    /** Samples [detect] looks at: the frame, and the [hop] before it. */
    val span = frame + hop

    private val window = DoubleArray(frame) { 0.5 - 0.5 * cos(2 * PI * it / frame) }
    /** A full-scale sine's bin is Σwindow / 2: subtracted so it reads 0 dBFS at any frame size. */
    private val fullScale = 20 * log10(window.sum() / 2)
    private val re = DoubleArray(frame)
    private val im = DoubleArray(frame)
    private val earlierRe = DoubleArray(frame)
    private val earlierIm = DoubleArray(frame)
    private val db = DoubleArray(frame / 2 + 1)

    private class Peak(val hz: Double, val db: Double) {
        val amp = 10.0.pow(db / 20)
    }

    /** Whether the last [detect] found a note only just starting (and so gave no pitch yet). */
    var onset = false
        private set

    /**
     * The pitch at the end of [samples] (−1..1, at least [span] of them), between
     * [minHz] and [maxHz], or null if nothing stands clearly over the noise.
     */
    fun detect(samples: FloatArray, sampleRate: Int, minHz: Double = MIN_HZ, maxHz: Double = MAX_HZ, gateDbfs: Double = GATE_DBFS): Pitch? {
        require(samples.size >= span) { "need $span samples, had ${samples.size}" }
        onset = starting(samples)
        if (onset) return null
        spectrum(samples, samples.size - frame, re, im)
        spectrum(samples, samples.size - span, earlierRe, earlierIm)
        val binHz = sampleRate.toDouble() / frame
        val top = minOf(16_000.0, sampleRate * 0.48)
        val kMin = maxOf(2, ceil(MIN_HZ / binHz).toInt())
        val kMax = minOf(frame / 2 - 3, (top / binHz).toInt())
        for (k in kMin - 2..kMax + 2) db[k] = 10 * log10(re[k] * re[k] + im[k] * im[k] + 1e-30) - fullScale

        val floor = noiseFloor(kMin, kMax)
        val peaks = peaks(kMin, kMax, floor, binHz)
        val loudest = peaks.firstOrNull()?.db ?: return null
        if (loudest < floor + OVER_FLOOR_DB || loudest < gateDbfs) return null
        val start = fundamental(peaks, binHz, minHz, maxHz) ?: return null
        return fit(peaks, start, binHz, top).takeIf { it.hz in minHz..maxHz }
    }

    /**
     * Whether a note is only just starting in the frame: its second half more than [ONSET_DB] louder than
     * its first. A pluck in the last part of a frame is a short burst whose smeared partials a fundamental
     * an octave or a twelfth down matches as well as the true one; half a frame later it reads true.
     */
    private fun starting(samples: FloatArray): Boolean {
        val from = samples.size - frame
        val half = frame / 2
        var first = 0.0
        var second = 0.0
        for (i in 0 until half) {
            val a = samples[from + i].toDouble()
            val b = samples[from + half + i].toDouble()
            first += a * a
            second += b * b
        }
        return second > first * 10.0.pow(ONSET_DB / 10)
    }

    private fun spectrum(samples: FloatArray, from: Int, re: DoubleArray, im: DoubleArray) {
        for (i in 0 until frame) {
            re[i] = samples[from + i] * window[i]
            im[i] = 0.0
        }
        fft(re, im)
    }

    /** The median level: most bins hold only noise. */
    private fun noiseFloor(kMin: Int, kMax: Int): Double {
        val stride = maxOf(1, (kMax - kMin) / 4096)
        val levels = DoubleArray((kMax - kMin) / stride + 1) { db[kMin + it * stride] }
        levels.sort()
        return levels[levels.size / 2]
    }

    /** Local maxima over the floor, loudest first, at most [MAX_PEAKS] and none [PEAK_RANGE_DB] under the loudest. */
    private fun peaks(kMin: Int, kMax: Int, floor: Double, binHz: Double): List<Peak> {
        val found = ArrayList<Peak>()
        for (k in kMin..kMax) {
            val y = db[k]
            if (y <= floor + 10 || y <= db[k - 1] || y < db[k + 1] || y < db[k - 2] || y < db[k + 2]) continue
            val a = db[k - 1]
            val c = db[k + 1]
            val curve = a - 2 * y + c
            var offset = 0.0
            var level = y
            if (curve < 0) {
                offset = (0.5 * (a - c) / curve).coerceIn(-0.5, 0.5)
                level = y - 0.25 * (a - c) * offset
            }
            found += Peak(refine(k, k + offset) * binHz, level)
        }
        found.sortByDescending { it.db }
        val loudest = found.firstOrNull()?.db ?: return found
        return found.take(MAX_PEAKS).filter { it.db >= loudest - PEAK_RANGE_DB }
    }

    /**
     * The peak at bin [k], from how far its phase turned over the [hop] between the
     * two frames; the parabola's [estimate] if the two disagree (another partial
     * close by, or a note changing).
     */
    private fun refine(k: Int, estimate: Double): Double {
        val expected = 2 * PI * k * hop / frame
        var turned = atan2(im[k], re[k]) - atan2(earlierIm[k], earlierRe[k]) - expected
        turned -= 2 * PI * kotlin.math.round(turned / (2 * PI))
        val bin = k + turned * frame / (2 * PI * hop)
        return if (abs(bin - estimate) <= 0.75) bin else estimate
    }

    /** The candidate whose harmonic series best explains the strongest peaks; ties go to the higher. */
    private fun fundamental(peaks: List<Peak>, binHz: Double, minHz: Double, maxHz: Double): Double? {
        val strong = peaks.take(SCORED_PEAKS)
        val aMax = strong.first().amp
        val loudest = strong.take(CANDIDATE_PEAKS)
        val candidates = ArrayList<Double>()
        for (p in loudest) for (d in 1..4) candidates += p.hz / d
        // Two partials are a whole number of fundamentals apart, even when the low ones are missing: a pluck's
        // bright start, through a small speaker or a phone's microphone, can be nothing but upper partials.
        for (i in loudest.indices) for (j in i + 1 until loudest.size) {
            val apart = abs(loudest[i].hz - loudest[j].hz)
            for (d in 1..2) candidates += apart / d
        }
        // High up a stiff string's partials spread apart (the 19th of a low B is 2 % sharp, its spacing 5 %
        // wide): the lowest of the strong peaks, barely sharpened, over their harmonic number.
        for (p in strong.sortedBy { it.hz }.take(LOWEST_PEAKS)) for (d in 1..6) candidates += p.hz / d
        candidates.removeAll { it < minHz || it > maxHz }
        if (candidates.isEmpty()) return null
        var best = Double.NEGATIVE_INFINITY
        var bestHz = 0.0
        for (f in candidates) {
            val s = score(strong, f, binHz, aMax)
            if (s > best + 1e-9 || (abs(s - best) <= 1e-9 && f > bestHz)) {
                best = s
                bestHz = f
            }
        }
        return bestHz.takeIf { best > 0 }
    }

    /**
     * The amplitudes of its harmonics up to [SCORE_HZ], less [GAP_PENALTY] of the loudest for each missing
     * one up to the 6th. The same band for every candidate (above 75 Hz), or one an octave or a twelfth up
     * would count partials further up the spectrum than the true one does, and win while a pluck is bright.
     */
    private fun score(peaks: List<Peak>, f0: Double, binHz: Double, aMax: Double): Double {
        val hMax = (SCORE_HZ / f0).toInt().coerceIn(1, MAX_HARMONIC)
        val hit = BooleanArray(hMax + 1)
        var sum = 0.0
        var highest = 0
        for (h in 1..hMax) {
            val target = h * f0
            // 2 % a harmonic for a stiff string's sharp upper partials, but never so wide that a low candidate
            // "matches" whatever lies near its closely spaced harmonics.
            val tolerance = minOf(0.2 * f0, maxOf(1.5 * binHz, 0.02 * target))
            var match: Peak? = null
            for (p in peaks) if (abs(p.hz - target) <= tolerance && (match == null || p.amp > match.amp)) match = p
            if (match == null) continue
            sum += match.amp
            hit[h] = true
            highest = h
        }
        for (h in 1..minOf(6, highest)) if (!hit[h]) sum -= GAP_PENALTY * aMax
        return sum
    }

    /**
     * The stiff string's f0 and B from its partials, refitted five times, each time
     * taking for each harmonic the peak nearest where the last fit puts it; fitted
     * afresh from k times as high if it was a whole number k of times too low.
     */
    private fun fit(peaks: List<Peak>, start: Double, binHz: Double, top: Double, recheck: Boolean = true): Pitch {
        var f0 = start
        var b = 0.0
        val matched = arrayOfNulls<Peak>(MAX_HARMONIC + 1)
        var limit = 10
        repeat(5) { iteration ->
            matched.fill(null)
            for (h in 1..limit) {
                val target = h * f0 * sqrt(1 + b * h * h)
                if (target > top) break
                val tolerance = minOf(0.4 * f0, maxOf(1.5 * binHz, (if (iteration == 0) 0.02 else 0.008) * target))
                var nearest: Peak? = null
                for (p in peaks) if (abs(p.hz - target) <= tolerance && (nearest == null || abs(p.hz - target) < abs(nearest.hz - target))) nearest = p
                matched[h] = nearest
            }
            val line = line(matched, limit)
            if (line != null) {
                f0 = line.first
                b = line.second
            } else {
                // Too few partials for a line: their f_h / h, the low ones (least sharpened) weighted most.
                var w = 0.0
                var wf = 0.0
                for (h in 1..limit) matched[h]?.let {
                    w += it.amp / (h * h)
                    wf += it.amp / (h * h) * it.hz / h
                }
                if (w > 0) f0 = wf / w
                b = 0.0
            }
            limit = MAX_HARMONIC
        }
        // A fundamental a whole number k of times too low has every true partial as one of its kth, and
        // the harmonics in between filled by whatever lies near them: the body's resonance, an open string
        // ringing along, rumble. When the partials in between are few and weak, the note is k times higher.
        if (recheck) for (k in 6 downTo 2) {
            var on = 0
            var off = 0
            var onAmp = 0.0
            var offAmp = 0.0
            for (h in 1..MAX_HARMONIC) {
                val p = matched[h] ?: continue
                if (h % k == 0) {
                    on++
                    onAmp += p.amp
                } else {
                    off++
                    offAmp += p.amp
                }
            }
            if (on >= 2 && 2 * off < on && offAmp < SUBHARMONIC_SHARE * (onAmp + offAmp)) {
                return fit(peaks, f0 * k, binHz, top, recheck = false)
            }
        }
        val partials = matched.count { it != null }
        return Pitch(f0, if (partials >= 5) b else 0.0, partials)
    }

    /**
     * f0 and B by amplitude-weighted least squares on (f_h / h)² = f0² + f0²·B·h², a
     * straight line in h²; then while a partial is more than [RESIDUAL_CENTS] off the
     * line, the worst is dropped (from [matched] too) and the line refitted. Null
     * with fewer than four partials.
     */
    private fun line(matched: Array<Peak?>, limit: Int): Pair<Double, Double>? {
        var result: Pair<Double, Double>? = null
        while (true) {
            var sw = 0.0
            var sx = 0.0
            var sy = 0.0
            var sxx = 0.0
            var sxy = 0.0
            var n = 0
            for (h in 1..limit) {
                val p = matched[h] ?: continue
                val x = (h * h).toDouble()
                val y = (p.hz / h).pow(2)
                sw += p.amp
                sx += p.amp * x
                sy += p.amp * y
                sxx += p.amp * x * x
                sxy += p.amp * x * y
                n++
            }
            val den = sw * sxx - sx * sx
            if (n < 4 || den <= 0) return result
            val slope = (sw * sxy - sx * sy) / den
            val intercept = (sy - slope * sx) / sw
            if (intercept <= 0) return result
            val b = (slope / intercept).coerceIn(0.0, MAX_B)
            val f0 = sqrt(intercept)
            result = f0 to b
            var worst = -1
            var worstCents = RESIDUAL_CENTS
            for (h in 1..limit) {
                val p = matched[h] ?: continue
                val off = abs(cents(p.hz, h * f0 * sqrt(1 + b * h * h)))
                if (off > worstCents) {
                    worstCents = off
                    worst = h
                }
            }
            if (worst < 0 || n == 4) return result
            matched[worst] = null
        }
    }

    companion object {
        /** 186 ms at 44.1 kHz: a guitar's low E has its harmonics 15 bins apart. */
        const val FRAME = 8192
        /** 372 ms, for instruments with a string under [LOW_HZ]: cello, double bass, bass, 7-string, drop C. */
        const val LOW_FRAME = 16384
        const val LOW_HZ = 70.0
        const val MIN_HZ = 25.0
        const val MAX_HZ = 4500.0
        /** Quieter than this the strongest peak isn't a note (a faint hum at −100 dBFS read as F♯7 without it). */
        const val GATE_DBFS = -80.0
        const val OVER_FLOOR_DB = 30.0
        const val PEAK_RANGE_DB = 60.0
        const val MAX_PEAKS = 120
        const val SCORED_PEAKS = 30
        const val CANDIDATE_PEAKS = 8
        const val LOWEST_PEAKS = 3
        /** Candidates are scored on their harmonics up to here, [MAX_HARMONIC] at most. */
        const val SCORE_HZ = 3000.0
        const val GAP_PENALTY = 0.3
        const val MAX_HARMONIC = 40
        const val MAX_B = 0.005
        /** A partial further than this off the stiff-string line isn't one of the string's. */
        const val RESIDUAL_CENTS = 5.0
        /** Under this share of the partials' amplitude between every kth, a fundamental k times higher. */
        const val SUBHARMONIC_SHARE = 0.25
        /** A frame's second half this much louder than its first: a note only starting, not read yet. */
        const val ONSET_DB = 10.0

        /** The frame for an instrument whose lowest string is at [lowestHz]. */
        fun frameFor(lowestHz: Double) = if (lowestHz < LOW_HZ) LOW_FRAME else FRAME
    }
}

/**
 * Microphone samples in, a steady frequency out, for an instrument whose lowest
 * string is at [lowestHz]. The signal is high-passed below the lowest note
 * (rumble, handling noise, DC), and [PitchDetector] run every [HOP] samples
 * (about 21 times a second at 44.1 kHz) on the latest frame, a longer one for
 * the low instruments, looking no lower than an octave under the lowest string
 * (where two strings ringing together would have a common "fundamental").
 * A reading far from the recent ones is an outlier, unless a few in a row agree,
 * which means a new note (more if it's an octave or a fifth away, the usual
 * detection slips), or it's the first since the detector saw a pluck start; the
 * frequency shown is the median of the last few, and goes blank after a moment
 * of silence.
 */
class PitchTracker(private val sampleRate: Int, lowestHz: Double = E2_HZ) {
    private val detector = PitchDetector(PitchDetector.frameFor(lowestHz))
    private val minHz = maxOf(PitchDetector.MIN_HZ, lowestHz / 2)
    private val highPass = Biquad.highPass(HIGH_PASS_HZ, sampleRate)
    private val ring = FloatArray(detector.span)
    private val latest = FloatArray(detector.span)
    private var write = 0
    private var filled = 0
    private var sinceLast = 0
    private val recent = ArrayDeque<Double>()
    private val outliers = ArrayList<Double>()
    private var misses = 0
    /** A note was just plucked: its first reading replaces the last note's, with no need to agree. */
    private var plucked = false

    /** The steadied frequency, or null when nothing clear has been heard lately. */
    var hz: Double? = null
        private set

    /** Adds samples (−1..1); returns true if [hz] changed. */
    fun feed(block: FloatArray, count: Int = block.size): Boolean {
        var changed = false
        for (i in 0 until count) {
            ring[write] = highPass(block[i])
            write = (write + 1) % ring.size
            if (filled < ring.size) filled++
            if (++sinceLast >= HOP && filled == ring.size) {
                sinceLast = 0
                // Oldest first.
                ring.copyInto(latest, 0, write, ring.size)
                ring.copyInto(latest, ring.size - write, 0, write)
                changed = analyse() || changed
            }
        }
        return changed
    }

    private fun analyse(): Boolean {
        val before = hz
        val pitch = detector.detect(latest, sampleRate, minHz = minHz)
        if (detector.onset) plucked = true
        if (pitch == null) {
            if (++misses >= SILENCE_FRAMES) {
                recent.clear()
                outliers.clear()
                hz = null
            }
            return hz != before
        }
        misses = 0
        if (plucked) {
            plucked = false
            recent.clear()
            outliers.clear()
        }
        val median = recent.sorted().getOrNull(recent.size / 2)
        if (median != null && abs(cents(pitch.hz, median)) > OUTLIER_CENTS) {
            // Off from the recent readings: noise, or a new note if it keeps happening.
            // Only outliers that agree with each other add up to one.
            if (outliers.isNotEmpty() && abs(cents(pitch.hz, outliers.last())) > OUTLIER_CENTS) outliers.clear()
            outliers += pitch.hz
            val slip = listOf(2.0, 0.5, 3.0, 1 / 3.0).any { abs(cents(pitch.hz, median * it)) < OUTLIER_CENTS }
            if (outliers.size < if (slip) SLIP_FRAMES else NEW_NOTE_FRAMES) return false
            recent.clear()
            recent.addAll(outliers)
            outliers.clear()
        } else {
            outliers.clear()
            recent.addLast(pitch.hz)
            while (recent.size > MEDIAN_OF) recent.removeFirst()
        }
        hz = recent.sorted()[recent.size / 2]
        return hz != before
    }

    companion object {
        /** About 46 ms at 44.1 kHz. */
        const val HOP = 2048
        const val OUTLIER_CENTS = 50.0
        const val NEW_NOTE_FRAMES = 3
        /** About 0.25 s: an octave or fifth away has to be meant, not a harmonic winning a frame or two. */
        const val SLIP_FRAMES = 5
        /** Below the lowest string of any preset (a 5-string bass's B0 is 30.9 Hz). */
        const val HIGH_PASS_HZ = 25.0
        const val MEDIAN_OF = 5
        /** About 0.4 s of nothing clear at 44.1 kHz. */
        const val SILENCE_FRAMES = 9
        const val E2_HZ = 82.40689
    }
}

fun cents(hz: Double, reference: Double) = 1200 * ln(hz / reference) / ln(2.0)

/** A second-order IIR filter, one sample at a time (coefficients from the RBJ Audio EQ Cookbook). */
class Biquad(private val b0: Double, private val b1: Double, private val b2: Double, private val a1: Double, private val a2: Double) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    operator fun invoke(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x.toDouble()
        y2 = y1
        y1 = y
        return y.toFloat()
    }

    companion object {
        /** Butterworth (Q = 1/√2) high-pass at [hz]. */
        fun highPass(hz: Double, sampleRate: Int): Biquad {
            val w = 2 * kotlin.math.PI * hz / sampleRate
            val alpha = kotlin.math.sin(w) / (2 * sqrt(0.5))
            val cos = kotlin.math.cos(w)
            val a0 = 1 + alpha
            return Biquad((1 + cos) / 2 / a0, -(1 + cos) / a0, (1 + cos) / 2 / a0, -2 * cos / a0, (1 - alpha) / a0)
        }
    }
}

/**
 * What the tuner shows for a pitch: the nearest note (C♯3) and how many cents
 * it's off, and the string being tuned with how many cents it's off its target.
 */
data class TunerReading(val hz: Double, val note: String, val noteCents: Double, val string: Int, val stringCents: Double)

/**
 * The reading for [hz] in [tuning], with A4 at [a4] Hz. The string is [locked] if one is picked,
 * else the nearest; but a [previous] string is kept until another is nearer by
 * a semitone, so the target doesn't flicker on a note between two strings.
 */
fun tunerReading(hz: Double, tuning: Tuning, locked: Int? = null, previous: Int? = null, a4: Double = 440.0): TunerReading {
    val midi = 69 + 12 * ln(hz / a4) / ln(2.0)
    val nearest = midi.roundToInt()
    // Sharps, as tuners name notes.
    val name = Note.spellings(nearest).first().withOctave(nearest)
    fun off(s: Int) = abs(midi - tuning.midi[s])
    val closest = tuning.midi.indices.minBy(::off)
    val string = locked ?: previous?.takeIf { it in tuning.midi.indices && off(it) <= off(closest) + 1 } ?: closest
    return TunerReading(hz, name, (midi - nearest) * 100, string, (midi - tuning.midi[string]) * 100)
}

/**
 * Instruments the tuner tunes besides whatever's on the neck: the bowed strings,
 * in fifths (the double bass in fourths). They're for the tuner only, not neck views.
 */
object TunerInstruments {
    val all: List<Tuning> = listOf(
        Tuning.parse("Violin (GDAE)", "G3 D4 A4 E5"),
        Tuning.parse("Cello (CGDA)", "C2 G2 D3 A3"),
        Tuning.parse("Double bass (EADG)", "E1 A1 D2 G2"),
    )
}

/** A string's open note with its octave, spelled as the tuning names it (E2, E♭4). */
fun Tuning.openNote(string: Int): String =
    runCatching { Note.parse(stringNames[string]).withOctave(midi[string]) }.getOrDefault(stringNames[string])

/**
 * Which strings are in tune: one counts once it's held within [IN_TUNE_CENTS]
 * for [HOLD_SECONDS], and stays ticked until it's heard off again.
 */
class TunedStrings {
    private val tuned = HashSet<Int>()
    private var holding = -1
    private var since = 0.0

    val strings: Set<Int> get() = tuned

    /** Updates from a reading at [seconds]; returns true if the set changed. */
    fun update(reading: TunerReading?, seconds: Double): Boolean {
        if (reading == null) {
            holding = -1
            return false
        }
        val s = reading.string
        if (abs(reading.stringCents) > IN_TUNE_CENTS) {
            holding = -1
            // Clearly off again (not just a wobble at the edge): untick it.
            return abs(reading.stringCents) > 2 * IN_TUNE_CENTS && tuned.remove(s)
        }
        if (holding != s) {
            holding = s
            since = seconds
        }
        return seconds - since >= HOLD_SECONDS && tuned.add(s)
    }

    fun clear() {
        tuned.clear()
        holding = -1
    }

    companion object {
        const val IN_TUNE_CENTS = 5.0
        const val HOLD_SECONDS = 0.6
    }
}
