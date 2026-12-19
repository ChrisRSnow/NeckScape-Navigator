package com.crsnow.neckscape.theory

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A strobe tuner in software: the sound's phase compared with a reference at the target note, as a
 * mechanical strobe's lamp, flashing with the sound, compares it with a disc spun at the note. Each band
 * mixes the sound with a reference at one partial of the note and follows the phase between them, so it
 * stands still when the partial is exactly where it should be and turns at the beat between them when it
 * isn't: one cycle a second for each hertz, so a cent off A4 turns a quarter of a cycle a second.
 *
 * - [view]'s `bands` are the 1st, 2nd and 4th partials against exact multiples of the target, as a
 *   strobe's octave rings show them. A stiff string's upper partials run sharp (see [Pitch]), so those
 *   bands turn even when the note is in tune.
 * - Its `note` is the note itself, its first partial (the pitch heard, as [PitchDetector] reads it), from
 *   its first [NOTE_PARTIALS] partials together. Each is mixed with where the string's [stiffness] puts it,
 *   and its beat, scaled down to the first partial's, is the first partial's beat plus whatever stiffness the
 *   estimate missed, which grows as (k² − 1)/2 up the series: a line through them, each weighted by how
 *   clearly it stands over the noise ([noise]) and how finely its higher frequency times the beat, gives
 *   the first partial's beat where it meets k = 1. So it turns true when a phone hears a low string's
 *   fundamental faintly or not at all, and doesn't need the stiffness exactly (only near enough to keep
 *   each partial inside its filter).
 *
 * Fed on the microphone's thread; [targetHz] may be set from any thread, and [view] read from any.
 */
class Strobe(private val sampleRate: Int, val bandPartials: IntArray = intArrayOf(1, 2, 4)) {
    /** The note to compare with, Hz, or 0 for none. A new one starts every band again. */
    @Volatile var targetHz = 0.0

    /**
     * The string's inharmonicity B for the target note (the tracker's measurement), placing the upper
     * partials the note band mixes with: the k-th at k·√((1 + B·k²) / (1 + B)) times the first.
     */
    var stiffness = 0.0

    /**
     * The room's noise around a frequency in a band of a given noise bandwidth, dB as a partial reads (a
     * full-scale sine is 0), if known: [PitchTracker.noiseDb].
     */
    var noise: ((hz: Double, bandwidthHz: Double) -> Double?)? = null

    /** Whether the note band fits out the stiffness the estimate missed (see above); off uses [stiffness] as it is. */
    var fitStiffness = true

    /**
     * How strongly the note band trusts [stiffness] over its own fit: the fit's slope is pulled towards 0
     * as if by this many extra readings' worth of weight at each partial's spread. 0 fits freely; large
     * values use [stiffness] as it is. A free fit wanders where the first partial is clear anyway.
     */
    var stiffnessTrust = STIFFNESS_TRUST

    /**
     * Over this many dB above the noise, the note band follows the first partial alone: heard that clearly it
     * reads truer than any fit through the upper partials, which a guitar's body and pickups pull a little
     * off. Below it (a phone hearing a low string's fundamental faintly) the fit takes over. Infinity: never.
     */
    var firstAloneDb = FIRST_ALONE_DB

    /** What to show, after the latest samples; null until there's a target. */
    @Volatile var view: StrobeView? = null
        private set

    private val alpha = 1 - exp(-2 * PI * LOWPASS_HZ / sampleRate)
    private val bands = Array(bandPartials.size) { Demodulator() }
    private val parts = Array(NOTE_PARTIALS) { Demodulator() }
    private val ratios = DoubleArray(NOTE_PARTIALS)
    private var target = 0.0
    private var b = 0.0
    private var notePhase = 0.0
    private var noteRate = 0.0
    private var noteClarity = 0.0
    private var pending = 0
    private var reads = 0
    /** How each partial's beat moves with an error in the stiffness: (k² − 1) / 2. */
    private val spread = DoubleArray(NOTE_PARTIALS) { k -> ((k + 1) * (k + 1) - 1) / 2.0 }

    /** Adds samples (−1..1). */
    fun feed(block: FloatArray, count: Int = block.size) {
        val hz = targetHz
        if (hz != target) start(hz)
        if (target <= 0) return
        if (stiffness != b) place(stiffness)
        var i = 0
        while (i < count) {
            val n = minOf(READ_EVERY - pending, count - i)
            for (d in bands) d.mix(block, i, n, alpha)
            for (k in parts.indices) if (ratios[k] > 0) parts[k].mix(block, i, n, alpha)
            pending += n
            i += n
            if (pending == READ_EVERY) {
                pending = 0
                read()
            }
        }
        publish()
    }

    private fun start(hz: Double) {
        target = hz
        notePhase = 0.0
        noteRate = 0.0
        noteClarity = 0.0
        pending = 0
        reads = 0
        if (hz <= 0) {
            view = null
            return
        }
        for ((j, d) in bands.withIndex()) d.reset(bandPartials[j] * hz / sampleRate)
        b = -1.0
        place(stiffness)
        for (k in parts.indices) parts[k].reset(ratios[k] * hz / sampleRate)
    }

    /** Where the note band looks for each partial, for a string as stiff as [stiffness]. */
    private fun place(stiffness: Double) {
        b = stiffness
        val bb = stiffness.coerceIn(0.0, PitchDetector.MAX_B)
        for (k in parts.indices) {
            val h = k + 1
            val r = h * sqrt((1 + bb * h * h) / (1 + bb))
            ratios[k] = if (r * target < MAX_HZ && r * target < sampleRate * 0.45) r else 0.0
            if (ratios[k] > 0) parts[k].retune(ratios[k] * target / sampleRate)
        }
    }

    private fun read() {
        reads++
        val dt = READ_EVERY.toDouble() / sampleRate
        var loudest = 0.0
        for (d in bands) {
            d.read()
            d.follow(dt)
            loudest = max(loudest, d.power)
        }
        for (k in parts.indices) if (ratios[k] > 0) {
            parts[k].read()
            loudest = max(loudest, parts[k].power)
        }
        fallback = max(loudest * 4 * FALLBACK_UNDER, 1e-20)
        // A weighted line through the partials' beats (each scaled to the first's) against (k² − 1)/2.
        var sw = 0.0; var sc = 0.0; var scc = 0.0; var sy = 0.0; var scy = 0.0
        // How clearly the note stands out: its partials' power over the noise, less what noise alone would give.
        var clear = 0.0
        var used = 0
        for (k in parts.indices) {
            if (ratios[k] <= 0) continue
            val d = parts[k]
            val snr = d.power * 4 / noise(ratios[k] * target)
            clear += snr - 1
            val excess = max(0.0, snr - 1)
            if (excess <= 0) continue
            val w = ratios[k] * ratios[k] * excess
            val c = spread[k]
            val y = d.delta / ratios[k]
            sw += w; sc += w * c; scc += w * c * c; sy += w * y; scy += w * c * y
            used++
        }
        // Until the filters have settled on the new note, its phase is still finding its way in.
        if (reads <= SETTLE_READS || sw <= 0) {
            noteClarity = if (reads <= SETTLE_READS) 0.0 else clarity(clear, NOTE_CLEAR_FROM_DB)
            return
        }
        // The first partial, heard clearly enough, stands for the note by itself.
        if (reads > SETTLE_READS && ratios[0] > 0) {
            val snr = parts[0].power * 4 / noise(ratios[0] * target)
            if (snr - 1 > 0 && 10 * log10(snr - 1) >= firstAloneDb) {
                val delta = parts[0].delta
                notePhase += delta
                noteRate += (delta / dt - noteRate) * RATE_FOLLOW
                noteClarity = clarity(clear, NOTE_CLEAR_FROM_DB)
                return
            }
        }
        val ridge = stiffnessTrust * scc
        val det = sw * (scc + ridge) - sc * sc
        val delta = if (fitStiffness && used >= 2 && det > 1e-9 * sw * scc) ((scc + ridge) * sy - sc * scy) / det else sy / sw
        notePhase += delta
        noteRate += (delta / dt - noteRate) * RATE_FOLLOW
        noteClarity = clarity(clear, NOTE_CLEAR_FROM_DB)
    }

    /** Noise for when the room's floor isn't known yet: [FALLBACK_UNDER] the loudest band. */
    private var fallback = 1e-20

    /** The noise power in a band at [hz], as a full-scale sine's partial reads 1: the room's, else [fallback]. */
    private fun noise(hz: Double): Double {
        val db = noise?.invoke(hz, NOISE_BANDWIDTH_HZ)
        return if (db != null) 10.0.pow(db / 10) else fallback
    }

    /** 0 (not drawn) to 1, from power over the noise beyond what noise alone gives: [from] dB over, to [CLEAR_SPAN_DB] more. */
    private fun clarity(excess: Double, from: Double = CLEAR_FROM_DB): Double =
        if (excess <= 0) 0.0 else ((10 * log10(excess) - from) / CLEAR_SPAN_DB).coerceIn(0.0, 1.0)

    private fun publish() {
        if (target <= 0) return
        val settled = reads > SETTLE_READS
        val shown = bands.mapIndexed { j, d ->
            val snr = d.power * 4 / noise(bandPartials[j] * target)
            StrobeBand(bandPartials[j], d.phase, d.rate, if (settled) clarity(snr - 1) else 0.0)
        }
        view = StrobeView(target, StrobeBand(1, notePhase, noteRate, noteClarity), shown, System.nanoTime())
    }

    /**
     * One partial against a reference: the sound times e^(−iθ) through [STAGES] one-pole low-passes, which
     * keep the difference between the two and lose everything a partial away. Its angle turns at the beat.
     */
    private class Demodulator {
        private var step = 0.0
        private var ref = 0.0
        private val re = DoubleArray(STAGES)
        private val im = DoubleArray(STAGES)
        private var last = Double.NaN
        /** The phase between the sound and the reference, unwrapped, in cycles; its last change; and how fast it turns, Hz. */
        var phase = 0.0
        var delta = 0.0
        var rate = 0.0
        /** |z|²: a partial of amplitude A reads A²/4. */
        var power = 0.0

        fun reset(step: Double) {
            this.step = step
            ref = 0.0
            re.fill(0.0)
            im.fill(0.0)
            last = Double.NaN
            phase = 0.0
            delta = 0.0
            rate = 0.0
            power = 0.0
        }

        /** Moves the reference to a new frequency without a jump in its phase. */
        fun retune(step: Double) {
            this.step = step
        }

        fun mix(x: FloatArray, from: Int, count: Int, a: Double) {
            val w = 2 * PI * step
            val cr = cos(w)
            val sr = sin(w)
            var c = cos(2 * PI * ref)
            var s = sin(2 * PI * ref)
            var r0 = re[0]; var i0 = im[0]; var r1 = re[1]; var i1 = im[1]
            var r2 = re[2]; var i2 = im[2]; var r3 = re[3]; var i3 = im[3]
            for (j in from until from + count) {
                val v = x[j].toDouble()
                r0 += a * (v * c - r0); i0 += a * (-v * s - i0)
                r1 += a * (r0 - r1); i1 += a * (i0 - i1)
                r2 += a * (r1 - r2); i2 += a * (i1 - i2)
                r3 += a * (r2 - r3); i3 += a * (i2 - i3)
                val nc = c * cr - s * sr
                s = s * cr + c * sr
                c = nc
            }
            re[0] = r0; im[0] = i0; re[1] = r1; im[1] = i1
            re[2] = r2; im[2] = i2; re[3] = r3; im[3] = i3
            ref += step * count
            ref -= floor(ref)
        }

        fun read() {
            val r = re[STAGES - 1]
            val i = im[STAGES - 1]
            power = r * r + i * i
            val angle = atan2(i, r) / (2 * PI)
            delta = if (last.isNaN()) 0.0 else (angle - last).let { it - round(it) }
            phase += delta
            last = angle
        }

        fun follow(dt: Double) {
            rate += (delta / dt - rate) * RATE_FOLLOW
        }
    }

    companion object {
        /** Each of the [STAGES] low-passes' corner: together about 4.4 Hz wide, 64 ms late, 50 dB down 41 Hz off (a bass's partial spacing). */
        const val LOWPASS_HZ = 10.0
        const val STAGES = 4
        /** Samples between readings of the phase: about 690 a second. */
        const val READ_EVERY = 64
        /** Readings left out after a new target, while the filters settle (about 0.2 s). */
        const val SETTLE_READS = 140
        /** How quickly a band's shown speed follows its phase: about 0.1 s. */
        const val RATE_FOLLOW = 0.015
        const val NOTE_PARTIALS = 8
        const val MAX_HZ = 5000.0
        /** The filters' noise bandwidth, Hz: ∫|H|² over both sides, which for [STAGES] = 4 one-poles is 5π/16 of the corner. */
        const val NOISE_BANDWIDTH_HZ = LOWPASS_HZ * 5 * PI / 16
        /**
         * How clearly a band is drawn: not at all [CLEAR_FROM_DB] over the noise, fully [CLEAR_SPAN_DB] above that.
         * The note's [NOTE_CLEAR_FROM_DB] is for its partials' power together, which noise alone lifts more often.
         */
        const val CLEAR_FROM_DB = 6.0
        const val NOTE_CLEAR_FROM_DB = 9.0
        const val CLEAR_SPAN_DB = 20.0
        /**
         * The note band's defaults, from the tuner corpus (CorpusTest.strobe): under phone conditions, within half a
         * cent 80 → 88 % of the time against a free fit through the partials, the 90th percentile 1.03 → 0.59 cents.
         */
        const val STIFFNESS_TRUST = 1.0
        const val FIRST_ALONE_DB = 36.0
        /** Without the room's floor, noise is taken to be this far under the loudest band (40 dB). */
        const val FALLBACK_UNDER = 1e-4
    }
}

/** One band: its phase in cycles of its beat, how fast it turns (Hz, + sharp), and how clearly it's heard (0..1). */
class StrobeBand(val partial: Int, val phase: Double, val rate: Double, val clarity: Double)

/** A strobe at a moment ([nanos], System.nanoTime): the note's band and the partials' bands, for [targetHz]. */
class StrobeView(val targetHz: Double, val note: StrobeBand, val bands: List<StrobeBand>, val nanos: Long)
