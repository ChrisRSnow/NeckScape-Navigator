package com.crsnow.neckscape.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random

class TunerEngineTest {
    /** A microphone that plays half a second of a quiet room, then a string plucked at [hz], in the blocks a phone gives. */
    private class FakeInput(private val hz: Double, private val seconds: Double = 1.7) : AudioInput {
        var started = 0
        var stopped = 0
        override fun start(sampleRate: Int, onBlock: (FloatArray, Int) -> Unit, onError: (String) -> Unit) {
            started++
            val random = Random(3)
            val block = FloatArray(1024)
            val onset = sampleRate / 2
            var t = 0
            repeat((seconds * sampleRate / block.size).toInt()) {
                for (i in block.indices) {
                    val n = t + i
                    var x = 3e-4 * (random.nextDouble() - 0.5)
                    if (n >= onset) {
                        val s = (n - onset).toDouble() / sampleRate
                        for (h in 1..6) x += 0.2 / h * exp(-s / 1.5) * sin(2 * PI * h * hz * s)
                    }
                    block[i] = x.toFloat()
                }
                t += block.size
                onBlock(block, block.size)
            }
        }

        override fun stop() {
            stopped++
        }
    }

    private class MapStore : com.crsnow.neckscape.bridge.SettingsStore {
        val map = HashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    @Test fun `the engine reads what the microphone hears and clears it on stop`() {
        val input = FakeInput(110.0)
        val engine = TunerEngine(input)
        engine.start(82.4, "Guitar")
        val hz = engine.hz.value
        assertNotNull(hz)
        assertTrue("heard $hz", abs(1200 * ln(hz!! / 110.0) / ln(2.0)) < 1)
        assertNotNull(engine.loudest.value)
        engine.stop()
        assertNull(engine.hz.value)
        assertFalse(engine.sure.value)
        assertEquals(1, input.stopped)
        // Stopping again does nothing more.
        engine.stop()
        assertEquals(1, input.stopped)
    }

    @Test fun `the engine aims the strobe where it's told`() {
        val engine = TunerEngine(FakeInput(110.0))
        engine.aimHz = 110.0
        engine.start(82.4, "Guitar")
        val view = engine.strobe
        assertNotNull(view)
        assertEquals(110.0, view!!.targetHz, 1e-9)
        engine.stop()
        assertNull(engine.strobe)
    }

    @Test fun `without a microphone the engine starts quietly`() {
        val engine = TunerEngine(null)
        assertFalse(engine.canListen)
        engine.start(82.4, "Guitar")
        assertNull(engine.hz.value)
        engine.stop()
    }

    @Test fun `settings keep their defaults and ranges`() {
        val store = MapStore()
        val repo = TunerSettingsRepository(store)
        assertEquals(440, repo.referenceA)
        assertEquals(TUNER_THRESHOLD_DB, repo.thresholdDb)
        assertEquals(TUNER_IGNORE_ROOM_TONES, repo.ignoreRoomTones)
        repo.referenceA = 1000
        assertEquals(MAX_REFERENCE_A, repo.referenceA)
        store.map["tuner.thresholdDb"] = "not a number"
        assertEquals(TUNER_THRESHOLD_DB, repo.thresholdDb)
    }

    @Test fun `sweetening is kept per instrument type`() {
        val repo = TunerSettingsRepository(MapStore())
        repo.setSweetening("Guitar", listOf(-2.3, -2.1, 0.0, -0.4))
        assertEquals(listOf(-2.3, -2.1, 0.0, -0.4), repo.sweetening("Guitar"))
        assertEquals(mapOf("Guitar" to listOf(-2.3, -2.1, 0.0, -0.4)), repo.sweetenings())
        repo.setSweetening("Guitar", listOf(99.0))
        assertEquals(listOf(MAX_SWEETEN_CENTS), repo.sweetening("Guitar"))
        repo.setSweetening("Guitar", emptyList())
        assertEquals(emptyMap<String, List<Double>>(), repo.sweetenings())
    }

    @Test fun `the view model saves the tuner's settings and loads them next time`() {
        val store = MapStore()
        NeckScapeViewModel().apply {
            attachTunerSettings(TunerSettingsRepository(store))
            setReferenceA(442)
            setTunerThresholdDb(24)
            setTunerIgnoreRoomTones(false)
            setTunerSweeten("Bass", listOf(-1.0))
        }
        val again = NeckScapeViewModel().apply { attachTunerSettings(TunerSettingsRepository(store)) }.state.value
        assertEquals(442, again.referenceA)
        assertEquals(24, again.tunerThresholdDb)
        assertFalse(again.tunerIgnoreRoomTones)
        assertEquals(mapOf("Bass" to listOf(-1.0)), again.tunerSweeten)
    }
}
