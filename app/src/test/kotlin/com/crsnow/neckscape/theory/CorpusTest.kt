package com.crsnow.neckscape.theory

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * Scores the tuner on real plucked notes: the corpus that tools/tuner_corpus.py builds
 * from public recordings, each note's pitch measured offline (README, "Tuner corpus").
 * Opt-in, as the corpus is a few GB that isn't in the repo:
 *
 *   ./gradlew :app:testDebugUnitTest --tests '*CorpusTest*' --rerun -Pneckscape.corpus=<dir>
 *
 * (-Pneckscape.corpus.conditions=studio,phone picks conditions; -Pneckscape.corpus.sensitivity=<dB>
 * sets the tracker's [PitchTracker.overFloorDb]; -Pneckscape.corpus.noise=<file> takes another room's
 * noise for the phone conditions, such as a WAV from the debug build's Record the microphone;
 * -Pneckscape.corpus.lead=<s> gives every note that long of its room first, time to learn the room's
 * steady tones; -Pneckscape.corpus.roomtones=ignore sets [PitchTracker.ignoreRoomTones]; -Pneckscape.corpus.swiftf0=off
 * leaves out SwiftF0's opinion, .vetoearly=<p> and .veto=<p> set how sure it must be, .confirm=1 sets
 * [PitchTracker.confirmRelief]; .every=<n> takes every nth note only, and .notes=<text> those with it in their name.)
 *
 * Each note goes through a fresh [PitchTracker] set for its instrument, under each
 * [Condition], and every reading is compared with the measured pitch of the audio it
 * came from. The report is printed and written to <dir>/results/.
 *
 * Given a run of tools/phone_run.py instead (its prepared/ has played.txt), the notes are
 * as a phone heard them over a speaker: `as-heard` replays them as recorded, and `live`
 * scores what the app itself showed meanwhile (live.tsv, set for the instrument it was on).
 */
class CorpusTest {
    private companion object {
        /** A strobe window: 11 hops, about half a second. */
        const val STROBE_WINDOW = 11
        /** How clearly a band must be drawn, all through a window, for the window to count. */
        const val STROBE_CLEAR = 0.5
        /** A string retuned between two plucks: how far up, and how long after the second it's scored. */
        const val RETUNE_CENTS = 20.0
        const val REPLUCK_SECONDS = 1.5
        /** A peg turned while its string sounds: as fast as anyone tunes. */
        const val TURN_CENTS = 300.0
    }

    private val rate = 44100
    private val hop = PitchTracker.HOP
    private val sensitivity = System.getProperty("neckscape.corpus.sensitivity")?.toDouble()
    private val leadSeconds = System.getProperty("neckscape.corpus.lead")?.toDouble()
    private val ignoreRoomTones = System.getProperty("neckscape.corpus.roomtones") == "ignore"
    private val secondOpinion = System.getProperty("neckscape.corpus.swiftf0") != "off"
    private val vetoEarly = System.getProperty("neckscape.corpus.vetoearly")?.toDouble()
    private val veto = System.getProperty("neckscape.corpus.veto")?.toDouble()
    private val confirmRelief = System.getProperty("neckscape.corpus.confirm") == "1"
    /** Every nth note only, or those with one of these in their name, for a quick look: the full corpus takes minutes. */
    private val every = System.getProperty("neckscape.corpus.every")?.toInt() ?: 1
    private val named = System.getProperty("neckscape.corpus.notes")?.split(",") ?: listOf("")
    private fun some(notes: List<Note>) = notes.filter { n -> named.any { it in n.id } }.filterIndexed { i, _ -> i % every == 0 }

    data class Note(
        val id: String, val split: String, val source: String, val instrument: String, val lowestHz: Double,
        val labelMidi: Int, val refHz: Double, val bandLow: Double, val bandHigh: Double, val ambiguous: Boolean,
        val onset: Double, val contourT0: Double, val contourDt: Double, val contour: DoubleArray,
    ) {
        val group get() = "$source $instrument"
    }

    /** How a note reaches the tuner; [lead]: a second of silence before it (a phone's recording has its room instead). */
    data class Condition(val name: String, val levelDbfs: Double?, val micHz: Double?, val noise: Boolean, val lead: Boolean = true)

    private val conditions = listOf(
        // As recorded: a studio mic, the recording's own level and room.
        Condition("studio", null, null, false),
        // A phone at arm's length: bass rolled off below 100 Hz (an assumption, not measured),
        // the note's loudest 50 ms at -35 dBFS, over the 8 Pro's own recorded room noise.
        Condition("phone", -35.0, 100.0, true),
        // The same, quieter: about where this afternoon's speaker tests reached the phone.
        Condition("phone-quiet", -50.0, 100.0, true),
    )

    @Test
    fun corpus() {
        val dir = System.getProperty("neckscape.corpus")?.let { File(it, "prepared") }
        assumeTrue("no corpus given (-Pneckscape.corpus=<dir>)", dir != null && File(dir, "manifest.tsv").exists())
        dir!!
        val notes = some(load(dir))
        val noise = (System.getProperty("neckscape.corpus.noise")?.let(::File) ?: File(dir.parentFile, "noise-8pro.f32"))
            .takeIf { it.exists() }?.let { if (it.extension.equals("wav", ignoreCase = true)) readWav(it) else readF32(it) }
        val only = System.getProperty("neckscape.corpus.conditions")?.split(",")?.toSet()
        val out = File(dir.parentFile, "results").apply { mkdirs() }
        val report = StringBuilder()
        val played = File(dir, "played.txt").takeIf { it.exists() }?.readLines()
            ?.mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }?.toMap()
        val conditions = if (played == null) this.conditions else listOf(Condition("as-heard", null, null, false, lead = false))
        if (played != null) {
            report.append("A phone run: ${played.entries.joinToString(", ") { "${it.key} ${it.value}" }}\n\n")
            val live = loadLive(dir)
            val lowest = played.getValue("app_lowest_hz").toDouble()
            val results = notes.mapNotNull { n -> live[n.id]?.let { score(n.copy(lowestHz = lowest), it, readF32(File(dir, "notes/${n.id}.f32"))) } }
            val c = Condition("live (the app, set for ${played["app_instrument"]})", null, null, false, lead = false)
            report.append(summary(c, results)).append('\n')
            File(out, "live.tsv").writeText(perNote(results))
        }
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        try {
            for (c in conditions) {
                if (only != null && c.name !in only) continue
                if (c.noise && noise == null) continue
                val results = pool.invokeAll(notes.map { n -> java.util.concurrent.Callable { run(dir, n, c, noise) } }).map { it.get() }
                report.append(summary(c, results)).append('\n')
                File(out, "${c.name}.tsv").writeText(perNote(results))
                File(out, "${c.name}-early.tsv").writeText(earlyReadings(results))
                File(out, "${c.name}-wrong.tsv").writeText(wrongReadings(results))
            }
        } finally {
            pool.shutdown()
        }
        File(out, "report.txt").writeText(report.toString())
        println(report)
    }

    // ---------------------------------------------------------------- the strobe

    /**
     * Scores the [Strobe] (-Pneckscape.corpus.strobe=<cents>, the target that far above each note's measured
     * pitch: 0 to tune to it exactly). Each note goes through a tracker and a strobe as in the app, and every
     * half second (stepping a quarter) where the note band is drawn clearly is a window: the pitch its drift
     * says over the window against the pitch measured there. Beside it, the plain 1st partial's band where
     * that's drawn clearly, and the needle's readings over the same windows. Written to results/strobe.txt.
     */
    @Test
    fun strobe() {
        val offset = System.getProperty("neckscape.corpus.strobe")?.toDouble()
        assumeTrue("strobe scoring is opt-in (-Pneckscape.corpus.strobe=<cents>)", offset != null)
        val dir = System.getProperty("neckscape.corpus")?.let { File(it, "prepared") }
        assumeTrue("no corpus given (-Pneckscape.corpus=<dir>)", dir != null && File(dir, "manifest.tsv").exists())
        dir!!
        val notes = load(dir).filter { !it.ambiguous }
        val room = (System.getProperty("neckscape.corpus.noise")?.let(::File) ?: File(dir.parentFile, "noise-8pro.f32"))
            .takeIf { it.exists() }?.let { if (it.extension.equals("wav", ignoreCase = true)) readWav(it) else readF32(it) }
        val only = System.getProperty("neckscape.corpus.conditions")?.split(",")?.toSet()
        val out = File(dir.parentFile, "results").apply { mkdirs() }
        val report = StringBuilder("Strobe: target ${offset!!} cents above each note's measured pitch; windows of ${STROBE_WINDOW} hops\n\n")
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        try {
            for (c in conditions) {
                if (only != null && c.name !in only) continue
                if (c.noise && room == null) continue
                val runs = pool.invokeAll(notes.map { n -> java.util.concurrent.Callable { strobeRun(dir, n, c, room, offset) } }).map { it.get() }
                report.append(strobeSummary(c, runs)).append('\n')
            }
        } finally {
            pool.shutdown()
        }
        File(out, "strobe.txt").writeText(report.toString())
        println(report)
    }

    /** Each window's error in cents (NaN where not shown): the note band's, the 1st partial's band's, the needle's. */
    private class StrobeRun(val note: Note, val windows: Int, val noteBand: DoubleArray, val firstBand: DoubleArray, val needle: DoubleArray,
                            val trusts: List<DoubleArray> = emptyList())

    /**
     * Extra note bands to score: trust[:first-alone dB] each (-Pneckscape.corpus.strobetrust=1,1:20,…), setting
     * [Strobe.stiffnessTrust] and [Strobe.firstAloneDb].
     */
    private val strobeTrusts = System.getProperty("neckscape.corpus.strobetrust")?.split(",")?.map { it.trim() } ?: emptyList()

    private fun strobeRun(dir: File, n: Note, c: Condition, room: FloatArray?, offset: Double): StrobeRun {
        val clip = readF32(File(dir, "notes/${n.id}.f32"))
        val (x, lead) = signal(n, c, room, clip)
        val tracker = trackerFor(n)
        val target = n.refHz * 2.0.pow(offset / 1200)
        val strobe = Strobe(rate)
        strobe.targetHz = target
        strobe.noise = tracker::noiseDb
        val extra = strobeTrusts.map { tr ->
            Strobe(rate).apply {
                targetHz = target; noise = tracker::noiseDb
                stiffnessTrust = tr.substringBefore(':').toDouble()
                firstAloneDb = tr.substringAfter(':', "").toDoubleOrNull() ?: Double.POSITIVE_INFINITY
            }
        }
        val extraPhase = extra.map { ArrayList<Double>() }
        val extraClear = extra.map { ArrayList<Double>() }
        val t = ArrayList<Double>()
        val notePhase = ArrayList<Double>()
        val noteClear = ArrayList<Double>()
        val firstPhase = ArrayList<Double>()
        val firstClear = ArrayList<Double>()
        val readings = ArrayList<Reading>()
        var i = 0
        while (i + hop <= x.size) {
            val block = x.copyOfRange(i, i + hop)
            tracker.feed(block)
            strobe.stiffness = tracker.stiffnessAt(target)
            strobe.feed(block)
            for ((e, s) in extra.withIndex()) {
                s.stiffness = strobe.stiffness
                s.feed(block)
                extraPhase[e] += s.view!!.note.phase
                extraClear[e] += s.view!!.note.clarity
            }
            i += hop
            val time = (i - lead).toDouble() / rate
            val v = strobe.view!!
            t += time
            notePhase += v.note.phase
            noteClear += v.note.clarity
            firstPhase += v.bands[0].phase
            firstClear += v.bands[0].clarity
            readings += Reading(time, tracker.hz, tracker.sure)
        }
        val frame = PitchDetector.frameFor(n.lowestHz).toDouble() / rate
        val from = n.onset + frame + 2.0 * hop / rate
        val lastValid = n.contour.indices.lastOrNull { !n.contour[it].isNaN() }?.let { n.contourT0 + it * n.contourDt }
            ?: return StrobeRun(n, 0, DoubleArray(0), DoubleArray(0), DoubleArray(0), extra.map { DoubleArray(0) })
        // The strobe's filters are this late: its phase over a window is the sound's a little earlier.
        val late = Strobe.STAGES / (2 * Math.PI * Strobe.LOWPASS_HZ)
        val noteErr = ArrayList<Double>()
        val firstErr = ArrayList<Double>()
        val needleErr = ArrayList<Double>()
        val extraErr = extra.map { ArrayList<Double>() }
        var j1 = t.indexOfFirst { it >= from }
        while (j1 >= 0 && j1 + STROBE_WINDOW < t.size && t[j1 + STROBE_WINDOW] <= lastValid) {
            val j2 = j1 + STROBE_WINDOW
            val ref = reference(n, t[j1] - late, t[j2] - late)
            fun band(phase: List<Double>, clear: List<Double>): Double {
                if (ref == null || (j1..j2).any { clear[it] < STROBE_CLEAR }) return Double.NaN
                return bandError(n, target + (phase[j2] - phase[j1]) / (t[j2] - t[j1]), ref)
            }
            noteErr += band(notePhase, noteClear)
            firstErr += band(firstPhase, firstClear)
            for (e in extra.indices) extraErr[e] += band(extraPhase[e], extraClear[e])
            val errs = (j1..j2).mapNotNull { k ->
                val r = readings[k]
                val rr = reference(n, r.t - frame - 2.0 * hop / rate, r.t) ?: return@mapNotNull null
                r.hz?.let { bandError(n, it, rr) }
            }.sorted()
            needleErr += errs.getOrNull(errs.size / 2) ?: Double.NaN
            j1 += STROBE_WINDOW / 2
        }
        return StrobeRun(n, noteErr.size, noteErr.toDoubleArray(), firstErr.toDoubleArray(), needleErr.toDoubleArray(),
            extraErr.map { it.toDoubleArray() })
    }

    private fun strobeSummary(c: Condition, runs: List<StrobeRun>): String {
        val sb = StringBuilder("== ${c.name}: ${runs.size} notes, ${runs.sumOf { it.windows }} windows\n")
        sb.append("%-22s %7s | %-34s | %-34s | %-34s".format("", "", "note band", "1st partial's band", "needle"))
        for (tr in strobeTrusts) sb.append(" | %-34s".format("note band, trust $tr"))
        sb.append("\n%-22s %7s | %s | %s | %s".format("", "windows", head(), head(), head()))
        for (tr in strobeTrusts) sb.append(" | ").append(head())
        sb.append("\n")
        fun row(name: String, rs: List<StrobeRun>) {
            val w = rs.sumOf { it.windows }
            sb.append("%-22s %7d | %s | %s | %s\n".format(name, w,
                cells(rs.flatMap { it.noteBand.asList() }, w), cells(rs.flatMap { it.firstBand.asList() }, w),
                cells(rs.flatMap { it.needle.asList() }, w)))
            sb.setLength(sb.length - 1)
            for (e in strobeTrusts.indices) sb.append(" | ").append(cells(rs.flatMap { it.trusts[e].asList() }, w))
            sb.append("\n")
        }
        for ((g, rs) in runs.groupBy { it.note.group }.toSortedMap()) row(g, rs)
        row("all (dev)", runs.filter { it.note.split == "dev" })
        row("all (check)", runs.filter { it.note.split == "check" })
        return sb.toString()
    }

    private fun head() = "%5s %5s %5s %5s %5s %5s".format("shown", "≤.5c", "≤1c", "≤3c", "med", "p90")

    /** Of [windows]: the share shown, of those the shares within ½, 1 and 3 cents, and the median and 90th percentile |error|. */
    private fun cells(errors: List<Double>, windows: Int): String {
        val e = errors.filter { !it.isNaN() }.map { abs(it) }.sorted()
        if (e.isEmpty()) return "%5s %5s %5s %5s %5s %5s".format("0.0", "-", "-", "-", "-", "-")
        fun pct(k: Int) = "%5.1f".format(100.0 * k / e.size)
        return "%5.1f %s %s %s %5.2f %5.2f".format(100.0 * e.size / windows, pct(e.count { it <= 0.5 }), pct(e.count { it <= 1 }),
            pct(e.count { it <= 3 }), e[e.size / 2], e[((e.size - 1) * 0.9).toInt()])
    }

    // ---------------------------------------------------------------- plucked again

    /** One note, [hz], plucked while [old] rings, heard by the tuner: times in s from its pluck, null for never. [wrong] is any reading that was neither's. */
    private class Replucked(
        val note: Note, val old: Double, val hz: Double, val caught: Boolean, val shown: Double?, val settle: Double?, val wrong: List<Double>,
    )

    /** What's played after a note, by name (-Pneckscape.corpus.kinds=<name,…>, all unless given). */
    private enum class Kind(
        /** Semitones from the first note to the next: the first of these the corpus has. */
        val steps: (Note) -> List<Int> = { listOf(0) },
        /** The first note stops as the next is plucked, as on one string. */
        val stops: Boolean = false,
    ) {
        /** The same string again, its peg turned [RETUNE_CENTS] up meanwhile. */
        RETUNE(stops = true),
        /** The next string, up or else down, over the first. */
        NEXT({ nextString(it) }),
        /** The next string, then the first again over both: the last is scored. */
        BACK({ nextString(it) }),
        /** A string a major third away over the first, as a guitar's G and B are. */
        THIRD({ listOf(4, -4) }),
        /** The other string of a pair an octave apart over the first, as a 12-string's low ones are. */
        PAIR({ listOf(12) }),
        /** The same two, the low one over the high. */
        UNDER({ listOf(-12) }),
        /** A string a twelfth up over the first, as a guitar's B over its low E. */
        OVER({ listOf(19) }),
        /** The same string again at the same pitch, by another pluck where the corpus has one. */
        AGAIN(stops = true),
        STOPPED({ nextString(it) }, stops = true),
        /** A string and its harmonics, one after the other. */
        OCTAVE({ listOf(12) }, stops = true),
        DOWN({ listOf(-12) }, stops = true),
        TWELFTH({ listOf(19) }, stops = true),
        /** No pluck: the first note's peg turned [TURN_CENTS] up, or down, over a second. */
        TIGHTEN, LOOSEN;

        companion object {
            fun nextString(n: Note) = (if (n.instrument in setOf("violin", "viola", "cello")) 7 else 5).let { listOf(it, -it) }
        }
    }

    /**
     * Scores what's played while a note still rings, as when tuning (-Pneckscape.corpus.repluck=<s,…>, how long after
     * its pluck): see [Kind]. Whether the tracker saw the pluck start; how soon the reading was the new note's (nearer
     * it than the old, within 50 cents) and settled (within 3 cents, for 0.3 s); and how many showed any reading that
     * was neither note's, or the old one's again. For a peg turned, from when it stops: how soon the reading is the
     * note's, and settled (within 8 cents), and how many showed anything not the string's own in the last 0.45 s. In
     * the phone's condition unless -Pneckscape.corpus.conditions says otherwise. Written to results/repluck.txt, or
     * the file in -Pneckscape.corpus.out.
     */
    @Test
    fun replucks() {
        val delays = System.getProperty("neckscape.corpus.repluck")?.split(",")?.map { it.toDouble() }
        val dir = System.getProperty("neckscape.corpus")?.let { File(it, "prepared") }
        assumeTrue("no re-plucks asked for (-Pneckscape.corpus.repluck=<s>)", delays != null && dir != null && File(dir, "manifest.tsv").exists())
        val notes = load(dir!!).filter { !it.ambiguous }
        val at = notes.groupBy { Triple(it.group, it.split, it.labelMidi) }
        val noise = (System.getProperty("neckscape.corpus.noise")?.let(::File) ?: File(dir.parentFile, "noise-8pro.f32"))
            .takeIf { it.exists() }?.let { if (it.extension.equals("wav", ignoreCase = true)) readWav(it) else readF32(it) }
        val only = System.getProperty("neckscape.corpus.conditions")?.split(",")?.toSet() ?: setOf("phone")
        val kinds = System.getProperty("neckscape.corpus.kinds")?.split(",")?.map { Kind.valueOf(it.uppercase()) } ?: Kind.entries
        val report = StringBuilder()
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        try {
            for (c in conditions.filter { it.name in only && !(it.noise && noise == null) }) for (kind in kinds) for (delay in delays!!) {
                val results = pool.invokeAll(some(notes).map { n ->
                    java.util.concurrent.Callable {
                        val next = kind.steps(n).firstNotNullOfOrNull { step ->
                            if (step == 0 && kind != Kind.AGAIN) n else at[Triple(n.group, n.split, n.labelMidi + step)]?.let { it[Math.floorMod(n.id.hashCode(), it.size)] }
                        }
                        next?.let { if (kind == Kind.TIGHTEN || kind == Kind.LOOSEN) turned(dir, n, kind, delay, c, noise) else repluck(dir, n, it, kind, delay, c, noise) }
                    }
                }).mapNotNull { it.get() }
                report.append("== ${c.name}, ${kind.name.lowercase()} after $delay s: ${results.size} notes\n")
                report.append("%-22s %5s %7s   %5s %5s   %5s %5s %6s   %6s\n".format("", "notes", "caught%", "shown", "p90", "settl", "p90", "never%", "wrong%"))
                for ((g, rs) in results.groupBy { it.note.group }.toSortedMap()) report.append(replucked(g, rs))
                for (split in listOf("dev", "check")) report.append(replucked("all ($split)", results.filter { it.note.split == split }))
                report.append(repluckedWrong(results)).append('\n')
            }
        } finally {
            pool.shutdown()
        }
        val out = System.getProperty("neckscape.corpus.out")?.let(::File) ?: File(dir.parentFile, "results/repluck.txt")
        out.absoluteFile.parentFile.mkdirs()
        out.writeText(report.toString())
        println(report)
    }

    private fun replucked(name: String, rs: List<Replucked>): String {
        fun q(v: List<Double>, p: Double) = if (v.isEmpty()) "    -" else "%5.2f".format(v.sorted()[((v.size - 1) * p).toInt()])
        fun pct(k: Int) = if (rs.isEmpty()) "-" else "%.1f".format(100.0 * k / rs.size)
        val shown = rs.mapNotNull { it.shown }
        val settled = rs.mapNotNull { it.settle }
        return "%-22s %5d %7s   %s %s   %s %s %6s   %6s\n".format(name, rs.size, pct(rs.count { it.caught }), q(shown, 0.5), q(shown, 0.9),
            q(settled, 0.5), q(settled, 0.9), pct(rs.count { it.settle == null }), pct(rs.count { it.wrong.isNotEmpty() }))
    }

    /** The notes with wrong readings, each with a few of them. */
    private fun repluckedWrong(rs: List<Replucked>) = rs.filter { it.wrong.isNotEmpty() }.sortedBy { it.note.id }.joinToString("") { r ->
        val heard = r.wrong.map { "%.1f".format(it) }.distinct().take(4)
        "  %-48s %7.2f, then %7.2f Hz  %2d wrong, e.g. %s\n".format(r.note.id, r.old, r.hz, r.wrong.size, heard.joinToString(" "))
    }

    /** A note in a mix, its pluck at sample [at], [gain] times as loud and [ratio] times as high, stopped at [until]. */
    private class Pluck(val note: Note, val clip: FloatArray, val at: Int, val gain: Double = 1.0, val ratio: Double = 1.0, val until: Int = Int.MAX_VALUE)

    /** The [plucks] together. Each after the first fades in, and one that's stopped out, over 5 ms: a cut would click, which a pluck needn't. */
    private fun mix(plucks: List<Pluck>, length: Int): FloatArray {
        val fade = rate / 200
        return FloatArray(length) { i ->
            var v = 0.0
            for (p in plucks) {
                val from = p.note.onset * rate + (i - p.at) * p.ratio
                val k = from.toInt()
                if (from < 0 || k + 1 >= p.clip.size) continue
                val rising = if (p === plucks.first()) 1.0 else ((i - p.at).toDouble() / fade + 1).coerceIn(0.0, 1.0)
                val falling = ((p.until - i).toDouble() / fade).coerceIn(0.0, 1.0)
                v += (p.clip[k] + (p.clip[k + 1] - p.clip[k]) * (from - k)) * p.gain * rising * falling
            }
            v.toFloat()
        }
    }

    /** [second] played [delay] s after [first], as loud, in the way of [kind]; null if [first]'s clip ends before then. */
    private fun repluck(dir: File, first: Note, second: Note, kind: Kind, delay: Double, c: Condition, noise: FloatArray?): Replucked? {
        val one = readF32(File(dir, "notes/${first.id}.f32"))
        val from = (first.onset * rate).toInt()
        val step = (delay * rate).toInt()
        if (from + (if (kind == Kind.BACK) 2 else 1) * step + rate / 10 > one.size) return null
        val two = readF32(File(dir, "notes/${second.id}.f32"))
        val gain = if (first === second) 1.0 else 10.0.pow((loudestDbfs(one, from) - loudestDbfs(two, (second.onset * rate).toInt())) / 20)
        val ratio = if (kind == Kind.RETUNE) 2.0.pow(RETUNE_CENTS / 1200) else 1.0
        val plucks = mutableListOf(
            Pluck(first, one, from, until = if (kind.stops) from + step else Int.MAX_VALUE),
            Pluck(second, two, from + step, gain, ratio),
        )
        if (kind == Kind.BACK) plucks += Pluck(first, one, from + 2 * step)
        val last = plucks.last()
        val (heard, before) = signal(first, c, noise, mix(plucks, last.at + (REPLUCK_SECONDS * rate).toInt()))
        val pluck = last.at.toDouble() / rate
        val tracker = trackerFor(first)
        val readings = ArrayList<Reading>()
        var caught = false
        tracker.onFrame = { f -> if (f.onset && (f.sample - before).toDouble() / rate in pluck..pluck + 0.25) caught = true }
        for (i in hop..heard.size step hop) {
            tracker.feed(heard.copyOfRange(i - hop, i))
            readings += Reading((i - before).toDouble() / rate, tracker.hz, tracker.sure)
        }
        // The new note's error by the pitch measured in its own clip, at the same time after its pluck.
        val new = last.note
        val frame = PitchDetector.frameFor(first.lowestHz).toDouble() / rate + 2.0 * hop / rate
        val errors = readings.filter { it.t >= pluck }.mapNotNull { r ->
            val t = new.onset + (r.t - pluck) * ratio
            reference(new, t - frame * ratio, t)?.let { ref -> r to r.hz?.let { hz -> bandError(new, hz / ratio, ref) } }
        }
        val oldHz = plucks[plucks.size - 2].note.refHz
        val newHz = new.refHz * ratio
        val shown = errors.firstOrNull { (r, e) -> e != null && abs(e) <= 50 && abs(cents(r.hz!!, newHz)) < abs(cents(r.hz, oldHz)) }?.first?.t
        val settle = errors.indices.firstOrNull { k ->
            val t = errors[k].first.t
            errors.drop(k).takeWhile { it.first.t <= t + 0.3 }.all { e -> e.second?.let { abs(it) <= 3 } == true }
        }?.let { errors[it].first.t - pluck }
        val wrong = errors.filter { (r, e) ->
            e != null && abs(e) > 50 && (shown != null && r.t > shown || abs(cents(r.hz!!, oldHz)) > 50)
        }.map { it.first.hz!! }
        return Replucked(first, oldHz, newHz, caught, shown?.let { it - pluck }, settle, wrong)
    }

    /** [n] with its peg turned over a second, from [delay] s after its pluck; null if its clip ends before it's done. */
    private fun turned(dir: File, n: Note, kind: Kind, delay: Double, c: Condition, noise: FloatArray?): Replucked? {
        val clip = readF32(File(dir, "notes/${n.id}.f32"))
        val turn = if (kind == Kind.TIGHTEN) TURN_CENTS else -TURN_CENTS
        val from = ((n.onset + delay) * rate).toInt()
        val length = from + (REPLUCK_SECONDS * rate).toInt()
        /** How far it has been turned at sample [i], in cents. */
        fun at(i: Int) = turn * ((i - from).toDouble() / rate).coerceIn(0.0, 1.0)
        if (length * 2.0.pow(maxOf(turn, 0.0) / 1200) > clip.size) return null
        var p = 0.0
        val x = FloatArray(length) { i ->
            val k = p.toInt()
            (clip[k] + (clip[k + 1] - clip[k]) * (p - k).toFloat()).also { p += 2.0.pow(at(i) / 1200) }
        }
        val (heard, before) = signal(n, c, noise, x)
        val tracker = trackerFor(n)
        val wrong = ArrayList<Double>()
        var shown: Double? = null
        var settle: Double? = null
        for (i in hop..heard.size step hop) {
            tracker.feed(heard.copyOfRange(i - hop, i))
            val hz = tracker.hz ?: continue
            if (i - before < from) continue
            val off = cents(hz, n.refHz)
            val now = at(i - before)
            val then = at(i - before - (0.45 * rate).toInt())
            if (off < minOf(now, then) - 50 || off > maxOf(now, then) + 50) wrong += hz
            val done = (i - before - from).toDouble() / rate - 1
            if (done <= 0) continue
            if (shown == null && abs(off - turn) <= 50) shown = done
            if (settle == null && abs(off - turn) <= 8 && tracker.sure) settle = done
        }
        return Replucked(n, n.refHz, n.refHz * 2.0.pow(turn / 1200), false, shown, settle, wrong)
    }

    // ---------------------------------------------------------------- running

    /** [sure]: whether the tracker called it settled (null where unknown: an older app's log). */
    class Reading(val t: Double, val hz: Double?, val sure: Boolean? = null)

    /** [faded]: for each scored reading, how many dB the note had fallen from its loudest. */
    class Result(
        val note: Note, val readings: List<Reading>, val scored: List<Double?>, val early: List<Double?>, val settle: Double?,
        val faded: List<Double> = emptyList(), val wrong: List<Triple<Double, Double, Double>> = emptyList(),
        val sure: List<Boolean?> = emptyList(),
    )

    private fun run(dir: File, n: Note, c: Condition, noise: FloatArray?): Result {
        val clip = readF32(File(dir, "notes/${n.id}.f32"))
        val (x, lead) = signal(n, c, noise, clip)
        val tracker = trackerFor(n)
        val readings = ArrayList<Reading>()
        var i = 0
        while (i + hop <= x.size) {
            tracker.feed(x.copyOfRange(i, i + hop))
            i += hop
            readings += Reading((i - lead).toDouble() / rate, tracker.hz, tracker.sure)
        }
        return score(n, readings, clip)
    }

    /** The note as the tuner hears it under [c], with its lead-in: the samples, and how many lead in. */
    private fun signal(n: Note, c: Condition, noise: FloatArray?, clip: FloatArray): Pair<FloatArray, Int> {
        // A second of the recording's own room first (the sound before the pluck, played back and forth),
        // so the tracker starts from the quiet it would have been listening to, not from digital silence.
        val lead = leadSeconds?.let { (it * rate).toInt() } ?: if (c.lead) rate else 0
        val room = ((n.onset - 0.05) * rate).toInt().coerceIn(1, clip.size)
        val x = FloatArray(lead + clip.size)
        val gain = c.levelDbfs?.let { 10.0.pow((it - loudestDbfs(clip, (n.onset * rate).toInt())) / 20) } ?: 1.0
        val mic = c.micHz?.let { Biquad.highPass(it, rate) }
        for (i in x.indices) {
            val raw = if (i >= lead) clip[i - lead] else (i % (2 * room)).let { k -> clip[if (k < room) k else 2 * room - 1 - k] }
            val s = (raw * gain).toFloat()
            x[i] = mic?.invoke(s) ?: s
        }
        if (c.noise && noise != null) {
            val offset = Math.floorMod(n.id.hashCode(), noise.size)
            for (i in x.indices) x[i] += noise[(offset + i) % noise.size]
        }
        return x to lead
    }

    private fun trackerFor(n: Note) = PitchTracker(rate, n.lowestHz).apply {
        sensitivity?.let { overFloorDb = it }
        ignoreRoomTones = this@CorpusTest.ignoreRoomTones
        secondOpinion = this@CorpusTest.secondOpinion
        vetoEarly?.let { vetoEarlyConfidence = it }
        veto?.let { vetoConfidence = it }
        confirmRelief = this@CorpusTest.confirmRelief
    }

    /** Each reading's error in cents from the measured pitch, null for no reading; early ones apart. */
    private fun score(n: Note, readings: List<Reading>, clip: FloatArray): Result {
        val loudest = loudestDbfs(clip, (n.onset * rate).toInt())
        val frame = PitchDetector.frameFor(n.lowestHz).toDouble() / rate
        // The readings count once a whole frame of the note is in, plus two hops of steadying;
        // the reference is the measured pitch over the audio the reading came from.
        val from = n.onset + frame + 2.0 * hop / rate
        val lastValid = n.contour.indices.lastOrNull { !n.contour[it].isNaN() }?.let { n.contourT0 + it * n.contourDt } ?: return Result(n, readings, emptyList(), emptyList(), null)
        val scored = ArrayList<Double?>()
        val sure = ArrayList<Boolean?>()
        val faded = ArrayList<Double>()
        val early = ArrayList<Double?>()
        val errors = ArrayList<Pair<Double, Double?>>()
        for (r in readings) {
            if (r.t < n.onset || r.t > lastValid) continue
            val ref = reference(n, r.t - frame - 2.0 * hop / rate, r.t) ?: continue
            val err = r.hz?.let { bandError(n, it, ref) }
            errors += r.t to err
            if (r.t < from) early += err else {
                scored += err
                sure += r.sure
                val end = (r.t * rate).toInt().coerceIn(2205, clip.size)
                faded += loudest - levelDbfs(clip, end - 2205, end)
            }
        }
        // Settled: the first reading within 3 cents with every one in the next 0.3 s too.
        val settle = errors.indices.firstOrNull { k ->
            val t = errors[k].first
            errors.drop(k).takeWhile { it.first <= t + 0.3 }.all { e -> e.second?.let { abs(it) <= 3 } == true }
        }?.let { errors[it].first - n.onset }
        // Every wrong reading: when, as a ratio to the note, and how far the note had faded by then.
        val wrong = readings.filter { r -> r.t >= n.onset && r.hz != null && abs(cents(r.hz, n.refHz)) > 50 }.map { r ->
            val end = (r.t * rate).toInt().coerceIn(2205, clip.size)
            Triple(r.t - n.onset, r.hz!! / n.refHz, loudest - levelDbfs(clip, end - 2205, end))
        }
        return Result(n, readings, scored, early, settle, faded, wrong, sure)
    }

    private fun levelDbfs(x: FloatArray, from: Int, to: Int): Double {
        var s = 0.0
        for (j in from until to) s += x[j].toDouble() * x[j]
        return 10 * log10(s / (to - from) + 1e-24)
    }

    private fun reference(n: Note, from: Double, to: Double): Double? {
        val values = ArrayList<Double>()
        var k = max(0, ((from - n.contourT0) / n.contourDt).toInt())
        while (k < n.contour.size && n.contourT0 + k * n.contourDt <= to) {
            if (!n.contour[k].isNaN()) values += n.contour[k]
            k++
        }
        return values.sorted().getOrNull(values.size / 2)
    }

    /** Cents outside the note's band (the upper series to where its lowest partials put it), 0 inside. */
    private fun bandError(n: Note, hz: Double, ref: Double): Double {
        val c = cents(hz, ref)
        return when {
            c < n.bandLow -> c - n.bandLow
            c > n.bandHigh -> c - n.bandHigh
            else -> 0.0
        }
    }

    private fun loudestDbfs(x: FloatArray, from: Int): Double {
        val w = 2205
        var best = 0.0
        var i = from
        while (i + w <= x.size) {
            var s = 0.0
            for (j in i until i + w) s += x[j].toDouble() * x[j]
            best = max(best, s / w)
            i += w / 2
        }
        return 10 * log10(best + 1e-24)
    }

    // ---------------------------------------------------------------- reporting

    private class Tally {
        var notes = 0
        var readings = 0
        var good = 0
        var near = 0
        var off = 0
        var wrong = 0
        var blank = 0
        var early = 0
        var earlyWrong = 0
        var notesWithWrong = 0
        val settles = ArrayList<Double>()
        var never = 0
        /** Scored readings the tracker called settled, and unsettled: [count, within 3 cents, wrong]. */
        val sure = IntArray(3)
        val unsure = IntArray(3)

        fun add(r: Result) {
            notes++
            var anyWrong = false
            for ((k, e) in r.scored.withIndex()) {
                r.sure.getOrNull(k)?.let { s ->
                    if (e != null) (if (s) sure else unsure).let { a ->
                        a[0]++
                        if (abs(e) <= 3) a[1]++
                        if (abs(e) > 50) a[2]++
                    }
                }
                readings++
                when {
                    e == null -> blank++
                    abs(e) <= 3 -> good++
                    abs(e) <= 10 -> near++
                    abs(e) <= 50 -> off++
                    else -> { wrong++; anyWrong = true }
                }
            }
            for (e in r.early) {
                early++
                if (e != null && abs(e) > 50) { earlyWrong++; anyWrong = true }
            }
            if (anyWrong) notesWithWrong++
            if (r.settle != null) settles += r.settle else never++
        }

        fun pct(k: Int, of: Int) = if (of == 0) "    -" else "%5.1f".format(100.0 * k / of)

        fun row(name: String): String {
            val s = settles.sorted()
            fun q(p: Double) = if (s.isEmpty()) "   -" else "%4.2f".format(s[((s.size - 1) * p).toInt()])
            return "%-26s %5d %s %s %s %s %s   %s %s   %s %s %s".format(
                name, notes, pct(good, readings), pct(near, readings), pct(off, readings), pct(wrong, readings), pct(blank, readings),
                pct(earlyWrong, early), pct(notesWithWrong, notes), q(0.5), q(0.9), pct(never, notes),
            )
        }
    }

    private fun summary(c: Condition, results: List<Result>): String {
        val sb = StringBuilder()
        sb.append("== ${c.name}: ${results.size} notes\n")
        sb.append("%-26s %5s %5s %5s %5s %5s %5s   %5s %5s   %4s %4s %5s\n".format(
            "", "notes", "≤3c", "≤10c", "≤50c", "wrong", "blank", "early", "notes", "set", "tle", "never"))
        sb.append("%-26s %5s %5s %5s %5s %5s %5s   %5s %5s   %4s %4s %5s\n".format(
            "", "", "%", "%", "%", "%", "%", "wrong", "wrong", "med", "p90", "%"))
        val clear = results.filter { !it.note.ambiguous }
        for ((g, rs) in clear.groupBy { it.note.group }.toSortedMap()) sb.append(Tally().apply { rs.forEach(::add) }.row(g)).append('\n')
        for (split in listOf("dev", "check")) sb.append(Tally().apply { clear.filter { it.note.split == split }.forEach(::add) }.row("all ($split)")).append('\n')
        Tally().apply { clear.forEach(::add) }.takeIf { it.sure[0] + it.unsure[0] > 0 }?.let { t ->
            sb.append("settled readings %s%%: within 3c %s%%, wrong %s%%; unsettled: within 3c %s%%, wrong %s%%\n".format(
                t.pct(t.sure[0], t.sure[0] + t.unsure[0]).trim(), t.pct(t.sure[1], t.sure[0]).trim(), t.pct(t.sure[2], t.sure[0]).trim(),
                t.pct(t.unsure[1], t.unsure[0]).trim(), t.pct(t.unsure[2], t.unsure[0]).trim()))
        }
        // Where the wrong readings come: how far the note had faded from its loudest.
        val edges = listOf(10.0, 20.0, 30.0, 40.0, Double.MAX_VALUE)
        val all = IntArray(edges.size)
        val bad = IntArray(edges.size)
        for (r in clear) for ((e, f) in r.scored.zip(r.faded)) {
            val k = edges.indexOfFirst { f < it }
            all[k]++
            if (e != null && abs(e) > 50) bad[k]++
        }
        sb.append("wrong by fade from the note's loudest: ")
        sb.append(edges.indices.joinToString("  ") { k ->
            val name = if (k == edges.lastIndex) ">40 dB" else "<${edges[k].toInt()} dB"
            "%s %d/%d".format(name, bad[k], all[k])
        }).append('\n')
        val amb = results.filter { it.note.ambiguous }
        if (amb.isNotEmpty()) sb.append(Tally().apply { amb.forEach(::add) }.row("ambiguous pitch")).append(" (only wrong and blank mean much)\n")
        // The notes with the most wrong readings, to look into.
        val worst = results.map { r ->
            val bad = r.scored.count { it != null && abs(it) > 50 } + r.early.count { it != null && abs(it) > 50 }
            r to bad
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(12)
        if (worst.isNotEmpty()) {
            sb.append("most wrong readings:\n")
            for ((r, bad) in worst) {
                val heard = r.readings.mapNotNull { it.hz }.filter { abs(cents(it, r.note.refHz)) > 50 }
                    .map { "%.1f".format(it) }.distinct().take(4)
                sb.append("  %-48s %6.2f Hz  %2d wrong, e.g. %s\n".format(r.note.id, r.note.refHz, bad, heard.joinToString(" ")))
            }
        }
        return sb.toString()
    }

    private fun perNote(results: List<Result>): String {
        val sb = StringBuilder("id\tsplit\tgroup\tref_hz\tambiguous\tscored\tgood\twrong\tblank\tearly_wrong\tsettle_s\tworst_cents\n")
        for (r in results) {
            val errs = r.scored.filterNotNull()
            sb.append(listOf(
                r.note.id, r.note.split, r.note.group, "%.4f".format(r.note.refHz), r.note.ambiguous, r.scored.size,
                errs.count { abs(it) <= 3 }, errs.count { abs(it) > 50 }, r.scored.count { it == null },
                r.early.count { it != null && abs(it) > 50 }, r.settle?.let { "%.3f".format(it) } ?: "",
                errs.maxByOrNull { abs(it) }?.let { "%+.1f".format(it) } ?: "",
            ).joinToString("\t")).append('\n')
        }
        return sb.toString()
    }

    /** Every wrong reading (over 50 cents out), as a ratio to the measured pitch, and how far the note had faded. */
    private fun wrongReadings(results: List<Result>): String {
        val sb = StringBuilder("id\tgroup\tlabel_midi\tt\tratio\tfaded_db\n")
        for (r in results) for ((t, ratio, faded) in r.wrong) {
            sb.append("${r.note.id}\t${r.note.group}\t${r.note.labelMidi}\t${"%.3f".format(t)}\t${"%.4f".format(ratio)}\t${"%.1f".format(faded)}\n")
        }
        return sb.toString()
    }

    /** Every reading in each note's first second, as a ratio to the measured pitch: what the early errors are. */
    private fun earlyReadings(results: List<Result>): String {
        val sb = StringBuilder("id\tgroup\tt\tratio\n")
        for (r in results) for (x in r.readings) {
            if (x.t < r.note.onset - 0.25 || x.t > r.note.onset + 1.0) continue
            sb.append("${r.note.id}\t${r.note.group}\t${"%.3f".format(x.t - r.note.onset)}\t${x.hz?.let { "%.4f".format(it / r.note.refHz) } ?: ""}\n")
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- loading

    private fun load(dir: File): List<Note> {
        val contours = HashMap<String, Triple<Double, Double, DoubleArray>>()
        File(dir, "contours.tsv").useLines { lines ->
            lines.drop(1).forEach { line ->
                val f = line.split('\t')
                contours[f[0]] = Triple(f[1].toDouble(), f[2].toDouble(), f[3].split(',').map { if (it == "nan") Double.NaN else it.toDouble() }.toDoubleArray())
            }
        }
        val lines = File(dir, "manifest.tsv").readLines()
        val col = lines.first().split('\t').withIndex().associate { it.value to it.index }
        return lines.drop(1).filter { it.isNotBlank() }.mapNotNull { line ->
            val f = line.split('\t')
            fun s(name: String) = f[col.getValue(name)]
            val (t0, dt, contour) = contours[s("id")] ?: return@mapNotNull null
            Note(
                s("id"), s("split"), s("source"), s("instrument"), s("lowest_hz").toDouble(), s("label_midi").toInt(),
                s("ref_hz").toDouble(), s("band_low_cents").toDouble(), s("band_high_cents").toDouble(), s("ambiguous") == "1",
                s("onset_s").toDouble(), t0, dt, contour,
            )
        }
    }

    /** What the app showed while each note of a phone run played, from its log. */
    private fun loadLive(dir: File): Map<String, List<Reading>> =
        File(dir, "live.tsv").readLines().drop(1).filter { it.isNotBlank() }.map { it.split('\t') }
            .groupBy({ it[0] }, { Reading(it[1].toDouble(), it.getOrNull(2)?.takeIf(String::isNotEmpty)?.toDouble(), it.getOrNull(3)?.takeIf(String::isNotEmpty)?.let { s -> s == "1" }) })

    /** A mono WAV at [rate]: 32-bit float (the tuner's recordings) or 16-bit; of more channels, the first. */
    private fun readWav(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157) { "$f isn't a WAV file" }
        var at = 12
        var format = 0
        var channels = 1
        var bits = 0
        while (at + 8 <= b.limit()) {
            val id = String(b.array(), at, 4)
            val size = b.getInt(at + 4)
            if (id == "fmt ") {
                format = b.getShort(at + 8).toInt()
                channels = b.getShort(at + 10).toInt()
                require(b.getInt(at + 12) == rate) { "$f isn't at $rate Hz" }
                bits = b.getShort(at + 22).toInt()
            } else if (id == "data") {
                val frames = minOf(size, b.limit() - at - 8) / (channels * bits / 8)
                return FloatArray(frames) { i ->
                    val p = at + 8 + i * channels * bits / 8
                    when {
                        format == 3 && bits == 32 -> b.getFloat(p)
                        format == 1 && bits == 16 -> b.getShort(p) / 32768f
                        else -> error("$f: only 32-bit float or 16-bit WAVs")
                    }
                }
            }
            at += 8 + size + size % 2
        }
        error("$f has no audio")
    }

    private fun readF32(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }
}
