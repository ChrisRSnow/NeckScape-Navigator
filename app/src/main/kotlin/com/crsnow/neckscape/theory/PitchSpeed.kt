package com.crsnow.neckscape.theory

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How fast a string's pitch is moving, as while its peg is turned, from the last [frame] samples.
 *
 * A reading of the pitch is its average over a frame, so it belongs to the frame's middle, a tenth of a second ago;
 * and with several of them steadied together the needle trailed a string being turned by up to 25 cents. Knowing how
 * fast the pitch moves, [PitchTracker] can bring its readings up to now.
 *
 * Each partial is mixed down to 0 Hz and its phase read in short overlapping blocks along the frame. A steady
 * partial's phase runs straight; a moving one's bends, and a parabola through it says how fast. Every partial of a
 * string moves by the same number of cents, the high ones by the most hertz, so they count for more, and one whose
 * phase no parabola fits (another string's, or noise) is left out.
 *
 * A string being damped bends as it goes, by a hundred cents a second and more, and a weak note's speed is mostly noise:
 * neither has a speed worth having ([MAX_FALL_DB], [MAX_ERROR]). Without those two, muting a bass note threw the needle
 * off in one note of seventeen.
 *
 * The idea is from the partial tracking of Neri and Depalle (DAFx 2018) and of the Inharmonicity tuner, written afresh.
 */
internal class PitchSpeed(private val sampleRate: Int, private val frame: Int = PitchDetector.FRAME) {
    private val re = DoubleArray(frame)
    private val im = DoubleArray(frame)
    private val phase = DoubleArray(frame / STEP + 1)
    private val power = DoubleArray(frame / STEP + 1)
    private val speeds = DoubleArray(PARTIALS)
    private val weights = DoubleArray(PARTIALS)
    private var window = DoubleArray(0)

    /** The last [read]'s standard error, cents a second, as its partials scatter. */
    var error = 0.0
        private set

    /** The speed of [pitch], in cents a second (+ rising), over the last [frame] of [samples]; null if its partials don't say. */
    fun read(samples: FloatArray, pitch: Pitch): Double? {
        val from = samples.size - frame
        val quarter = frame / 4
        if (level(samples, from, quarter) - level(samples, samples.size - quarter, quarter) > MAX_FALL_DB) return null
        val b = pitch.inharmonicity
        val f0 = pitch.hz / sqrt(1 + b)
        // Blocks long enough to part one partial from the next, and never so long that few fit.
        val length = (PERIODS * sampleRate / pitch.hz).toInt().coerceIn(MIN_BLOCK, frame / 2)
        if (window.size != length) window = DoubleArray(length) { 0.5 - 0.5 * cos(2 * PI * it / length) }
        val blocks = (frame - length) / STEP + 1
        var n = 0
        var loudest = 0.0
        val levels = DoubleArray(PARTIALS)
        for (h in 1..PARTIALS) {
            val hz = h * f0 * sqrt(1 + b * h * h)
            if (hz > minOf(MAX_HZ, 0.45 * sampleRate)) break
            mix(samples, from, hz)
            var level = 0.0
            for (i in 0 until blocks) {
                var x = 0.0
                var y = 0.0
                val at = i * STEP
                for (j in 0 until length) {
                    x += window[j] * re[at + j]
                    y += window[j] * im[at + j]
                }
                power[i] = x * x + y * y
                val angle = atan2(y, x)
                phase[i] = if (i == 0) angle else phase[i - 1] + (angle - phase[i - 1]).let { it - 2 * PI * round(it / (2 * PI)) }
                if (power[i] > level) level = power[i]
            }
            loudest = maxOf(loudest, level)
            val bend = bend(blocks) ?: continue
            // Half the phase's second derivative is the parabola's coefficient; in cents a second, of this partial.
            speeds[n] = CENTS_PER_RATIO * bend.first / PI / hz
            weights[n] = (h / bend.second).let { it * it }
            levels[n] = level
            n++
        }
        // The faint ones say little but noise.
        var kept = 0
        for (i in 0 until n) if (levels[i] >= loudest * FAINT) {
            speeds[kept] = speeds[i]
            weights[kept] = weights[i]
            kept++
        }
        if (kept == 0) return null
        val middle = weightedMedian(kept)
        var sw = 0.0
        var sv = 0.0
        for (i in 0 until kept) if (abs(speeds[i] - middle) < SCATTER) {
            sw += weights[i]
            sv += weights[i] * speeds[i]
        }
        val mean = sv / sw
        // By how far its partials disagree, and by how rough their own phases are, which is all there is with only one.
        var scatter = 0.0
        for (i in 0 until kept) if (abs(speeds[i] - middle) < SCATTER) scatter += weights[i] * (speeds[i] - mean) * (speeds[i] - mean)
        val seconds = (frame - length).toDouble() / sampleRate
        val apart = maxOf(3.0, 2.0 * (frame - length) / length)
        val rough = CENTS_PER_RATIO / PI / f0 * sqrt(180 / apart) / (seconds * seconds) / sqrt(sw)
        error = maxOf(sqrt(scatter / sw / kept), rough)
        return mean.takeIf { error <= MAX_ERROR }
    }

    /** The level of [count] of [samples] from [from], dB. */
    private fun level(samples: FloatArray, from: Int, count: Int): Double {
        var sum = 1e-24
        for (i in from until from + count) sum += samples[i].toDouble() * samples[i]
        return 10 * log10(sum)
    }

    /** [samples] from [from] times e^(−iωt) at [hz], into [re] and [im]. */
    private fun mix(samples: FloatArray, from: Int, hz: Double) {
        val w = 2 * PI * hz / sampleRate
        val cr = cos(w)
        val sr = sin(w)
        var c = 1.0
        var s = 0.0
        for (i in 0 until frame) {
            val v = samples[from + i].toDouble()
            re[i] = v * c
            im[i] = -v * s
            val nc = c * cr - s * sr
            s = s * cr + c * sr
            c = nc
        }
    }

    /**
     * The coefficient of t² (t in seconds) in the parabola through the first [n] of [phase], each weighted by its
     * [power], and how far they lie from it, in radians; null if they don't lie on one.
     */
    private fun bend(n: Int): Pair<Double, Double>? {
        val dt = STEP.toDouble() / sampleRate
        val mid = (n - 1) / 2.0
        var s0 = 0.0; var s1 = 0.0; var s2 = 0.0; var s3 = 0.0; var s4 = 0.0
        var y0 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (i in 0 until n) {
            val t = (i - mid) * dt
            val w = power[i]
            val wt = w * t
            val wtt = wt * t
            s0 += w; s1 += wt; s2 += wtt; s3 += wtt * t; s4 += wtt * t * t
            y0 += w * phase[i]; y1 += wt * phase[i]; y2 += wtt * phase[i]
        }
        val det = s0 * (s2 * s4 - s3 * s3) - s1 * (s1 * s4 - s2 * s3) + s2 * (s1 * s3 - s2 * s2)
        if (s0 <= 0 || det <= 0) return null
        val a = (y0 * (s2 * s4 - s3 * s3) - s1 * (y1 * s4 - y2 * s3) + s2 * (y1 * s3 - y2 * s2)) / det
        val b = (s0 * (y1 * s4 - y2 * s3) - y0 * (s1 * s4 - s2 * s3) + s2 * (s1 * y2 - s2 * y1)) / det
        val c = (s0 * (s2 * y2 - s3 * y1) - s1 * (s1 * y2 - s2 * y1) + y0 * (s1 * s3 - s2 * s2)) / det
        var r = 0.0
        for (i in 0 until n) {
            val t = (i - mid) * dt
            val e = phase[i] - (a + b * t + c * t * t)
            r += power[i] * e * e
        }
        val off = sqrt(r / s0) + 1e-3
        return if (off > BENT) null else c to off
    }

    private fun weightedMedian(n: Int): Double {
        val order = (0 until n).sortedBy { speeds[it] }
        var total = 0.0
        for (i in 0 until n) total += weights[i]
        var sum = 0.0
        for (i in order) {
            sum += weights[i]
            if (sum >= total / 2) return speeds[i]
        }
        return speeds[order.last()]
    }

    companion object {
        const val PARTIALS = 14
        const val MAX_HZ = 9000.0
        /** Samples from one block to the next, 5.8 ms: a partial may be 86 Hz from where it's looked for. */
        const val STEP = 256
        /** A block's length in periods of the note, and at least this many samples. */
        const val PERIODS = 2.2
        const val MIN_BLOCK = 768
        /** A partial's power under this share of the loudest's (35 dB) isn't used. */
        const val FAINT = 3.2e-4
        /** Further than this from a parabola, radians, a phase isn't one steadily moving partial's. */
        const val BENT = 0.5
        /** A partial's speed further than this from the middle one's, cents a second, isn't the string's. */
        const val SCATTER = 40.0
        /** A string whose level falls by more than this from the frame's first quarter to its last is being damped, or hardly rings. */
        const val MAX_FALL_DB = 8.0
        /** A speed no surer than this, cents a second, isn't given. */
        const val MAX_ERROR = 15.0
        val CENTS_PER_RATIO = 1200 / ln(2.0)
    }
}
