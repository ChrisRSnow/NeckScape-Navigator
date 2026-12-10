package com.crsnow.neckscape.ui

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * What the tuner's microphone hears, written to [file] as it comes: a WAV file of 32-bit float
 * samples, mono at [sampleRate], for testing the tuner on a room's own noise (a quiet room on an
 * unprocessed microphone is around −80 dBFS, only a few steps of 16-bit audio). [comment] goes in
 * the file's INFO comment (ICMT). At most [maxSeconds] are kept; [full] says when they're reached.
 *
 * [write] comes on the microphone's thread, the rest on any.
 */
class MicRecording(
    val file: File,
    val sampleRate: Int,
    comment: String,
    private val maxSeconds: Int = MAX_SECONDS,
) {
    /** When it started, for the saved file's name. */
    val started: LocalDateTime = LocalDateTime.now()
    private val lock = Any()
    private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 16)
    private var buffer = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)
    private var samples = 0L
    private var finished = false
    /** Where the data chunk's length goes, filled in by [finish]. */
    private val dataSizeAt: Int

    init {
        val text = (comment.toByteArray(Charsets.UTF_8) + 0).let { if (it.size % 2 == 1) it + 0 else it }
        // RIFF, fmt and fact; LIST, INFO and ICMT's header, its text; data's header.
        val header = ByteBuffer.allocate(HEADER + 12 + 8 + text.size + 8).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(0).put("WAVE".toByteArray())
        // IEEE float, mono; a non-PCM format's fmt chunk has an 18th byte pair (no extension) and a fact chunk.
        header.put("fmt ".toByteArray()).putInt(18)
            .putShort(3).putShort(1).putInt(sampleRate).putInt(sampleRate * 4).putShort(4).putShort(32).putShort(0)
        header.put("fact".toByteArray()).putInt(4).putInt(0)
        header.put("LIST".toByteArray()).putInt(4 + 8 + text.size).put("INFO".toByteArray())
        header.put("ICMT".toByteArray()).putInt(text.size).put(text)
        header.put("data".toByteArray())
        dataSizeAt = header.position()
        header.putInt(0)
        out.write(header.array(), 0, header.position())
    }

    val seconds: Double get() = synchronized(lock) { samples.toDouble() / sampleRate }

    /** Whether [maxSeconds] are in: later samples are dropped. */
    val full: Boolean get() = synchronized(lock) { samples >= maxSeconds.toLong() * sampleRate }

    /** Adds the first [count] of [block] (−1..1). */
    fun write(block: FloatArray, count: Int): Unit = synchronized(lock) {
        if (finished) return
        val n = minOf(count.toLong(), maxSeconds.toLong() * sampleRate - samples).toInt()
        if (n <= 0) return
        if (buffer.capacity() < n * 4) buffer = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.clear()
        for (i in 0 until n) buffer.putFloat(block[i])
        out.write(buffer.array(), 0, n * 4)
        samples += n
    }

    /** Ends the recording: closes [file] and fills in its lengths. Later [write]s are ignored. */
    fun finish(): File = synchronized(lock) {
        if (finished) return file
        finished = true
        out.close()
        RandomAccessFile(file, "rw").use { f ->
            fun int(at: Long, value: Long) {
                f.seek(at)
                f.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array())
            }
            int(4, f.length() - 8)
            int(FACT_FRAMES_AT, samples)
            int(dataSizeAt.toLong(), samples * 4)
        }
        file
    }

    /** A name to save it under: neckscape-mic-20261210-1432.wav. */
    val fileName: String get() = "neckscape-mic-${started.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))}.wav"

    companion object {
        /** 10 minutes: about 100 MB. */
        const val MAX_SECONDS = 600
        /** RIFF, fmt (18 bytes) and fact chunks. */
        private const val HEADER = 12 + 8 + 18 + 12
        private const val FACT_FRAMES_AT = 12L + 8 + 18 + 8
    }
}
