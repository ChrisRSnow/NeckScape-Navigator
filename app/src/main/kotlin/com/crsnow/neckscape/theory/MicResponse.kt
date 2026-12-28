package com.crsnow.neckscape.theory

import kotlin.math.ln

/**
 * A microphone's measured frequency response, from a calibration file: each point a frequency in Hz and the
 * microphone's deviation there in dB. The tuner applies the opposite, so a microphone that's 12 dB down at
 * 50 Hz has its 50 Hz partials lifted by 12 dB.
 *
 * What it changes is how partials at different pitches compare (which one is loudest, how a harmonic series
 * is weighed, the level the sensitivity is measured on), not where they are: the pitch itself comes from where
 * the partials sit. The noise at each pitch is lifted with the partials there, so a partial doesn't stand any
 * further out of the noise around it.
 */
class MicResponse private constructor(
    /** Frequencies, rising, in Hz. */
    val hz: DoubleArray,
    /** The microphone's deviation at each, dB. */
    val db: DoubleArray,
) {
    val points get() = hz.size

    /**
     * The correction at [f] in dB, which is the opposite of the deviation, read on a straight line between
     * points on a log-frequency scale. Outside the file's range it holds the end values. It's measured from
     * the correction at [REFERENCE_HZ], so the tuner's levels stay as they were there, and held to ±[MAX_DB].
     */
    fun correctionDb(f: Double): Double = (deviation(REFERENCE_HZ) - deviation(f)).coerceIn(-MAX_DB, MAX_DB)

    private fun deviation(f: Double): Double {
        if (f <= hz.first()) return db.first()
        if (f >= hz.last()) return db.last()
        var i = hz.indexOfFirst { it >= f }
        if (hz[i] == f) return db[i]
        i -= 1
        val t = ln(f / hz[i]) / ln(hz[i + 1] / hz[i])
        return db[i] + (db[i + 1] - db[i]) * t
    }

    /** The points as text, one "hz dB" pair to a line, which [parse] reads back. */
    fun toText(): String = hz.indices.joinToString("\n") { "${hz[it]} ${db[it]}" }

    companion object {
        /** The frequency the correction is measured from: near the middle of what a tuner listens to. */
        const val REFERENCE_HZ = 1000.0

        /** The most the correction lifts or lowers any pitch, dB: past that it would mostly lift noise. */
        const val MAX_DB = 20.0

        /** The most points kept; a longer file is thinned evenly. */
        const val MAX_POINTS = 2000

        /**
         * Reads a calibration file, as REW, miniDSP (UMIK-1/2), Dayton (iMM-6, EMM-6) and most measurement
         * software write it. Each line is a frequency in Hz then a deviation in dB, separated by spaces, tabs,
         * a comma or a semicolon, and may be followed by a phase, which is ignored. A comma can be the decimal
         * point instead, where something else parts the numbers: "20,5; -3,2". Header lines (a quoted
         * "Sens Factor" line, "*" or "#" comments, column names) are skipped. Returns null, with nothing
         * changed, unless at least two points between 1 Hz and 100 kHz were read.
         */
        fun parse(text: String): MicResponse? {
            val pairs = ArrayList<Pair<Double, Double>>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line[0] == '"' || line[0] == '*' || line[0] == '#' || line[0] == ';') continue
                val fields = fields(line)
                if (fields.size < 2) continue
                val f = fields[0].toDoubleOrNull() ?: continue
                val d = fields[1].toDoubleOrNull() ?: continue
                if (f < 1.0 || f > 100_000.0 || d.isNaN() || d.isInfinite() || d < -100 || d > 100) continue
                pairs += f to d
            }
            // Rising frequencies, one point at each (the first kept).
            val sorted = pairs.sortedBy { it.first }.distinctBy { it.first }
            if (sorted.size < 2) return null
            val kept = if (sorted.size <= MAX_POINTS) sorted
            else List(MAX_POINTS) { sorted[(it * (sorted.size - 1).toDouble() / (MAX_POINTS - 1)).toInt()] }
            return MicResponse(DoubleArray(kept.size) { kept[it].first }, DoubleArray(kept.size) { kept[it].second })
        }

        private val BLANK = Regex("[\\s;]+")
        private val BLANK_OR_COMMA = Regex("[\\s,;]+")
        private val DECIMAL_COMMA = Regex("[-+]?\\d+(,\\d+)?")

        /** What's on a [line], a decimal comma made a point. */
        private fun fields(line: String): List<String> {
            val parts = line.split(BLANK).filter { it.isNotEmpty() }
            if (parts.size >= 2 && parts.take(2).all { DECIMAL_COMMA.matches(it) }) return parts.map { it.replace(',', '.') }
            return line.split(BLANK_OR_COMMA).filter { it.isNotEmpty() }
        }
    }

    /** The correction in dB for each FFT bin of a [frame] at [sampleRate], bins 0..frame/2. */
    internal fun perBin(frame: Int, sampleRate: Int): DoubleArray {
        val binHz = sampleRate.toDouble() / frame
        return DoubleArray(frame / 2 + 1) { k -> if (k == 0) 0.0 else correctionDb(k * binHz) }
    }
}
