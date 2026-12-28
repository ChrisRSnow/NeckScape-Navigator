package com.crsnow.neckscape.theory

import com.crsnow.neckscape.theory.PitchDetector.Peak
import kotlin.math.abs
import kotlin.math.pow

/**
 * Keeps a note that's dying away from being read an octave or a twelfth up.
 *
 * A string's harmonics don't all fade together. With the odd ones down in the noise, what's left is the series of the
 * note an octave up, and the reading goes there, often for the rest of the note. On the corpus, as a phone hears it,
 * that and the twelfth were a third of the wrong readings, and over half in a quieter one. One frame can't tell the
 * two apart, but what came before it can: pitch trackers for speech and singing (Praat's, pYIN) look for the likeliest
 * path through many readings. A string's note doesn't wander, so here it's simpler. A note read steadily is kept until
 * something says that another was played:
 *
 * - a pluck ([plucked]);
 * - the reading's harmonics are louder than they were, where a string left to ring only gets quieter;
 * - the note's other harmonics went all at once, as when a finger stops the string, where dying away they fade.
 */
internal class HeldNote(private val frame: Int, private val sampleRate: Int) {
    /** The note, how often it has been read since it began, and when it last was. */
    private var hz: Double? = null
    private var readings = 0
    private var at = 0L
    /** The peaks heard the last time it was. */
    private var peaks: List<Peak> = emptyList()
    /** How far each of its harmonics stood over the noise, dB, in the latest analyses: as many as a change takes to fill the frame. */
    private val levels = ArrayDeque<DoubleArray>()
    private val remembered = frame / PitchTracker.HOP + 2

    /** Whether [other], another ear's reading, is the note misheard: [pitch] is the note kept, and that an octave or a twelfth up. */
    fun misheard(other: Double, pitch: Double) =
        readings >= STEADY_READINGS && hz.let { it != null && same(pitch, it) } && SLIPS.any { same(other, it * pitch) }

    /** A pluck: the next reading may be any note. */
    fun plucked() {
        readings = 0
        levels.clear()
    }

    /**
     * The pitch to go by for the frame at sample [now], which reads [found] from its [heard] peaks, loudest first, with
     * [shown] the note until then (null for none). [overFloor] is how far the frame's spectrum at a frequency stands
     * over the noise there, in dB. [another] is whether it's known to be another note than the last, whatever it reads.
     */
    fun read(found: Pitch?, shown: Double?, heard: List<Peak>, now: Long, another: Boolean = false, overFloor: (Double) -> Double): Pitch? {
        // The display clears as a note gets faint, which may ring on.
        val note = shown ?: hz?.takeIf { readings >= STEADY_READINGS && now - at <= RingingStrings.RING_SECONDS * sampleRate }
        if (note == null || hz.let { it == null || !same(it, note) }) plucked()
        hz = note
        if (note == null) return found
        levels.addLast(DoubleArray(HARMONICS) { overFloor((it + 1) * note) })
        while (levels.size > remembered) levels.removeFirst()
        if (found == null) return null
        if (same(found.hz, note)) {
            readings++
            at = now
            peaks = heard
            return found
        }
        val times = SLIPS.firstOrNull { same(found.hz, it * note) }
        if (times == null || readings < STEADY_READINGS) return found
        if (another || louder(found.hz, heard) || stopped(times)) {
            // Another note, and the display takes a few readings to say so.
            readings = 0
            return found
        }
        at = now
        // Its nth harmonics are the note's own (times·n)th, which fixes both its pitch and its stiffness.
        return found.copy(hz = found.hz / times, inharmonicity = found.inharmonicity / (times * times))
    }

    /** Whether the harmonics of [pitch] are louder together in [heard] than when the note was last read. */
    private fun louder(pitch: Double, heard: List<Peak>): Boolean {
        val binHz = sampleRate.toDouble() / frame
        fun power(peaks: List<Peak>) = (1..LOUDNESS_HARMONICS).sumOf { h ->
            val f = h * pitch
            peaks.firstOrNull { abs(it.hz - f) <= maxOf(1.5 * binHz, 0.01 * f) }?.let { 10.0.pow(it.db / 10) } ?: 0.0
        }
        return power(heard) > power(peaks) * 10.0.pow(RingingStrings.LOUDER_DB / 10)
    }

    /** Whether the harmonics that aren't a multiple of [times], which only the note has, all but went within a frame. */
    private fun stopped(times: Int): Boolean {
        fun own(level: DoubleArray) = level.filterIndexed { i, _ -> (i + 1) % times != 0 }.average()
        return levels.maxOf(::own) - own(levels.last()) > STOPPED_DB
    }

    private fun same(a: Double, b: Double) = abs(cents(a, b)) <= PitchTracker.OUTLIER_CENTS

    companion object {
        /** How often a note must have been read to be kept. */
        const val STEADY_READINGS = 3
        /** What it may be misread as, times its pitch: an octave up, and a twelfth. */
        val SLIPS = listOf(2, 3)
        /** How far its own harmonics must fall within a frame, on average, to have been stopped: 20 to 50 dB if so, under 12 nearly always in a note dying away. */
        const val STOPPED_DB = 15.0
        const val HARMONICS = 13
        const val LOUDNESS_HARMONICS = 8
    }
}
