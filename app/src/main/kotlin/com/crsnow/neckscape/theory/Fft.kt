package com.crsnow.neckscape.theory

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** cos and sin of 2πk/[n] for the first half turn: an [fft]'s twiddle factors, worked out once for each size. */
private class Twiddles(val n: Int) {
    val cos = DoubleArray(n / 2) { cos(PI * it / (n / 2)) }
    val sin = DoubleArray(n / 2) { sin(PI * it / (n / 2)) }
}

/** By the log2 of the size. Two threads after the same size at once both make it, to the same effect. */
private val twiddles = arrayOfNulls<Twiddles>(31)

/** In-place radix-2 FFT of complex data split into [re] and [im] (size a power of two); [inverse] includes the 1/n. */
fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
    val n = re.size
    require(n == im.size && n > 0 && n and (n - 1) == 0) { "FFT size must be a power of two, was $n" }
    // Bit-reversed order, then butterflies of doubling span.
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j or bit
        if (i < j) {
            re[i] = re[j].also { re[j] = re[i] }
            im[i] = im[j].also { im[j] = im[i] }
        }
    }
    val log = Integer.numberOfTrailingZeros(n)
    val table = twiddles[log] ?: Twiddles(n).also { twiddles[log] = it }
    val sign = if (inverse) 1 else -1
    var span = 1
    var stride = n / 2
    while (span < n) {
        var start = 0
        while (start < n) {
            var w = 0
            for (a in start until start + span) {
                val b = a + span
                val wr = table.cos[w]
                val wi = sign * table.sin[w]
                val tr = wr * re[b] - wi * im[b]
                val ti = wr * im[b] + wi * re[b]
                re[b] = re[a] - tr
                im[b] = im[a] - ti
                re[a] += tr
                im[a] += ti
                w += stride
            }
            start += 2 * span
        }
        span *= 2
        stride /= 2
    }
    if (inverse) for (i in 0 until n) {
        re[i] /= n
        im[i] /= n
    }
}

/**
 * The FFTs of two real signals for the price of one: [a] goes in as the first's samples and [b] as the second's;
 * after, the first's spectrum is in [a] and [ai], the second's in [b] and [bi], for bins 0 to n/2.
 */
fun fftOfTwo(a: DoubleArray, ai: DoubleArray, b: DoubleArray, bi: DoubleArray) {
    val n = a.size
    fft(a, b)
    // Of a + ib, the first's spectrum is the part with the symmetry a real signal's has, the second's the rest.
    for (k in 0..n / 2) {
        val m = (n - k) and (n - 1)
        val pr = a[k]
        val pi = b[k]
        val qr = a[m]
        val qi = b[m]
        a[k] = (pr + qr) / 2
        ai[k] = (pi - qi) / 2
        b[k] = (pi + qi) / 2
        bi[k] = (qr - pr) / 2
    }
}
