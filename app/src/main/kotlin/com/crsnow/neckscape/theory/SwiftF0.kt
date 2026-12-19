package com.crsnow.neckscape.theory

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * SwiftF0 (Nieradzik 2025, arXiv 2508.18440, MIT licence: github.com/lars76/swift-f0), a small
 * network that names the note in 16 kHz audio every 16 ms with a confidence, ported from its
 * published ONNX model to plain Kotlin and run a frame at a time.
 *
 * It's no tuner: on the corpus only half its readings were within 3 cents, and it can't hear
 * under 46.9 Hz. But it judges the note from the whole spectrum's shape, unlike [PitchDetector]'s
 * partial-by-partial fit, so the two go wrong in different places: it's a second opinion.
 *
 * Its input is three spectra (1024, 2048 and 512 samples) on a log-frequency scale of [N_LOG]
 * bins; the network is 18 small convolutions over (frequency, time). Each layer looks at most a
 * frame either side, so a frame's answer is final [LOOKAHEAD] frames after it.
 */
class SwiftF0Model private constructor(
    internal val filters: Array<Array<Filter>>,
    internal val layers: List<Layer>,
) {
    /** One log-frequency bin: the linear bins [first] until [first] + weights.size, and their weights. */
    internal class Filter(val first: Int, val weights: FloatArray)

    /** A convolution: weight [out, in, kf, kt] (kt 1 for the 1-D ones), its bias, frequency pads and dilation. */
    internal class Layer(
        val out: Int, val inp: Int, val kf: Int, val kt: Int, val padTop: Int, val padBottom: Int, val dilation: Int,
        val weight: FloatArray, val bias: FloatArray,
    ) {
        fun w(o: Int, c: Int, i: Int, j: Int) = weight[((o * inp + c) * kf + i) * kt + j]
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val HOP = 256
        val WINDOWS = intArrayOf(1024, 2048, 512)
        const val N_BINS = 95
        const val N_LOG = 128
        const val MIN_HZ = 46.875
        const val MAX_HZ = 2093.75
        const val CHANNELS = 12
        /** Frames until one is final: half the longest window (4) and a frame for each of the 7 layers looking ahead, rounded up. */
        const val LOOKAHEAD = 11

        /** The model shipped with the app, or null if it isn't there. */
        val bundled: SwiftF0Model? by lazy {
            SwiftF0Model::class.java.getResourceAsStream("/swiftf0.bin")?.use { load(it) }
        }

        /** Reads the weights as tools/swiftf0_export.py writes them. */
        fun load(input: InputStream): SwiftF0Model {
            val b = ByteBuffer.wrap(input.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { b.get(it) }
            require(magic.contentEquals(byteArrayOf('S'.code.toByte(), 'F'.code.toByte(), '0'.code.toByte(), 1))) { "not a SwiftF0 model" }
            val nLog = b.int
            val nLayers = b.int
            require(nLog == N_LOG && nLayers == 18) { "unexpected model shape" }
            val filters = Array(WINDOWS.size) {
                Array(nLog) {
                    val first = b.int
                    val count = b.int
                    Filter(first, FloatArray(count) { b.float })
                }
            }
            val layers = List(nLayers) {
                val dims = b.int
                val shape = IntArray(dims) { b.int }
                val pads = IntArray(if (dims == 4) 4 else 2) { b.int }
                val dil = IntArray(dims - 2) { b.int }
                val count = shape.fold(1) { a, x -> a * x }
                val weight = FloatArray(count) { b.float }
                val bias = FloatArray(shape[0]) { b.float }
                if (dims == 4) {
                    // [freq begin, time begin, freq end, time end]; time padding is always kt / 2.
                    Layer(shape[0], shape[1], shape[2], shape[3], pads[0], pads[2], dil[0], weight, bias)
                } else {
                    // A 1-D convolution over time: kept as kf = 1, its taps as kt.
                    Layer(shape[0], shape[1], 1, shape[2], 0, 0, 1, weight, bias)
                }
            }
            return SwiftF0Model(filters, layers)
        }

        /** Each pitch bin's centre in Hz: [N_BINS] steps of about 70 cents from [MIN_HZ]. */
        val centers: DoubleArray = run {
            val perOctave = (N_BINS - 1) / log2(MAX_HZ / MIN_HZ)
            DoubleArray(N_BINS) { MIN_HZ * 2.0.pow(it / perOctave) }
        }
    }
}

/** SwiftF0's answer for one 16 ms frame: [frame] counts from the stream's start, [hz] and [confidence] (voiced at 0.5). */
class SwiftF0Frame(val frame: Long, val hz: Double, val confidence: Double) {
    val voiced get() = confidence >= 0.5
    /** The frame's centre, in seconds from the stream's start. */
    val seconds get() = frame * SwiftF0Model.HOP.toDouble() / SwiftF0Model.SAMPLE_RATE
}

/**
 * Runs a [SwiftF0Model] over a stream of audio at [inputRate], resampled to 16 kHz: [feed] it and
 * read [latest], the newest final frame. Only notes between [minHz] and [maxHz] are named (as the
 * package's fmin and fmax): a frame whose best bin is outside them has confidence 0.
 */
class SwiftF0Stream(
    private val model: SwiftF0Model, inputRate: Int,
    private val minHz: Double = SwiftF0Model.MIN_HZ, private val maxHz: Double = SwiftF0Model.MAX_HZ,
) {
    private val resampler = Resampler(inputRate, SwiftF0Model.SAMPLE_RATE)
    private val longest = SwiftF0Model.WINDOWS.max()
    /** The 16 kHz audio, enough for the longest window: sample n is at audio[n mod size]. */
    private val audio = FloatArray(longest * 2)
    private var written = 0L
    private var nextFrame = 0L
    private val nLog = SwiftF0Model.N_LOG
    private val ffts = SwiftF0Model.WINDOWS.map { RealFft(it) }
    private val windows = SwiftF0Model.WINDOWS.map { w -> FloatArray(w) { (0.5 - 0.5 * cos(2 * PI * it / w)).toFloat() } }

    /** Each layer's recent output columns, by frame: [Column]s in a ring of 4. */
    private class Column(val frame: Long, val data: FloatArray)
    private class Track(val size: Int) {
        val ring = arrayOfNulls<Column>(4)
        var last = -1L
        operator fun get(t: Long): FloatArray? = if (t < 0) null else ring[(t % 4).toInt()]?.takeIf { it.frame == t }?.data
        fun put(t: Long, d: FloatArray) { ring[(t % 4).toInt()] = Column(t, d); last = t }
    }

    // The network's tracks: features, stem, each block's middle and output, projection, confidence input and hidden.
    private val layers = model.layers
    private val features = Track(3 * nLog)
    private val featureMean = HashMap<Long, Float>()
    private val stem = Track(12 * nLog)
    private val mids = List(6) { Track(12 * nLog) }
    private val outs = List(6) { Track(12 * nLog) }
    private val proj = Track(4 * SwiftF0Model.N_BINS)
    private val confIn = Track(5)
    private val confHidden = Track(16)

    /** The newest frame whose answer is final, or null before the first. */
    var latest: SwiftF0Frame? = null
        private set

    private val band = BooleanArray(SwiftF0Model.N_BINS) { SwiftF0Model.centers[it] in minHz..maxHz }
    private val logCenters = DoubleArray(SwiftF0Model.N_BINS) { ln(SwiftF0Model.centers[it]) }

    fun feed(samples: FloatArray) {
        resampler.feed(samples) { s ->
            audio[(written % audio.size).toInt()] = s
            written++
            // Frame t's longest window ends at sample t·HOP + longest/2.
            while (nextFrame * SwiftF0Model.HOP + longest / 2 <= written) {
                frameFeatures(nextFrame)
                advance()
                nextFrame++
            }
        }
    }

    private fun sample(n: Long): Float = if (n < 0 || n >= written || n <= written - audio.size) 0f else audio[(n % audio.size).toInt()]

    private fun frameFeatures(t: Long) {
        val out = FloatArray(3 * nLog)
        var sum = 0.0
        for (k in SwiftF0Model.WINDOWS.indices) {
            val w = SwiftF0Model.WINDOWS[k]
            val fft = ffts[k]
            val win = windows[k]
            val start = t * SwiftF0Model.HOP - w / 2
            for (i in 0 until w) fft.input[i] = (sample(start + i) * win[i]).toDouble()
            fft.run()
            val mag = fft.magnitude
            val filters = model.filters[k]
            for (b in 0 until nLog) {
                val f = filters[b]
                var acc = 0.0
                for (i in f.weights.indices) acc += f.weights[i] * mag[f.first + i]
                val v = ln(acc + 1e-8).toFloat()
                out[k * nLog + b] = v
                sum += v
            }
        }
        features.put(t, out)
        featureMean[t] = (sum / (3 * nLog)).toFloat()
        featureMean.remove(t - 16)
    }

    /** Works each layer as far as its inputs allow (a layer with time taps needs the frame after). */
    private fun advance() {
        step(stem, features, nLog, layers[0], relu = true)
        var input = stem
        for (k in 0 until 6) {
            step(mids[k], input, nLog, layers[1 + 2 * k], relu = true)
            step(outs[k], mids[k], nLog, layers[2 + 2 * k], relu = true, residual = input)
            input = outs[k]
        }
        // The projection reads the first 96 rows (pads one above, none below: 95 out).
        step(proj, outs[5], 96, layers[13], relu = true, outRows = SwiftF0Model.N_BINS)
        // Its pitch logits, and the correctness input: the most of each channel over frequency, and the features' mean.
        while (confIn.last < proj.last) {
            val t = confIn.last + 1
            val p = proj[t] ?: break
            val c = conv(layers[14], { dt -> if (dt == 0) p else null }, SwiftF0Model.N_BINS, SwiftF0Model.N_BINS, SwiftF0Model.N_BINS)
            val v = FloatArray(5)
            for (o in 0 until 4) {
                var m = Float.NEGATIVE_INFINITY
                for (f in 0 until SwiftF0Model.N_BINS) m = max(m, c[o * SwiftF0Model.N_BINS + f])
                v[o] = m
            }
            v[4] = featureMean[t] ?: 0f
            confIn.put(t, v)
        }
        while (confHidden.last < confIn.last - 1) {
            val t = confHidden.last + 1
            val h = FloatArray(16)
            val l = layers[16]
            for (o in 0 until 16) {
                var acc = l.bias[o]
                for (c in 0 until 5) for (j in 0 until 3) {
                    val x = confIn[t + j - 1] ?: continue
                    acc += l.w(o, c, 0, j) * x[c]
                }
                h[o] = max(acc, 0f)
            }
            confHidden.put(t, h)
            latest = decode(t, h)
        }
    }

    private fun decode(t: Long, hidden: FloatArray): SwiftF0Frame? {
        val p = proj[t] ?: return null
        val l2 = layers[17]
        var z = l2.bias[0]
        for (c in 0 until 16) z += l2.w(0, c, 0, 0) * hidden[c]
        // The pitch head: a 1x1 convolution of the projection's 4 channels.
        val lp = layers[15]
        val n = SwiftF0Model.N_BINS
        val logits = DoubleArray(n) { f ->
            var acc = lp.bias[0].toDouble()
            for (c in 0 until 4) acc += lp.w(0, c, 0, 0) * p[c * n + f]
            acc
        }
        var best = -1
        var bestAll = 0
        for (f in 0 until n) {
            if (logits[f] > logits[bestAll]) bestAll = f
            if (band[f] && (best < 0 || logits[f] > logits[best])) best = f
        }
        if (best < 0) return SwiftF0Frame(t, 0.0, 0.0)
        // A softmax over the best bin and its neighbours, averaged in log frequency.
        var top = Double.NEGATIVE_INFINITY
        for (d in -1..1) if (best + d in 0 until n && band[best + d]) top = max(top, logits[best + d])
        var sw = 0.0
        var acc = 0.0
        for (d in -1..1) {
            val f = best + d
            if (f !in 0 until n || !band[f]) continue
            val e = exp(logits[f] - top)
            sw += e
            acc += e * logCenters[f]
        }
        val confidence = if (band[bestAll]) 1 / (1 + exp(-z.toDouble())) else 0.0
        return SwiftF0Frame(t, exp(acc / sw), confidence)
    }

    /**
     * Fills [track] with [layer]'s output for each frame whose inputs are in [input] (and the next
     * frame's, for time taps), plus [residual] if given; rows [rows] of the input are used.
     */
    private fun step(
        track: Track, input: Track, rows: Int, layer: SwiftF0Model.Layer, relu: Boolean,
        residual: Track? = null, outRows: Int = rows,
    ) {
        val reach = layer.kt / 2
        while (track.last < input.last - reach) {
            val t = track.last + 1
            val out = conv(layer, { dt -> input[t + dt] }, rows, outRows, nLog)
            if (residual != null) {
                val r = residual[t] ?: error("residual frame $t missing")
                for (i in out.indices) out[i] += r[i]
            }
            if (relu) for (i in out.indices) if (out[i] < 0f) out[i] = 0f
            track.put(t, out)
        }
    }

    /**
     * One output column of a 2-D convolution: inputs by time offset (null = zero padding), the first
     * [rows] of each channel's [stride] used, [outRows] made.
     */
    private fun conv(layer: SwiftF0Model.Layer, column: (Int) -> FloatArray?, rows: Int, outRows: Int, stride: Int): FloatArray {
        val out = FloatArray(layer.out * outRows)
        val kt = layer.kt
        val kf = layer.kf
        val inp = layer.inp
        val wts = layer.weight
        val inputs = Array(kt) { column(it - kt / 2) }
        for (o in 0 until layer.out) {
            val base = o * outRows
            out.fill(layer.bias[o], base, base + outRows)
        }
        for (j in 0 until kt) {
            val x = inputs[j] ?: continue
            for (c in 0 until inp) {
                val xb = c * stride
                for (i in 0 until kf) {
                    val shift = i * layer.dilation - layer.padTop
                    // out[o, f] += w · x[c, f + shift] where 0 ≤ f + shift < rows
                    val from = max(0, -shift)
                    val to = min(outRows, rows - shift)
                    if (from >= to) continue
                    val xo = xb + shift
                    for (o in 0 until layer.out) {
                        val w = wts[((o * inp + c) * kf + i) * kt + j]
                        if (w == 0f) continue
                        val base = o * outRows
                        for (f in from until to) out[base + f] += w * x[xo + f]
                    }
                }
            }
        }
        return out
    }

}

/** A real FFT of size [n] (a power of two): fill [input], [run], read [magnitude] (n/2 + 1 bins). */
internal class RealFft(private val n: Int) {
    val input = DoubleArray(n)
    val magnitude = DoubleArray(n / 2 + 1)
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)
    private val cosT = DoubleArray(n / 2) { cos(2 * PI * it / n) }
    private val sinT = DoubleArray(n / 2) { -sin(2 * PI * it / n) }
    private val rev = IntArray(n).also { r ->
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun run() {
        for (i in 0 until n) { re[rev[i]] = input[i]; im[rev[i]] = 0.0 }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val c = cosT[k]
                    val s = sinT[k]
                    val tr = re[j + half] * c - im[j + half] * s
                    val ti = re[j + half] * s + im[j + half] * c
                    re[j + half] = re[j] - tr
                    im[j + half] = im[j] - ti
                    re[j] += tr
                    im[j] += ti
                    k += step
                }
                start += size
            }
            size *= 2
        }
        for (k in 0..n / 2) magnitude[k] = sqrt(re[k] * re[k] + im[k] * im[k])
    }
}

/**
 * A streaming resampler from [from] Hz to [to] Hz: a Kaiser-windowed sinc low-pass at 0.45 of the
 * lower rate, [ZEROS] zero crossings either side, from a table interpolated linearly.
 */
internal class Resampler(private val from: Int, private val to: Int) {
    private val ratio = from.toDouble() / to
    /** The sinc's scale: below 1 when going down, so it cuts under the new Nyquist. */
    private val scale = min(1.0, to.toDouble() / from) * 0.9
    private val half = (ZEROS / scale).toInt() + 1
    private val history = FloatArray(4 * half + 8192)
    private var have = 0L      // input samples seen
    private var nextOut = 0L   // output samples made
    private val table = DoubleArray(ZEROS * STEPS + 2).also { t ->
        val beta = 8.0
        val i0b = bessel(beta)
        for (k in t.indices) {
            val x = k.toDouble() / STEPS
            val s = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
            val r = x / ZEROS
            t[k] = if (r >= 1) 0.0 else s * bessel(beta * sqrt(1 - r * r)) / i0b
        }
    }

    fun feed(samples: FloatArray, emit: (Float) -> Unit) {
        if (from == to) { samples.forEach(emit); return }
        for (s in samples) {
            history[(have % history.size).toInt()] = s
            have++
            // Output n sits at input position n·ratio; it needs inputs up to there plus half.
            while (true) {
                val p = nextOut * ratio
                val centre = floor(p).toLong()
                if (centre + half >= have) break
                var acc = 0.0
                for (k in centre - half + 1..centre + half) {
                    if (k < 0) continue
                    val x = abs(p - k) * scale * STEPS
                    val i = x.toInt()
                    if (i >= table.size - 1) continue
                    val w = table[i] + (table[i + 1] - table[i]) * (x - i)
                    acc += w * history[(k % history.size).toInt()]
                }
                emit((acc * scale).toFloat())
                nextOut++
            }
        }
    }

    private companion object {
        const val ZEROS = 16
        const val STEPS = 256
        fun bessel(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var k = 1
            while (term > 1e-12 * sum) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
                k++
            }
            return sum
        }
    }
}
