package com.crsnow.neckscape.theory

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The concert pitch another instrument is tuned to, from a note played on it: the A4 at which that note (the
 * nearest to it with A4 at [referenceA]) would be exactly in tune. Give it every reading ([add]) until it has
 * [READINGS] settled ones of one note, about a second's, and it answers from their median. A reading an octave
 * out gives the same A4, so it needn't be the right octave.
 */
class PitchMatch(private val referenceA: Double) {
    /** What was heard: the note, its pitch in Hz, and the A4 it makes. */
    data class Match(val midi: Int, val hz: Double, val a4: Double) {
        /** The note's name and octave, as a tuner shows it. */
        val note: String get() = Tuning.midiName(midi)
    }

    private val heard = ArrayList<Double>()

    /** Takes a reading, [hz] or null for none, and whether it's [sure]; returns the match once there's enough to say. */
    fun add(hz: Double?, sure: Boolean): Match? {
        if (hz == null) heard.clear()
        if (hz == null || !sure) return null
        if (heard.isNotEmpty() && abs(cents(hz, heard.last())) > SAME_CENTS) heard.clear()
        heard += hz
        if (heard.size < READINGS) return null
        val middle = heard.sorted()[heard.size / 2]
        val midi = (69 + 12 * log2(middle / referenceA)).roundToInt()
        return Match(midi, middle, middle * 2.0.pow((69 - midi) / 12.0))
    }

    companion object {
        /** About 21 a second. */
        const val READINGS = 20
        /** Readings further apart than this are two notes, or one still settling. */
        const val SAME_CENTS = 10.0
    }
}
