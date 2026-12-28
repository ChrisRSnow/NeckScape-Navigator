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
 * A pitch heard by [PitchDetector]: the string's first partial in Hz (its pitch as
 * heard), its inharmonicity B (how far stiffness sharpens the upper partials; 0 when
 * too few were heard to say) and how many partials were matched.
 */
data class Pitch(val hz: Double, val inharmonicity: Double = 0.0, val partials: Int = 1)

/**
 * Pitch from the harmonic series in the spectrum, not from the waveform's period:
 *
 * - A Hann-windowed FFT of [frame] samples, in dBFS (a full-scale sine is 0 dB).
 *   Peaks are the local maxima well above the noise floor around them (a phone
 *   hears the room's rumble far above the hiss higher up), each placed between
 *   bins by a parabola, then exactly by how far its phase turned since a second
 *   frame [hop] samples earlier (a phase vocoder: well under a hundredth of a
 *   hertz on a steady tone, where a bin is 5.4 Hz wide). Peaks under the lowest
 *   note asked for aren't its partials, and are left out.
 * - The fundamental is the candidate (each strong peak ÷ 1–4, and the spacing of
 *   two of them) whose harmonics best explain the strongest peaks, less a penalty
 *   for each gap below its highest match: an octave up explains only the even
 *   harmonics, an octave down leaves the odd ones empty. Every candidate is scored
 *   over the same band. A weak or missing fundamental, as a phone's microphone
 *   hears a low E, a cello's C or a bass string, doesn't matter, nor a pluck's
 *   first moments, when the upper partials are all there is.
 * - Strings are stiff: their partials run sharp, f_h = h·f0·√(1 + B·h²). Fitting
 *   f0 and B to up to [MAX_HARMONIC] partials gives the first partial exactly,
 *   f0·√(1 + B), the pitch heard and the one other tuners show (f0 itself, which
 *   nothing sounds at, is a few cents under it on a stiff fretted note), where the
 *   period (or an average of the partials) reads a bright low string several
 *   cents sharp until its upper partials die away. Each harmonic takes
 *   the peak nearest its prediction, so phantom partials aren't picked, and one
 *   that won't fit the rest is dropped: a phone hears the room's rumble down
 *   where a low string's fundamental is.
 * - Nothing is reported unless the strongest peak stands [OVER_FLOOR_DB] (the tuner's
 *   sensitivity, which can be changed) over the floor around it and reaches [GATE_DBFS]: a
 *   microphone with no automatic gain is quiet, so the gate follows the room rather than a
 *   fixed loudness.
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

    /** A peak in the spectrum: its frequency, and its level in dBFS. */
    class Peak(val hz: Double, val db: Double) {
        internal val amp = 10.0.pow(db / 20)
    }

    /** Whether the last [detect] found a note only just starting (and so gave no pitch yet). */
    var onset = false
        private set

    /**
     * How far the last [detect]'s loudest peak stood over the noise around it, in dB: what its
     * `overFloorDb` is compared with. NaN when it had no peak, or saw a note only just starting.
     */
    var marginDb = Double.NaN
        private set

    /**
     * The peaks the last [detect] found, loudest first, before any room tones were left out: what
     * [RoomTones] learns from. Empty when it saw a note only just starting.
     */
    var heardPeaks: List<Peak> = emptyList()
        private set

    /**
     * The noise floor around each bin in the last [detect]'s frame, in dBFS: what [PitchTracker]
     * learns the room's own floor from. Null when it saw a note only just starting.
     */
    val floor: DoubleArray? get() = if (floorValid) local else null
    private var floorValid = false

    /**
     * The microphone's measured response, corrected for in every frame's levels before anything is read
     * from them; null for none. May be changed from any thread: the next [detect] uses it.
     */
    @Volatile var micResponse: MicResponse? = null
    /** The correction per bin the last [detect] applied, dB (null for none), and what it was made from. */
    private var correction: DoubleArray? = null
    private var correctionFrom: MicResponse? = null
    private var correctionRate = 0

    /** The correction, dB, the last [detect] added at bin [k]: 0 without a [micResponse]. */
    internal fun correctionDb(k: Int): Double = correction?.getOrNull(k) ?: 0.0

    /** Whether the last pitch read was short of the sensitivity, read through [SERIES_RELIEF_DB]. */
    var relieved = false
        private set

    /**
     * The pitch at the end of [samples] (−1..1, at least [span] of them), between
     * [minHz] and [maxHz], or null if nothing stands [overFloorDb] over the noise. [stiffness]
     * is the string's B if already known, for a frame with too few partials to fit it. Peaks at
     * one of the [roomTones] are left out, unless [ROOM_TONE_DB] louder than it: a partial there.
     * Given the room's own [roomFloor] (as [floor] gives it), a weaker note may be read: see [SERIES_RELIEF_DB].
     * A frame known to have a pluck only just [starting] in it isn't read: see [onset].
     */
    fun detect(
        samples: FloatArray, sampleRate: Int, minHz: Double = MIN_HZ, maxHz: Double = MAX_HZ,
        gateDbfs: Double = GATE_DBFS, stiffness: Double = 0.0, overFloorDb: Double = OVER_FLOOR_DB,
        roomTones: List<Peak> = emptyList(), roomFloor: DoubleArray? = null, starting: Boolean = false,
    ): Pitch? {
        require(samples.size >= span) { "need $span samples, had ${samples.size}" }
        marginDb = Double.NaN
        heardPeaks = emptyList()
        terms = null
        floorValid = false
        relieved = false
        onset = starting || starting(samples)
        if (onset) return null
        for (i in 0 until frame) {
            re[i] = samples[samples.size - frame + i] * window[i]
            earlierRe[i] = samples[samples.size - span + i] * window[i]
        }
        fftOfTwo(re, im, earlierRe, earlierIm)
        val binHz = sampleRate.toDouble() / frame
        val top = minOf(16_000.0, sampleRate * 0.48)
        val kMin = maxOf(2, ceil(MIN_HZ / binHz).toInt())
        val kMax = minOf(frame / 2 - 3, (top / binHz).toInt())
        val response = micResponse
        if (response !== correctionFrom || sampleRate != correctionRate) {
            correction = response?.perBin(frame, sampleRate)
            correctionFrom = response
            correctionRate = sampleRate
        }
        val c = correction
        for (k in kMin - 2..kMax + 2) db[k] = 10 * log10(re[k] * re[k] + im[k] * im[k] + 1e-30) - fullScale + (c?.get(k) ?: 0.0)

        val floor = noiseFloor(kMin, kMax)
        localFloor(kMin, kMax, floor)
        floorValid = true
        // Under the lowest note (less a semitone) a peak is rumble, hum or handling noise: left in, its
        // spacing to the partials makes candidates, and it fills a wrong fundamental's harmonics.
        heardPeaks = peaks(kMin, kMax, binHz).filter { it.hz >= minHz * LOW_MARGIN }
        val t = Terms(binHz, top, minHz, maxHz, gateDbfs, stiffness, overFloorDb, roomTones, roomFloor)
        terms = t
        return read(t, roomTones) { marginDb = it }
    }

    /** What the last [detect] was asked for, to read its frame again [without] some of its peaks. */
    private class Terms(
        val binHz: Double, val top: Double, val minHz: Double, val maxHz: Double, val gateDbfs: Double, val stiffness: Double,
        val overFloorDb: Double, val roomTones: List<Peak>, val roomFloor: DoubleArray?,
    )
    private var terms: Terms? = null

    /**
     * The last [detect]'s frame read again on the same terms, with the peaks at one of the [others] left out as the
     * room's tones are (unless [ROOM_TONE_DB] louder now): what else sounds in it. Null if it had nothing to read.
     */
    fun without(others: List<Peak>): Pitch? = terms?.let { t -> read(t, t.roomTones + others) {} }

    /** The pitch of [heardPeaks] less those at one of the [others], or null; [margin] is told how far the loudest stands over the noise. */
    private inline fun read(t: Terms, others: List<Peak>, margin: (Double) -> Unit): Pitch? {
        val binHz = t.binHz
        val peaks = if (others.isEmpty()) heardPeaks else heardPeaks.filterNot { p ->
            others.any { abs(p.hz - it.hz) <= ROOM_TONE_BINS * binHz && p.db < it.db + ROOM_TONE_DB }
        }
        relieved = false
        val loudest = peaks.firstOrNull() ?: return null
        // Against the floor around it, not the whole spectrum's median: that also holds back a frame a pluck
        // has only just filled, its partials smeared into the bins beside them, which read was often wrong.
        val at = (loudest.hz / binHz).roundToInt()
        val over = loudest.db - local[at]
        margin(over)
        if (loudest.db < t.gateDbfs) return null
        // Short of the sensitivity, a peak is still read if the floor around it is the room's own (the room
        // is loud there, not the note's partials smeared over the bins beside them: the frame a pluck has
        // only just filled), as long as it's a clear harmonic series. Weak low notes through a small
        // speaker, their fundamental only just over a phone's room rumble, read this way.
        val weak = over < t.overFloorDb
        if (weak && (t.roomFloor == null || over < t.overFloorDb - SERIES_RELIEF_DB || local[at] > t.roomFloor[at] + ROOM_FLOOR_DB)) return null
        val start = fundamental(peaks, binHz, t.minHz, t.maxHz) ?: return null
        return fit(peaks, start, binHz, t.top, t.stiffness).takeIf { it.hz in t.minHz..t.maxHz && (!weak || it.partials >= SERIES_PARTIALS) }
            ?.also { relieved = weak }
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

    /** The noise floor at each bin, from [localFloor]. */
    private val local = DoubleArray(frame / 2 + 1)

    /**
     * The noise floor around each bin, into [local]: the spectrum in bands a third of an octave wide
     * (at least [FLOOR_BAND_BINS]), each band's level its [FLOOR_PERCENTILE] plus [FLOOR_OFFSET_DB]
     * (about where the median of noise alone would be, but not raised by a band full of partials),
     * a straight line between the bands' middles, and never under the whole spectrum's median, [overall].
     * Against the one median, a phone's room rumble, 30 dB over the hiss above it, was full of "partials".
     */
    private fun localFloor(kMin: Int, kMax: Int, overall: Double) {
        val edges = ArrayList<Int>()
        var k = kMin.toDouble()
        while (k < kMax) {
            edges += k.toInt()
            k = maxOf(k + FLOOR_BAND_BINS, k * FLOOR_BAND_RATIO)
        }
        edges += kMax + 1
        val bands = edges.size - 1
        val middles = DoubleArray(bands) { (edges[it] + edges[it + 1] - 1) / 2.0 }
        val levels = DoubleArray(bands) { i ->
            val band = DoubleArray(edges[i + 1] - edges[i]) { db[edges[i] + it] }
            band.sort()
            band[(band.size * FLOOR_PERCENTILE).toInt()] + FLOOR_OFFSET_DB
        }
        var i = 0  // the first band whose middle isn't below bin j
        for (j in kMin - 2..kMax + 2) {
            while (i < bands && middles[i] < j) i++
            val level = when (i) {
                0 -> levels[0]
                bands -> levels[bands - 1]
                else -> levels[i - 1] + (levels[i] - levels[i - 1]) * (j - middles[i - 1]) / (middles[i] - middles[i - 1])
            }
            local[j] = maxOf(overall, level)
        }
    }

    /** The median level: most bins hold only noise. */
    private fun noiseFloor(kMin: Int, kMax: Int): Double {
        val stride = maxOf(1, (kMax - kMin) / 4096)
        val levels = DoubleArray((kMax - kMin) / stride + 1) { db[kMin + it * stride] }
        levels.sort()
        return levels[levels.size / 2]
    }

    /** How far the last frame's spectrum near [hz] stands over the noise around it, dB: 0 where nothing does, or the frame wasn't read. */
    fun overFloor(hz: Double): Double {
        val t = terms ?: return 0.0
        val k = (hz / t.binHz).roundToInt()
        if (k < 1 || hz > t.top) return 0.0
        return maxOf(0.0, maxOf(db[k - 1], db[k], db[k + 1]) - local[k])
    }

    /** Local maxima over the [local] floor, loudest first, at most [MAX_PEAKS] and none [PEAK_RANGE_DB] under the loudest. */
    private fun peaks(kMin: Int, kMax: Int, binHz: Double): List<Peak> {
        val found = ArrayList<Peak>()
        for (k in kMin..kMax) {
            val y = db[k]
            if (y <= local[k] + 10 || y <= db[k - 1] || y < db[k + 1] || y < db[k - 2] || y < db[k + 2]) continue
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
     * afresh from k times as high if it was a whole number k of times too low. With
     * too few partials to fit B, the [stiffness] already known is taken. The first
     * time it also climbs the series, each harmonic predicted from the partials found
     * below it ([climb]), and keeps that if it explains [CLIMB_MORE] more partials: a
     * very stiff string's, such as a mandolin's fretted at the 12th, run so sharp that
     * predicted from f0 alone all but the lowest few are missed (or one lands where a
     * higher harmonic would be), B is never fitted, and the reading is several cents
     * sharp. Only then: taking the climb on every note, a guess at B from two partials
     * sometimes ran away with the reading.
     */
    private fun fit(peaks: List<Peak>, start: Double, binHz: Double, top: Double, stiffness: Double, recheck: Boolean = true): Pitch {
        var f0 = start
        var b = 0.0
        val matched = arrayOfNulls<Peak>(MAX_HARMONIC + 1)
        var limit = 10
        repeat(5) { iteration ->
            fun match(climbing: Boolean) {
                matched.fill(null)
                var predictF0 = f0
                var predictB = if (climbing) 0.0 else b
                var found = 0
                for (h in 1..limit) {
                    val target = h * predictF0 * sqrt(1 + predictB * h * h)
                    if (target > top) break
                    val share = if (climbing) CLIMB_TOLERANCE else if (iteration == 0) 0.02 else 0.008
                    val tolerance = minOf(0.4 * f0, maxOf(1.5 * binHz, share * target))
                    var nearest: Peak? = null
                    for (p in peaks) if (abs(p.hz - target) <= tolerance && (nearest == null || abs(p.hz - target) < abs(nearest.hz - target))) nearest = p
                    matched[h] = nearest
                    if (!climbing || nearest == null) continue
                    // The first partial found places f0, with the stiffness already known if any (the start, from
                    // f0's harmonics alone, can be a few % sharp of a stiff string's); two or more, f0 and B.
                    if (++found == 1) {
                        predictF0 = nearest.hz / (h * sqrt(1 + stiffness * h * h))
                        predictB = stiffness
                    } else climb(matched, h)?.let {
                        predictF0 = it.first
                        predictB = it.second
                    }
                }
            }
            match(climbing = false)
            var line = line(matched, limit)
            if (iteration == 0) {
                val plain = matched.copyOf()
                val found = plain.count { it != null }
                match(climbing = true)
                val climbed = line(matched, limit)
                if (climbed != null && matched.count { it != null } >= found + CLIMB_MORE) line = climbed else plain.copyInto(matched)
            }
            if (line != null) {
                f0 = line.first
                b = line.second
            } else {
                // Too few partials for a line: their f_h / h, the low ones (least sharpened) weighted most,
                // unsharpened by the string's stiffness if known (a phone hearing a bass string without its
                // fundamental, from its 2nd to 4th partials, would read it several cents sharp).
                var w = 0.0
                var wf = 0.0
                for (h in 1..limit) matched[h]?.let {
                    w += it.amp / (h * h)
                    wf += it.amp / (h * h) * it.hz / (h * sqrt(1 + stiffness * h * h))
                }
                if (w > 0) f0 = wf / w
                b = stiffness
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
                return fit(peaks, f0 * k, binHz, top, stiffness, recheck = false)
            }
        }
        val partials = matched.count { it != null }
        return Pitch(f0 * sqrt(1 + b), if (partials >= 5) b else 0.0, partials)
    }

    /** f0 and B from the partials found up to harmonic [upTo], as [line] fits them but from two, none dropped. */
    private fun climb(matched: Array<Peak?>, upTo: Int): Pair<Double, Double>? {
        var sw = 0.0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        var n = 0
        for (h in 1..upTo) {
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
        if (n < 2 || den <= 0) return null
        val slope = (sw * sxy - sx * sy) / den
        val intercept = (sy - slope * sx) / sw
        if (intercept <= 0) return null
        return sqrt(intercept) to (slope / intercept).coerceIn(0.0, MAX_B)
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
        /** The default sensitivity: how far the loudest peak must stand over the noise around it, dB. */
        const val OVER_FLOOR_DB = 30.0
        /**
         * How far short of the sensitivity a peak may be and still be read, where the floor around it
         * is no more than [ROOM_FLOOR_DB] over the room's own and the fit finds [SERIES_PARTIALS] partials.
         * On the corpus: quiet phone blanks 5.3 → 4.9 %, wrong readings much as before; a low E through a
         * laptop's speakers read twice as often. Any frame (not only a plucked note's) let 7 % of studio
         * notes' first readings go wrong, mostly a room's hum or a last note's tail read before the pluck.
         */
        const val SERIES_RELIEF_DB = 10.0
        const val SERIES_PARTIALS = 6
        const val ROOM_FLOOR_DB = 6.0
        const val PEAK_RANGE_DB = 60.0
        const val MAX_PEAKS = 120
        const val SCORED_PEAKS = 30
        const val CANDIDATE_PEAKS = 8
        const val LOWEST_PEAKS = 3
        /** Candidates are scored on their harmonics up to here, [MAX_HARMONIC] at most. */
        const val SCORE_HZ = 3000.0
        const val GAP_PENALTY = 0.3
        const val MAX_HARMONIC = 40
        const val MAX_B = 0.01
        /** How many more partials climbing the series must explain to be taken, and how near each must be: see [fit]. */
        const val CLIMB_MORE = 2
        const val CLIMB_TOLERANCE = 0.03
        /** A partial further than this off the stiff-string line isn't one of the string's. */
        const val RESIDUAL_CENTS = 5.0
        /** Under this share of the partials' amplitude between every kth, a fundamental k times higher. */
        const val SUBHARMONIC_SHARE = 0.25
        /** A frame's second half this much louder than its first: a note only starting, not read yet. */
        const val ONSET_DB = 10.0

        /** The frame for an instrument whose lowest string is at [lowestHz]. */
        fun frameFor(lowestHz: Double) = if (lowestHz < LOW_HZ) LOW_FRAME else FRAME

        /** A semitone: peaks further than this under the lowest note looked for are left out. */
        const val LOW_MARGIN = 0.94
        /** [localFloor]'s bands: a third of an octave, and at least this many bins. */
        const val FLOOR_BAND_BINS = 24
        val FLOOR_BAND_RATIO = 2.0.pow(1.0 / 3)
        const val FLOOR_PERCENTILE = 0.2
        const val FLOOR_OFFSET_DB = 4.5
        /** A peak this close to a room tone (in bins) is the tone, unless [ROOM_TONE_DB] louder. */
        const val ROOM_TONE_BINS = 0.75
        const val ROOM_TONE_DB = 6.0
    }
}

/**
 * The room's steady tones: mains hum, a fan, a fridge, a light's buzz. A peak is one once it has
 * held its pitch (within half a bin) and its level (within [STEADY_DB]) through [LEARN_FRAMES]
 * analyses of nothing but the room, heard in most of them. A string dying away isn't one: its
 * level falls. Tones are kept through notes (nothing is learned while one sounds), and dropped
 * once missing from the room for about half a second.
 */
class RoomTones {
    private class Track(var hz: Double, var db: Double) {
        /** Analyses it was heard in, less [MISS] for each it wasn't, up to [MOST]. */
        var count = 1
        /** Its level over its first few analyses, and how many of them. */
        var first = db
        var heard = 1
    }

    private val tracks = ArrayList<Track>()

    /** The tones learned so far, at their pitch and usual level. */
    var tones: List<PitchDetector.Peak> = emptyList()
        private set

    /** Learns from one analysis of the room alone: its [peaks], from a frame whose bins are [binHz] wide. */
    fun hear(peaks: List<PitchDetector.Peak>, binHz: Double) {
        val matched = BooleanArray(tracks.size)
        val fresh = ArrayList<Track>()
        for (p in peaks) {
            var best = -1
            var bestApart = TRACK_BINS * binHz
            for (i in tracks.indices) {
                val apart = abs(tracks[i].hz - p.hz)
                if (!matched[i] && apart <= bestApart) {
                    best = i
                    bestApart = apart
                }
            }
            if (best < 0) {
                if (tracks.size + fresh.size < MAX_TRACKS) fresh += Track(p.hz, p.db)
                continue
            }
            matched[best] = true
            val t = tracks[best]
            t.hz += (p.hz - t.hz) * FOLLOW
            t.db += (p.db - t.db) * FOLLOW
            if (t.heard < FIRST) t.first += (p.db - t.first) / ++t.heard
            t.count = minOf(MOST, t.count + 1)
            // Rising or falling: not steady, so start again from here.
            if (abs(t.db - t.first) > STEADY_DB) {
                t.first = t.db
                t.heard = 1
                t.count = 1
            }
        }
        for (i in tracks.indices.reversed()) if (!matched[i]) {
            tracks[i].count -= MISS
            if (tracks[i].count < 0) tracks.removeAt(i)
        }
        tracks += fresh
        tones = tracks.filter { it.count >= LEARN_FRAMES }.map { PitchDetector.Peak(it.hz, it.db) }
    }

    companion object {
        /** About a second of the room at 44.1 kHz, each analysis 46 ms apart. */
        const val LEARN_FRAMES = 20
        const val MOST = 60
        /** So a tone must be heard in over three analyses in four to count. */
        const val MISS = 3
        const val TRACK_BINS = 0.5
        const val STEADY_DB = 3.0
        const val FOLLOW = 0.2
        const val FIRST = 4
        const val MAX_TRACKS = 200
    }
}

/**
 * Whether a pluck starts in the latest [size] samples, from how much of the spectrum jumped: of the bins
 * from [LOW_HZ] to [HIGH_HZ] above [FLOOR_DBFS] (each summed with its neighbours, for steadiness), the share
 * whose power rose more than [RISE_DB] over the louder of the two hops before. A pick's attack is broadband
 * and lifts most of them, even over a string still ringing, as when re-plucking while tuning; a string's own
 * partials dying away or turned by a peg lift a few, and rumble under [LOW_HZ] none.
 *
 * [PitchDetector]'s own test, a frame's second half much louder than its first, misses most plucks over a string
 * still sounding: on the corpus as a phone hears it, four in five of those half a second after the last. With this
 * too, one in six goes unnoticed, and a note is shown about 40 ms sooner. Asking for 9 dB in 35 % of the bins missed
 * twice as many, and neither made a single note's readings any worse.
 *
 * The idea is the "broadband energy rise" onset function of Queen Mary's QM DSP library, written afresh.
 */
class PluckRise(sampleRate: Int, private val size: Int = PitchTracker.HOP) {
    private val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / size) }
    /** Scales a bin's power so a full-scale sine's reads 1. */
    private val scale = (window.sum() / 2).let { 1.0 / (it * it) }
    private val kLow = maxOf(1, ceil(LOW_HZ * size / sampleRate).toInt())
    private val kHigh = minOf(size / 2 - 2, (HIGH_HZ * size / sampleRate).toInt())
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)
    private val power = DoubleArray(size / 2 + 1)
    private var now = DoubleArray(kHigh - kLow + 1)
    private var last = DoubleArray(kHigh - kLow + 1)
    private var before = DoubleArray(kHigh - kLow + 1)
    private var hops = 0
    private val floor = 10.0.pow(FLOOR_DBFS / 10)
    private val factor = 10.0.pow(RISE_DB / 10)

    /** Takes the [size] samples from [from]; returns whether a pluck starts in them. */
    fun hop(samples: FloatArray, from: Int): Boolean {
        for (i in 0 until size) {
            re[i] = samples[from + i] * window[i]
            im[i] = 0.0
        }
        fft(re, im)
        for (k in kLow - 1..kHigh + 1) power[k] = (re[k] * re[k] + im[k] * im[k]) * scale
        val oldest = before
        before = last
        last = now
        now = oldest
        for (k in kLow..kHigh) now[k - kLow] = power[k - 1] + power[k] + power[k + 1]
        if (++hops < 3) return false
        var live = 0
        var risen = 0
        for (j in now.indices) {
            if (now[j] <= floor) continue
            live++
            if (now[j] > maxOf(last[j], before[j]) * factor) risen++
        }
        return risen > SHARE * live
    }

    companion object {
        const val LOW_HZ = 150.0
        const val HIGH_HZ = 8000.0
        /** Three bins' power summed: under this (dB, a full-scale sine's bin is 0), a bin is silence, not counted. */
        const val FLOOR_DBFS = -110.0
        /** How far a bin must rise, and the share of them that must. */
        const val RISE_DB = 12.0
        const val SHARE = 0.15
    }
}

/**
 * Microphone samples in, a steady frequency out, for an instrument whose lowest
 * string is at [lowestHz]. The signal is high-passed below the lowest note
 * (rumble, handling noise, DC), and [PitchDetector] run every [HOP] samples
 * (about 21 times a second at 44.1 kHz) on the latest frame, a longer one for
 * the low instruments, looking no lower than a tritone under the lowest string:
 * room to tune one up from well flat, short of an octave down, where two strings
 * ringing together have a common "fundamental" and a phone hears the room's rumble.
 * A reading far from the recent ones is an outlier, unless a few in a row agree,
 * which means a new note (more if it's an octave or a fifth away, the usual
 * detection slips), or it's one of the first two since a pluck, which need only
 * agree with each other; another string ringing on under it is told apart by
 * [RingingStrings], and [HeldNote] keeps a note dying away from being read an
 * octave up. The frequency shown is the median of the last few, and goes
 * blank after a moment of silence. A sound no louder than the room can't start a reading or change
 * the note, only carry on the one shown: see [settle]. Between notes it learns the
 * room's steady tones ([RoomTones]), which are left out when [ignoreRoomTones].
 */
class PitchTracker(private val sampleRate: Int, lowestHz: Double = E2_HZ, secondModel: SwiftF0Model? = null) {
    private val detector = PitchDetector(PitchDetector.frameFor(lowestHz))
    private val minHz = maxOf(PitchDetector.MIN_HZ, lowestHz / sqrt(2.0))
    private val highPass = Biquad.highPass(HIGH_PASS_HZ, sampleRate)
    private val ring = FloatArray(detector.span)
    private val latest = FloatArray(detector.span)
    private var write = 0
    private var filled = 0
    private var sinceLast = 0
    private val recent = ArrayDeque<Reading>()
    private val outliers = ArrayList<Reading>()
    private var misses = 0
    /** A note was just plucked: its first readings replace the last note's, once two agree. */
    private var plucked = false
    /** Plucks heard as a rise across the spectrum, and how many more analyses to leave their frames unread. */
    private val rise = PluckRise(sampleRate)
    private var risingHops = 0
    /** A pluck's first reading, in [outliers], is waiting for the next to agree. */
    private var holding = false
    /** Another string's peaks, left out of a new note's: a second look at a frame that reads as something else. */
    private val ringing = RingingStrings(detector.frame, sampleRate)
    /** The note shown, kept from being read an octave up as it dies away. */
    private val held = HeldNote(detector.frame, sampleRate)
    /** Analyses since the last pluck began, −1 before the first: when a weaker note may be read. */
    private var sinceOnset = -1
    /** The room's own noise floor at each bin, learned between notes like [room]: see [PitchDetector.SERIES_RELIEF_DB]. */
    private var roomFloor: DoubleArray? = null

    /**
     * SwiftF0, a second opinion on which note (see [SwiftF0Stream]): fed what the tracker hears, brought
     * to a steady level (it was trained on notes peaking at −35 to −5 dBFS), [SECOND_BLOCK] at a time.
     */
    private val second = (secondModel ?: SwiftF0Model.bundled)?.let { SwiftF0Stream(it, sampleRate, minHz = minHz) }
    private val secondBlock = FloatArray(SECOND_BLOCK)
    private var secondFill = 0
    private var secondPeakDb = -120.0
    /** Samples fed so far, at the analysis under way; and where in them the last pluck began. */
    private var now = 0L
    private var onsetAt = 0L

    /** Whether SwiftF0's opinion is used: see [VETO_CONFIDENCE]. May be changed from any thread. */
    @Volatile var secondOpinion = true
    /** How sure SwiftF0 must be to hold back a reading it disagrees with: while a pluck is new, and after. */
    @Volatile var vetoEarlyConfidence = VETO_EARLY_CONFIDENCE
    @Volatile var vetoConfidence = VETO_CONFIDENCE
    /** Whether a reading short of the sensitivity also needs SwiftF0 to agree. */
    @Volatile var confirmRelief = false

    /** The steadied frequency, or null when nothing clear has been heard lately. */
    var hz: Double? = null
        private set

    /** How fast [hz] was moving at the latest analysis, in cents a second (+ rising), as a string is turned; 0 for one at rest. */
    val speed: Double get() = turning.speed

    /**
     * The sensitivity: how far a frame's loudest peak must stand over the noise around it, in dB,
     * to be read as a note. Lower hears quieter notes from further off; higher ignores more of a
     * noisy room. May be changed from any thread while samples are fed.
     */
    @Volatile var overFloorDb = PitchDetector.OVER_FLOOR_DB

    /** The microphone's measured response, corrected for in what's read: see [PitchDetector.micResponse]. */
    var micResponse: MicResponse?
        get() = detector.micResponse
        set(value) { detector.micResponse = value }

    /** How far the latest frame's loudest peak stood over the noise around it, in dB (NaN for none): see [overFloorDb]. */
    val marginDb: Double get() = detector.marginDb

    /**
     * The room's noise around [hz] in a band [bandwidthHz] wide (its noise bandwidth), dB as a partial reads
     * (a full-scale sine is 0), from the latest analysis' floor; null before the first. For a [Strobe], on the
     * thread that feeds.
     */
    fun noiseDb(hz: Double, bandwidthHz: Double): Double? {
        val f = detector.floor ?: return null
        val k = (hz * detector.frame / sampleRate).roundToInt()
        // As the microphone gave it: the strobe measures partials without the response's correction.
        val floor = (f.getOrNull(k) ?: return null) - detector.correctionDb(k)
        // The floor is a bin of a Hann window, 1.5 bins wide in noise, and sits a little under the noise's mean.
        return floor + FLOOR_UNDER_MEAN_DB + 10 * log10(bandwidthHz / (1.5 * sampleRate / detector.frame))
    }

    /**
     * How stiff the string sounding [hz] is, its inharmonicity B: as measured from that note's readings with
     * enough partials, else the latest reading's if it's that note, else 0. For a [Strobe], on the thread that feeds.
     */
    fun stiffnessAt(hz: Double): Double {
        stiffness[noteOf(hz)]?.takeIf { it.isNotEmpty() }?.sorted()?.let { return it[it.size / 2] }
        return heard?.takeIf { abs(cents(it.hz, hz)) <= OUTLIER_CENTS }?.inharmonicity ?: 0.0
    }

    /** The room's steady tones, learned all the time between notes: see [RoomTones]. */
    private val room = RoomTones()

    /**
     * Whether the room's steady tones are left out of what's read, unless a string is much louder at
     * the same pitch. May be changed from any thread while samples are fed.
     */
    @Volatile var ignoreRoomTones = false

    /** The room's steady tones heard so far, in Hz, lowest first. */
    @Volatile var roomTones: List<Double> = emptyList()
        private set

    /**
     * Whether [hz] is settled: the last [SURE_READINGS] readings agree within [SURE_CENTS], the latest
     * frame had a reading, and none was just set aside as an outlier. A tuner shows an unsettled one
     * dimmed, rather than a shaky number at full strength.
     */
    var sure = false
        private set

    /**
     * One analysis, for testing the tuner against known notes: when it ran ([sample], how many samples
     * had been fed), what the detector heard in that frame, whether it saw a pluck only just starting,
     * the steadied [hz] shown after it and whether it's [sure], and the level of the latest [HOP] samples.
     */
    class Frame(val sample: Long, val heard: Pitch?, val onset: Boolean, val hz: Double?, val sure: Boolean, val dbfs: Double)

    /** Called with every analysis, on the thread that feeds: a debug build's log of what the tuner did. */
    var onFrame: ((Frame) -> Unit)? = null

    private var fed = 0L
    private var heard: Pitch? = null
    /** The latest [HOP]'s level, dBFS. */
    private var hopDb = 0.0
    /**
     * The room's level in dBFS: each [HOP]'s level, followed down at once and up by [ROOM_RISE_DB] a
     * second, but held while a note is shown (a long note isn't the room).
     */
    private var roomDb = Double.NaN
    /** For the low instruments, the usual frame, to follow a note their long one has found: see [settle]. */
    private val follow = if (detector.frame > PitchDetector.FRAME) PitchDetector(PitchDetector.FRAME) else null
    private val followed = follow?.let { FloatArray(it.span) }
    private val pitchSpeed = PitchSpeed(sampleRate)
    private val turning = TurningString(sampleRate)

    /**
     * Each note's string stiffness B (by MIDI note), from its last readings with enough partials to
     * fit it: a later frame with too few, as a note fades or a phone misses a low string's fundamental,
     * is placed with it rather than read as if the string weren't stiff.
     */
    private val stiffness = HashMap<Int, ArrayDeque<Double>>()

    private fun noteOf(hz: Double) = (69 + 12 * ln(hz / 440.0) / ln(2.0)).roundToInt()

    /** Adds samples (−1..1); returns true if [hz] or [sure] changed. */
    fun feed(block: FloatArray, count: Int = block.size): Boolean {
        var changed = false
        for (i in 0 until count) {
            val s = highPass(block[i])
            if (second != null) {
                secondBlock[secondFill++] = s
                if (secondFill == SECOND_BLOCK) {
                    feedSecond()
                    secondFill = 0
                }
            }
            ring[write] = s
            write = (write + 1) % ring.size
            if (filled < ring.size) filled++
            if (++sinceLast >= HOP && filled == ring.size) {
                sinceLast = 0
                // Oldest first.
                ring.copyInto(latest, 0, write, ring.size)
                ring.copyInto(latest, ring.size - write, 0, write)
                now = fed + i + 1
                changed = analyse() || changed
                onFrame?.invoke(Frame(fed + i + 1, heard, detector.onset, hz, sure, hopDb))
            }
        }
        fed += count
        return changed
    }

    /**
     * The reading, unless SwiftF0 is sure of another note: [vetoEarlyConfidence] sure while the pluck's attack is
     * still in the frame (where most wrong readings are), [vetoConfidence] after. Only its answers about the
     * audio since the pluck count, and not for notes outside its range. On the corpus, at 0.7 it held back
     * 40–68 % of the wrong readings at a pluck for a handful of good ones; later it disagreed with good
     * readings too often unless 0.9 sure (0.95 caught fewer, 0.8 hid good ones).
     */
    private fun secondSay(found: Pitch?): Pitch? {
        if (found == null || second == null || !secondOpinion) return found
        val opinion = second.latest?.takeIf { it.seconds >= onsetAt.toDouble() / sampleRate }
        val judged = found.hz in SwiftF0Model.MIN_HZ * SEMITONE..SwiftF0Model.MAX_HZ
        val agrees = opinion != null && opinion.voiced && abs(cents(opinion.hz, found.hz)) <= OUTLIER_CENTS
        if (detector.relieved && confirmRelief && judged && !agrees) return null
        if (opinion == null || !judged) return found
        // It may well hear the string still ringing under the new one.
        if (ringing.under.let { it != null && abs(cents(opinion.hz, it)) <= OUTLIER_CENTS }) return found
        val early = sinceOnset in 0 until detector.frame / HOP + 2
        val sure = if (early) vetoEarlyConfidence else vetoConfidence
        return if (opinion.confidence >= sure && abs(cents(opinion.hz, found.hz)) > OUTLIER_CENTS && !held.misheard(opinion.hz, found.hz)) null else found
    }

    /** Feeds SwiftF0 a block, its level brought to [SECOND_TARGET_DBFS] by a gain that follows the loudest lately. */
    private fun feedSecond() {
        var peak = 0f
        for (x in secondBlock) peak = maxOf(peak, abs(x))
        val db = 20 * log10(peak + 1e-12)
        secondPeakDb = maxOf(db, secondPeakDb - SECOND_RELEASE_DB * SECOND_BLOCK / sampleRate)
        val gain = 10.0.pow((SECOND_TARGET_DBFS - secondPeakDb).coerceIn(0.0, SECOND_MAX_GAIN_DB) / 20).toFloat()
        second!!.feed(FloatArray(SECOND_BLOCK) { secondBlock[it] * gain })
    }

    private fun level(): Double {
        var s = 0.0
        for (j in latest.size - HOP until latest.size) s += latest[j].toDouble() * latest[j]
        return 10 * log10(s / HOP + 1e-24) + 3.01  // a full-scale sine reads 0 dBFS
    }

    private fun analyse(): Boolean {
        val before = hz
        val sureBefore = sure
        settle()
        return hz != before || sure != sureBefore
    }

    private fun settle() {
        hopDb = level()
        roomDb = when {
            roomDb.isNaN() || hopDb < roomDb -> hopDb
            hz != null -> roomDb
            else -> roomDb + ROOM_RISE_DB * HOP / sampleRate
        }
        val known = hz?.let { stiffness[noteOf(it)] }?.sorted()?.let { it[it.size / 2] } ?: 0.0
        val overFloor = overFloorDb
        val ignore = if (ignoreRoomTones) room.tones else emptyList()
        // A weaker note may be read only once a pluck's attack has left the frame (and not for long after):
        // before a pluck, the room's own hum or the last note's tail would pass.
        val relief = sinceOnset >= detector.frame / HOP && sinceOnset <= RELIEF_SECONDS * sampleRate / HOP
        // A pluck heard across the spectrum: its frames are left unread until it's half a frame back, as when
        // the detector sees it start for itself.
        if (rise.hop(latest, latest.size - HOP)) risingHops = detector.frame / (2 * HOP)
        val starting = risingHops > 0
        if (starting) risingHops--
        val all = detector.detect(latest, sampleRate, minHz = minHz, stiffness = known, overFloorDb = overFloor, roomTones = ignore,
            roomFloor = roomFloor.takeIf { relief }, starting = starting)
        if (detector.onset) {
            ringing.plucked(hz, now)
            held.plucked()
        }
        // How far back the middle of what's read is.
        var age = detector.span / 2
        val found = (if (detector.onset) null else ringing.choose(all, hz, detector.heardPeaks, now, detector::without)).let { long ->
            // A low instrument's long frame (to part a low note's close partials) is slow to follow a string
            // being turned, and loses a fading one. Once it has found the note, the usual frame, looking only
            // a semitone either side, reads it instead; not at a pluck, nor when the long frame hears another.
            val current = hz
            if (follow == null || followed == null || current == null || detector.onset ||
                (long != null && abs(cents(long.hz, current)) > OUTLIER_CENTS)) return@let long
            latest.copyInto(followed, 0, latest.size - followed.size, latest.size)
            follow.detect(followed, sampleRate, minHz = current / SEMITONE, maxHz = current * SEMITONE, stiffness = known, overFloorDb = overFloor, roomTones = ignore)
                ?.takeIf { abs(cents(it.hz, current)) <= OUTLIER_CENTS }?.also { age = follow.span / 2 } ?: long
        }
        if (detector.onset) onsetAt = now
        val pitch = secondSay(if (detector.onset) null else held.read(found, hz, detector.heardPeaks, now, another = ringing.under != null, detector::overFloor))
        heard = pitch
        sure = false
        if (detector.onset) plucked = true
        if (detector.onset) sinceOnset = 0 else if (sinceOnset in 0 until Int.MAX_VALUE) sinceOnset++
        // A frame no louder than the room ([ROOM_DB] over it) can carry on the note shown, but not start one
        // or change it, unless a pluck has just begun: the room's hum and rumble, heard between notes and
        // as a note dies away, would show as a wrong note for a moment.
        val quiet = hopDb < roomDb + ROOM_DB
        // Nothing but the room: no note shown, none starting, nothing louder than the room.
        if (hz == null && quiet && !plucked) {
            room.hear(detector.heardPeaks, sampleRate.toDouble() / detector.frame)
            roomTones = room.tones.map { it.hz }.sorted()
            detector.floor?.let { f ->
                val r = roomFloor
                if (r == null) roomFloor = f.copyOf() else for (i in r.indices) r[i] += (f[i] - r[i]) * ROOM_FLOOR_RATE
            }
        }
        if (pitch == null || (quiet && !plucked && !holding && hz.let { it == null || abs(cents(pitch.hz, it)) > OUTLIER_CENTS })) {
            if (++misses >= SILENCE_FRAMES) {
                recent.clear()
                outliers.clear()
                holding = false
                hz = null
                turning.reset()
            }
            return
        }
        misses = 0
        val reading = reading(pitch, now - age)
        if (plucked) {
            plucked = false
            holding = true
            recent.clear()
            outliers.clear()
            turning.reset()
        }
        if (recent.isEmpty()) {
            // A new note's first reading, wrong more often than any after it, waits for one that agrees: on the
            // corpus, that hid most of the wrong readings in a note's first moments, for 20 to 50 ms more to settle.
            if (outliers.isEmpty() || abs(cents(pitch.hz, outliers.last().hz)) > OUTLIER_CENTS) {
                outliers.clear()
                outliers += reading
                return
            }
            recent.addAll(outliers)
            outliers.clear()
            holding = false
        }
        val median = recent.map { it.hz }.sorted().getOrNull(recent.size / 2)
        if (median != null && abs(cents(pitch.hz, median)) > OUTLIER_CENTS) {
            // Off from the recent readings: noise, or a new note if it keeps happening.
            // Only outliers that agree with each other add up to one.
            if (outliers.isNotEmpty() && abs(cents(pitch.hz, outliers.last().hz)) > OUTLIER_CENTS) outliers.clear()
            outliers += reading
            val slip = listOf(2.0, 0.5, 3.0, 1 / 3.0).any { abs(cents(pitch.hz, median * it)) < OUTLIER_CENTS }
            if (outliers.size < if (slip) SLIP_FRAMES else NEW_NOTE_FRAMES) return
            recent.clear()
            recent.addAll(outliers)
            outliers.clear()
            turning.reset()
        } else {
            outliers.clear()
            recent.addLast(reading)
            while (recent.size > MEDIAN_OF) recent.removeFirst()
        }
        if (pitch.partials >= STIFF_PARTIALS && pitch.inharmonicity > 0) {
            val seen = stiffness.getOrPut(noteOf(pitch.hz)) { ArrayDeque() }
            seen.addLast(pitch.inharmonicity)
            if (seen.size > MEDIAN_OF) seen.removeFirst()
        }
        hz = turning.pitch(recent, now)
        sure = outliers.isEmpty() && recent.size >= SURE_READINGS && turning.spread <= SURE_CENTS
    }

    /** [pitch] with how fast it was moving over the last [PitchDetector.FRAME], once all of that is past the pluck's attack. */
    private fun reading(pitch: Pitch, at: Long): Reading {
        val whole = sinceOnset < 0 || sinceOnset * HOP >= PitchDetector.FRAME - detector.frame / 2 + HOP
        val speed = (if (whole) pitchSpeed.read(latest, pitch) else null) ?: return Reading(pitch.hz, at)
        return Reading(pitch.hz, at, speed, pitchSpeed.error)
    }

    companion object {
        /** About 46 ms at 44.1 kHz. */
        const val HOP = 2048
        /** SwiftF0's say: see [secondSay]. */
        const val VETO_EARLY_CONFIDENCE = 0.7
        const val VETO_CONFIDENCE = 0.9
        const val SECOND_BLOCK = 256
        const val SECOND_TARGET_DBFS = -12.0
        const val SECOND_MAX_GAIN_DB = 40.0
        const val SECOND_RELEASE_DB = 6.0
        /** How long after a pluck a weaker note may still be read: see [PitchDetector.SERIES_RELIEF_DB]. */
        const val RELIEF_SECONDS = 6
        /** How quickly the room's floor follows the room, per quiet analysis. */
        const val ROOM_FLOOR_RATE = 0.2
        const val OUTLIER_CENTS = 50.0
        const val NEW_NOTE_FRAMES = 3
        /** About 0.25 s: an octave or fifth away has to be meant, not a harmonic winning a frame or two. */
        const val SLIP_FRAMES = 5
        /** Below the lowest string of any preset (a 5-string bass's B0 is 30.9 Hz). */
        const val HIGH_PASS_HZ = 25.0
        /** How far over the room a frame must be to start a reading or change the note without a pluck. */
        const val ROOM_DB = 6.0
        /** How fast the room's level may rise, in dB a second (it falls at once). */
        const val ROOM_RISE_DB = 2.0
        val SEMITONE = 2.0.pow(1.0 / 12)
        const val MEDIAN_OF = 5
        /** A reading with this many partials has a string stiffness worth remembering (with fewer, B is rough). */
        const val STIFF_PARTIALS = 12
        /** [sure] wants this many readings in a row this close together. */
        const val SURE_READINGS = 3
        const val SURE_CENTS = 4.0
        /** About 0.4 s of nothing clear at 44.1 kHz. */
        const val SILENCE_FRAMES = 9
        /** How far the detector's floor (a fifth of the way up the spread, 4.5 dB on) sits under the noise's mean: measured on white noise. */
        const val FLOOR_UNDER_MEAN_DB = 1.35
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
 * [onString]: the string is the target, picked or within [OFF_STRING_SEMITONES] of the
 * note; otherwise the note is near no string (a fretted note, or another instrument's)
 * and is shown as itself, against equal temperament: [cents] and [target] say which.
 */
data class TunerReading(
    val hz: Double, val note: String, val noteCents: Double, val string: Int, val stringCents: Double,
    val onString: Boolean = true,
) {
    /** How far off the target is: the string's note if [onString], else the nearest note. */
    val cents: Double get() = if (onString) stringCents else noteCents
}

/** Further than this from every string (and none picked), a note is shown as itself. */
const val OFF_STRING_SEMITONES = 1.0

/**
 * The reading for [hz] in [tuning], with A4 at [a4] Hz. The string is [locked] if one is picked,
 * else the nearest; but a [previous] string is kept until another is nearer by
 * a semitone, so the target doesn't flicker on a note between two strings. A note more than
 * [OFF_STRING_SEMITONES] from it isn't that string's at all (A4 on a guitar was "+500 ¢ · tune
 * down" against the top E, a 12th-fret note "+1200 ¢"), unless the string was picked.
 * [sweeten]: each string's target moved by that many cents (sweeter tuning offsets), lowest string first.
 */
fun tunerReading(
    hz: Double, tuning: Tuning, locked: Int? = null, previous: Int? = null, a4: Double = 440.0,
    sweeten: List<Double> = emptyList(),
): TunerReading {
    val midi = 69 + 12 * ln(hz / a4) / ln(2.0)
    val nearest = midi.roundToInt()
    // Sharps, as tuners name notes.
    val name = Note.spellings(nearest).first().withOctave(nearest)
    fun off(s: Int) = abs(midi - tuning.midi[s])
    val closest = tuning.midi.indices.minBy(::off)
    val string = locked ?: previous?.takeIf { it in tuning.midi.indices && off(it) <= off(closest) + 1 } ?: closest
    val onString = locked != null || off(string) <= OFF_STRING_SEMITONES + 1e-9
    val stringCents = (midi - tuning.midi[string]) * 100 - sweeten.getOrElse(string) { 0.0 }
    return TunerReading(hz, name, (midi - nearest) * 100, string, stringCents, onString)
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
        // A note near no string says nothing about the strings: a fretted note doesn't untick the open one.
        if (reading == null || !reading.onString) {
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
