package com.crsnow.neckscape.theory

import com.crsnow.neckscape.theory.PitchDetector.Peak
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Which note to read while another string rings on.
 *
 * Tuning goes string by string, and the last one is often still sounding when the next is plucked. Two strings a
 * fourth or a fifth apart share a harmonic series: their peaks together are what one low note's would be, an octave
 * or more under them. A guitar's open B and E, both sounding, read as its low E. On the corpus, as a phone hears it,
 * nearly half of the notes plucked over the next string half a second after it read as such a pitch, or as the old
 * string once that was the louder again.
 *
 * So what was sounding just before each new note is kept, as it may ring on, and a reading that isn't the note shown
 * is settled against it: see [choose].
 */
internal class RingingStrings(private val frame: Int, private val sampleRate: Int) {
    /**
     * A note that may still be sounding: its pitch, the peaks heard while it was shown, and when the next began,
     * with a pluck noticed ([pluckedOver]) or not.
     */
    private class Sounding(val hz: Double, val peaks: List<Peak>, val at: Long, val pluckedOver: Boolean)
    private class Analysis(val shown: Double?, val peaks: List<Peak>)

    /** The latest analyses, as many as a pluck takes to fill the frame: the first was over before one now noticed. */
    private val history = ArrayDeque<Analysis>()
    private val remembered = frame / PitchTracker.HOP + 1
    private val binHz = sampleRate.toDouble() / frame

    /** What was sounding before the note shown. */
    private var before: Sounding? = null
    /** What was sounding before a change now under way with no pluck noticed: [before], once the note shown changes. */
    private var changing: Sounding? = null
    /** The note last shown, and when: it may ring on after the display clears. */
    private var last: Double? = null
    private var lastAt = 0L
    private var starting = false

    /** The old note's pitch, if the latest reading is of one plucked over it that shares all its harmonics; null if not. */
    var under: Double? = null
        private set

    /** A pluck is only just starting in the frame, at sample [now], with [shown] the note until then. */
    fun plucked(shown: Double?, now: Long) {
        if (starting) return
        starting = true
        val note = shown ?: lastShown(now)
        // The latest analysis may have had the pluck's first moments in it already.
        val peaks = (history.getOrNull(history.size - 2) ?: history.lastOrNull())?.peaks
        before = if (note != null && peaks != null) Sounding(note, peaks, now, pluckedOver = true) else null
        changing = null
        history.clear()
    }

    /**
     * The pitch to go by for the frame at sample [now], which reads [all] from its [peaks], loudest first, with
     * [shown] the note until then (null for none). [without] reads the frame again with some peaks left out, unless
     * they're clearly louder now than they were.
     *
     * - The note shown, if that's what it reads. But a clear new note is taken at once, under an old one still louder.
     * - The old note only if it's louder than it was (a string left to ring only gets quieter, so it has been plucked
     *   again) or all that's left once the display has cleared. Otherwise what's heard without its peaks.
     * - A pitch that known notes are harmonics of only if it's a note of its own: see [ofItsOwn].
     * - An octave or a twelfth over the old note, if it was plucked over it and only what the two share got louder: see
     *   [Choice.over].
     * - A whole number of times the old note, as it is. The old note's peaks take in all of its, so it would be lost
     *   without them, and it only reads so once the old one has stopped.
     * - Anything else, as it reads without the old note's peaks, if it still reads at all.
     */
    fun choose(all: Pitch?, shown: Double?, peaks: List<Peak>, now: Long, without: (List<Peak>) -> Pitch?): Pitch? {
        starting = false
        under = null
        val note = shown ?: lastShown(now)
        changing?.let {
            if (note != null && !same(note, it.hz)) {
                // An octave or a twelfth from it, with no pluck, is sooner the same string misread than another.
                if (!harmonic(note, it.hz) && !harmonic(it.hz, note)) before = it
                changing = null
            }
        }
        val old = before?.takeIf { now - it.at <= RING_SECONDS * sampleRate }
        val pitch = if (all == null || note == null) all else Choice(all, shown, note, old, peaks, without).pick(now)
        if (shown != null) {
            last = shown
            lastAt = now
        }
        history.addLast(Analysis(shown, peaks))
        while (history.size > remembered) history.removeFirst()
        return pitch
    }

    private fun lastShown(now: Long) = last?.takeIf { now - lastAt <= RING_SECONDS * sampleRate }

    /** One frame's choice: [note] is the one [shown], or last shown, and [old] what was sounding before it. */
    private inner class Choice(
        val all: Pitch, val shown: Double?, val note: Double, val old: Sounding?, val peaks: List<Peak>,
        val without: (List<Peak>) -> Pitch?,
    ) {
        fun pick(now: Long): Pitch? {
            if (old != null && old.pluckedOver && same(all.hz, old.hz)) over(old)?.let {
                under = old.hz
                changing = null
                return it
            }
            if (same(all.hz, note)) {
                changing = null
                return newUnderOld() ?: all
            }
            if (old != null) {
                val isOld = same(all.hz, old.hz)
                if (isOld && (shown == null || !same(note, old.hz) && louder(old))) return all
                val pitch = leavingOut(old)
                if (isOld || same(note, old.hz) || same(pitch?.hz, note)) return pitch
            }
            // Neither the note shown nor the one before it: another, its pluck not noticed.
            if (changing == null && history.size >= remembered && history.all { same(it.shown, note) }) {
                changing = Sounding(note, history.first().peaks, now, pluckedOver = false)
            }
            val from = changing ?: return all.takeUnless { onlyShared(it) }
            return leavingOut(from)
        }

        /**
         * The note a whole number of times [s] that was plucked over it and sounds with it, or null for none. All its
         * harmonics are [s]'s too, so the two read as [s]. But a string left to ring only gets quieter: over it, the
         * harmonics the two share get louder while the others don't, where [s] plucked again raises them all.
         */
        private fun over(s: Sounding): Pitch? {
            fun at(l: List<Peak>, h: Int): Double? {
                val f = h * s.hz
                return l.filter { abs(it.hz - f) <= maxOf(1.5 * binHz, 0.01 * f) }.maxOfOrNull { it.db }
            }
            // With no peaks from before the pluck there's nothing to compare with.
            val floor = minOf(s.peaks.minOfOrNull { it.db } ?: return null, peaks.minOfOrNull { it.db } ?: return null)
            val rise = (1..HARMONICS).mapNotNull { h ->
                val then = at(s.peaks, h)
                val now = at(peaks, h)
                if (then == null && now == null) null else h to (now ?: floor) - (then ?: floor)
            }
            fun risen(of: List<Pair<Int, Double>>) = of.count { it.second > LOUDER_DB }.toDouble() / of.size
            val n = HeldNote.SLIPS.mapNotNull { n ->
                val (shared, own) = rise.partition { it.first % n == 0 }
                if (shared.size < 2 || own.size < 2) return@mapNotNull null
                val more = risen(shared) - risen(own)
                val kept = same(note, n * s.hz)
                if (more >= (if (kept) OVER_KEPT else OVER_RISEN) && (kept || risen(own) <= UNDER_RISEN)) n to more else null
            }.maxByOrNull { it.second }?.first ?: return null
            val rest = without(peaks.filter { (it.hz / s.hz).roundToInt() % n != 0 })
            return rest?.takeIf { same(it.hz, n * s.hz) } ?: Pitch(all.hz * n, all.inharmonicity * n * n, all.partials / n)
        }

        /** A clear new note, heard since a pluck under the old one still shown; null for none. */
        private fun newUnderOld(): Pitch? {
            if (old == null || !same(note, old.hz)) return null
            return without(old.peaks)?.takeIf {
                it.partials >= CLEAR_PARTIALS && !same(it.hz, old.hz) && !harmonic(it.hz, old.hz) && !harmonic(old.hz, it.hz)
            }
        }

        /** What the frame reads if [s] is still sounding in it. */
        private fun leavingOut(s: Sounding): Pitch? {
            if (harmonic(all.hz, s.hz)) return all
            val rest = without(s.peaks)?.takeUnless { onlyShared(it) }
            return when {
                same(all.hz, s.hz) || onlyShared(all, rest) -> rest
                // Only what's left of the same note with some of its harmonics out.
                rest != null && (same(rest.hz, all.hz) || harmonic(rest.hz, all.hz)) -> all
                else -> rest ?: all
            }
        }

        /** Whether [p] is no more than a pitch that notes known to be sounding, and [another], are harmonics of. */
        private fun onlyShared(p: Pitch, another: Pitch? = null): Boolean {
            val known = listOfNotNull(old?.hz, note, another?.hz)
            val over = known.filter { harmonic(it, p.hz) }
            if (over.isEmpty()) return false
            // With no more than the note shown over it, that may have been misread an octave or a twelfth up, and now read right.
            val misread = over.all { same(it, note) } && note < 3.5 * p.hz && !(old != null && old.pluckedOver && same(old.hz, note))
            return !ofItsOwn(p, known, misread)
        }

        /**
         * Whether [p] is a note of its own, though some of the [known] ones are harmonics of it: a real low note, plucked
         * after its octave, say. Then either its fundamental is among the loudest peaks, where strings that only share it
         * have nothing, or at least half of the harmonics are there that no known note has.
         *
         * If the note shown may be [p] itself, [misread] high, fewer will do, so that a weak low note isn't kept at its
         * octave: two, but not all multiples of one number, as those of one more string would be.
         */
        private fun ofItsOwn(p: Pitch, known: List<Double>, misread: Boolean): Boolean {
            val loudest = peaks.firstOrNull()?.db ?: return false
            fun near(h: Int, hz: Double) = abs(hz - h * p.hz) <= maxOf(1.5 * binHz, 0.01 * h * p.hz)
            fun heard(h: Int, within: Double) = peaks.any { it.db > loudest - within && near(h, it.hz) }
            if (heard(1, FUNDAMENTAL_DB)) return true
            val own = (1..HARMONICS).filter { h -> known.none { near(h, maxOf(1, (h * p.hz / it).roundToInt()) * it) } }
            val there = own.filter { heard(it, HARMONIC_DB) }
            return 2 * there.size >= own.size || misread && there.size >= 2 && (2..HARMONICS).none { n -> there.all { it % n == 0 } }
        }

        /** Whether [s]'s peaks are louder now, together, than when they were kept. */
        private fun louder(s: Sounding): Boolean {
            fun power(db: Double) = 10.0.pow(db / 10)
            // What a note a whole number of times it has too says nothing of it.
            val n = (note / s.hz).roundToInt().takeIf { harmonic(note, s.hz) }
            val then = s.peaks.filter { n == null || (it.hz / s.hz).roundToInt() % n != 0 }
            val now = then.sumOf { p -> peaks.firstOrNull { abs(it.hz - p.hz) <= PitchDetector.ROOM_TONE_BINS * binHz }?.let { power(it.db) } ?: 0.0 }
            return now > then.sumOf { power(it.db) } * power(LOUDER_DB)
        }
    }

    private fun same(a: Double?, b: Double?) = a != null && b != null && abs(cents(a, b)) <= PitchTracker.OUTLIER_CENTS

    /** Whether [hz] is a whole number of [of]s, two or more. */
    private fun harmonic(hz: Double, of: Double): Boolean {
        val n = (hz / of).roundToInt()
        return n >= 2 && same(hz, n * of)
    }

    companion object {
        /** How long a string is taken to ring on after the next is plucked. */
        const val RING_SECONDS = 6.0
        /** A new note under a louder old one needs this many partials. */
        const val CLEAR_PARTIALS = 5
        const val LOUDER_DB = 2.0
        /** A pitch's harmonics are looked at up to this one, for [Choice.ofItsOwn], and how far under the loudest peak they count. */
        const val HARMONICS = 13
        /**
         * For [Choice.over]: of the harmonics an octave (or a twelfth) over a ringing note shares with it, how many more must
         * be louder than of its others, as shares of each, and of its others at most. On the corpus that found over two
         * in three such notes, and next to none in a string plucked again. Once shown it needs only some of them louder.
         */
        const val OVER_RISEN = 0.6
        const val UNDER_RISEN = 0.3
        const val OVER_KEPT = 0.1
        const val HARMONIC_DB = 35.0
        const val FUNDAMENTAL_DB = 10.0
    }
}
