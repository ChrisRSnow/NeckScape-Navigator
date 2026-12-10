package com.crsnow.neckscape.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MicRecordingTest {
    /** The file's chunks by id (the RIFF header itself left out), each as its bytes. */
    private fun chunks(bytes: ByteArray): Map<String, ByteBuffer> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("RIFF size", bytes.size - 8, b.getInt(4))
        assertEquals("WAVE", String(bytes, 8, 4))
        val found = LinkedHashMap<String, ByteBuffer>()
        var at = 12
        while (at + 8 <= bytes.size) {
            val id = String(bytes, at, 4)
            val size = b.getInt(at + 4)
            found[id] = ByteBuffer.wrap(bytes, at + 8, size).slice().order(ByteOrder.LITTLE_ENDIAN)
            at += 8 + size + size % 2
        }
        assertEquals("the chunks fill the file", bytes.size, at)
        return found
    }

    @Test fun `a recording is a float WAV file with its samples and a comment`() {
        val file = File.createTempFile("mic-test", ".wav")
        try {
            val rec = MicRecording(file, 44_100, "a room; sensitivity 30 dB")
            val block = FloatArray(1024) { (it - 512) / 512f }
            rec.write(block, 1000)
            rec.write(block, 24)
            assertEquals(1024 / 44_100.0, rec.seconds, 1e-12)
            rec.finish()
            rec.write(block, 1024)  // after the end: ignored

            val c = chunks(file.readBytes())
            assertEquals(listOf("fmt ", "fact", "LIST", "data"), c.keys.toList())
            val fmt = c.getValue("fmt ")
            assertEquals("IEEE float", 3, fmt.getShort(0).toInt())
            assertEquals("mono", 1, fmt.getShort(2).toInt())
            assertEquals(44_100, fmt.getInt(4))
            assertEquals("bytes a second", 44_100 * 4, fmt.getInt(8))
            assertEquals("bytes a sample", 4, fmt.getShort(12).toInt())
            assertEquals("bits", 32, fmt.getShort(14).toInt())
            assertEquals("frames", 1024, c.getValue("fact").getInt(0))
            val list = c.getValue("LIST")
            val info = ByteArray(list.remaining()).also { list.get(it) }
            assertEquals("INFO", String(info, 0, 4))
            assertEquals("ICMT", String(info, 4, 4))
            assertEquals("a room; sensitivity 30 dB", String(info, 12, info.size - 12).trimEnd('\u0000'))
            val data = c.getValue("data")
            assertEquals(1024 * 4, data.remaining())
            for (i in 0 until 1000) assertEquals(block[i], data.getFloat(4 * i))
            for (i in 0 until 24) assertEquals(block[i], data.getFloat(4 * (1000 + i)))
        } finally {
            file.delete()
        }
    }

    @Test fun `a recording stops taking samples at its length limit`() {
        val file = File.createTempFile("mic-test", ".wav")
        try {
            val rec = MicRecording(file, 100, "", maxSeconds = 2)
            rec.write(FloatArray(150), 150)
            assertFalse(rec.full)
            rec.write(FloatArray(150), 150)
            assertTrue(rec.full)
            assertEquals(2.0, rec.seconds, 0.0)
            rec.finish()
            assertEquals(200 * 4, chunks(file.readBytes()).getValue("data").remaining())
        } finally {
            file.delete()
        }
    }

    @Test fun `it's named for when it started`() {
        val file = File.createTempFile("mic-test", ".wav")
        try {
            val rec = MicRecording(file, 44_100, "")
            assertTrue(rec.fileName, Regex("neckscape-mic-\\d{8}-\\d{4}\\.wav").matches(rec.fileName))
            rec.finish()
        } finally {
            file.delete()
        }
    }
}
