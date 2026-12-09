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
 * (-Pneckscape.corpus.conditions=studio,phone picks conditions.)
 *
 * Each note goes through a fresh [PitchTracker] set for its instrument, under each
 * [Condition], and every reading is compared with the measured pitch of the audio it
 * came from. The report is printed and written to <dir>/results/.
 */
class CorpusTest {
    private val rate = 44100
    private val hop = PitchTracker.HOP

    data class Note(
        val id: String, val split: String, val source: String, val instrument: String, val lowestHz: Double,
        val labelMidi: Int, val refHz: Double, val bandLow: Double, val bandHigh: Double, val ambiguous: Boolean,
        val onset: Double, val contourT0: Double, val contourDt: Double, val contour: DoubleArray,
    ) {
        val group get() = "$source $instrument"
    }

    /** How a note reaches the tuner. */
    data class Condition(val name: String, val levelDbfs: Double?, val micHz: Double?, val noise: Boolean)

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
        val notes = load(dir)
        val noise = File(dir.parentFile, "noise-8pro.f32").takeIf { it.exists() }?.let(::readF32)
        val only = System.getProperty("neckscape.corpus.conditions")?.split(",")?.toSet()
        val out = File(dir.parentFile, "results").apply { mkdirs() }
        val report = StringBuilder()
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        try {
            for (c in conditions) {
                if (only != null && c.name !in only) continue
                if (c.noise && noise == null) continue
                val results = pool.invokeAll(notes.map { n -> java.util.concurrent.Callable { run(dir, n, c, noise) } }).map { it.get() }
                report.append(summary(c, results)).append('\n')
                File(out, "${c.name}.tsv").writeText(perNote(results))
                File(out, "${c.name}-early.tsv").writeText(earlyReadings(results))
            }
        } finally {
            pool.shutdown()
        }
        File(out, "report.txt").writeText(report.toString())
        println(report)
    }

    // ---------------------------------------------------------------- running

    class Reading(val t: Double, val hz: Double?)

    /** [faded]: for each scored reading, how many dB the note had fallen from its loudest. */
    class Result(val note: Note, val readings: List<Reading>, val scored: List<Double?>, val early: List<Double?>, val settle: Double?, val faded: List<Double> = emptyList())

    private fun run(dir: File, n: Note, c: Condition, noise: FloatArray?): Result {
        val clip = readF32(File(dir, "notes/${n.id}.f32"))
        val lead = rate  // a second of quiet first, so the tracker starts from nothing
        val x = FloatArray(lead + clip.size)
        val gain = c.levelDbfs?.let { 10.0.pow((it - loudestDbfs(clip, (n.onset * rate).toInt())) / 20) } ?: 1.0
        val mic = c.micHz?.let { Biquad.highPass(it, rate) }
        for (i in clip.indices) {
            val s = (clip[i] * gain).toFloat()
            x[lead + i] = mic?.invoke(s) ?: s
        }
        if (c.noise && noise != null) {
            val offset = Math.floorMod(n.id.hashCode(), noise.size)
            for (i in x.indices) x[i] += noise[(offset + i) % noise.size]
        }
        val tracker = PitchTracker(rate, n.lowestHz)
        val readings = ArrayList<Reading>()
        var i = 0
        while (i + hop <= x.size) {
            tracker.feed(x.copyOfRange(i, i + hop))
            i += hop
            readings += Reading((i - lead).toDouble() / rate, tracker.hz)
        }
        return score(n, readings, clip)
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
                val end = (r.t * rate).toInt().coerceIn(2205, clip.size)
                faded += loudest - levelDbfs(clip, end - 2205, end)
            }
        }
        // Settled: the first reading within 3 cents with every one in the next 0.3 s too.
        val settle = errors.indices.firstOrNull { k ->
            val t = errors[k].first
            errors.drop(k).takeWhile { it.first <= t + 0.3 }.all { e -> e.second?.let { abs(it) <= 3 } == true }
        }?.let { errors[it].first - n.onset }
        return Result(n, readings, scored, early, settle, faded)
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

        fun add(r: Result) {
            notes++
            var anyWrong = false
            for (e in r.scored) {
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

    private fun readF32(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }
}
