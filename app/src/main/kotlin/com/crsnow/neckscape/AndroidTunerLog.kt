package com.crsnow.neckscape

import android.content.Context
import android.util.Log
import com.crsnow.neckscape.theory.PitchTracker
import com.crsnow.neckscape.ui.TunerLog
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * The debug build's [TunerLog], for testing the tuner on the phone with known notes played to it
 * (tools/phone_run.py reads it over adb):
 *
 * - Every analysis goes to logcat under the tag [TAG], one tab-separated line each:
 *   `f, sample, heard Hz, partials, B, onset, shown Hz, dBFS, sure`, where `sample` counts the
 *   microphone's samples since the tuner started listening and a blank Hz is no reading.
 *   `start, rate, lowest Hz, instrument` begins each listening session and `stop` ends it.
 * - While a file named [FLAG] exists in the app's files (`adb shell run-as <package> touch
 *   files/record-mic`), what the microphone hears is also saved to files/mic.f32, float32
 *   little-endian mono, replacing the last recording; `rec, sample, rate, lowest Hz, instrument`
 *   gives the sample it starts at and `recstop, sample` where it ended. The flag is looked for
 *   about once a second; reopening the tuner or picking another instrument starts a new recording.
 */
class AndroidTunerLog(context: Context) : TunerLog {
    private val dir = context.filesDir
    private val lock = Any()
    private var samples = 0L
    private var sinceCheck = 0
    private var rate = 44_100
    private var session = ""
    private var out: BufferedOutputStream? = null
    private var bytes = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)

    override fun started(sampleRate: Int, lowestHz: Double, instrument: String) = synchronized(lock) {
        close()
        rate = sampleRate
        samples = 0
        session = "$sampleRate\t${"%.4f".format(Locale.ROOT, lowestHz)}\t$instrument"
        sinceCheck = sampleRate  // look for the flag with the first block
        line("start\t$session")
    }

    override fun heard(samples: FloatArray, count: Int) = synchronized(lock) {
        sinceCheck += count
        if (sinceCheck >= rate) {
            sinceCheck = 0
            val wanted = File(dir, FLAG).exists()
            if (wanted && out == null) {
                out = BufferedOutputStream(FileOutputStream(File(dir, RECORDING)), 1 shl 16)
                line("rec\t${this.samples}\t$session")
            } else if (!wanted && out != null) close()
        }
        out?.let { o ->
            if (bytes.capacity() < count * 4) bytes = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.clear()
            for (i in 0 until count) bytes.putFloat(samples[i])
            o.write(bytes.array(), 0, count * 4)
        }
        this.samples += count
    }

    override fun frame(f: PitchTracker.Frame) {
        fun hz(v: Double?) = v?.let { "%.4f".format(Locale.ROOT, it) } ?: ""
        val h = f.heard
        line(
            "f\t${f.sample}\t${hz(h?.hz)}\t${h?.partials ?: ""}\t${h?.let { "%.2e".format(Locale.ROOT, it.inharmonicity) } ?: ""}" +
                "\t${if (f.onset) 1 else 0}\t${hz(f.hz)}\t${"%.1f".format(Locale.ROOT, f.dbfs)}\t${if (f.sure) 1 else 0}",
        )
    }

    override fun stopped() = synchronized(lock) {
        close()
        line("stop")
    }

    private fun close() {
        val o = out ?: return
        out = null
        runCatching { o.close() }
        line("recstop\t$samples")
    }

    private fun line(text: String) {
        Log.i(TAG, text)
    }

    companion object {
        const val TAG = "NeckScapeTuner"
        const val FLAG = "record-mic"
        const val RECORDING = "mic.f32"
    }
}
