package com.crsnow.neckscape.ui

import com.crsnow.neckscape.theory.MicResponse
import com.crsnow.neckscape.theory.PitchMatch
import com.crsnow.neckscape.theory.PitchTracker
import com.crsnow.neckscape.theory.Strobe
import com.crsnow.neckscape.theory.StrobeView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** The one platform-specific piece of the tuner: mono samples (−1..1) from the microphone. */
interface AudioInput {
    /**
     * Starts listening: [onBlock] gets each block of samples (the first `count`
     * of the array) on a background thread; [onError] says why it can't, such as
     * no microphone or no permission to use it.
     */
    fun start(sampleRate: Int, onBlock: (FloatArray, Int) -> Unit, onError: (String) -> Unit)
    fun stop()

    /** What's listening, for a recording's notes: the device, and on a phone the source and microphone. */
    val description: String get() = ""
}

/**
 * A debug build's record of what the tuner heard and read, so it can be tested on a phone
 * against known notes played to it (tools/phone_run.py). Null in release builds and on desktop.
 * [started] and [stopped] come on the main thread, the rest on the microphone's.
 */
interface TunerLog {
    fun started(sampleRate: Int, lowestHz: Double, instrument: String)
    /** Every block of samples from the microphone, before the tracker sees it. */
    fun heard(samples: FloatArray, count: Int)
    fun frame(f: PitchTracker.Frame)
    fun stopped()
}

/** The rate the tuner listens at, Hz. */
const val TUNER_SAMPLE_RATE = 44_100

/**
 * The tuner's orchestration, apart from how it's drawn: the microphone ([AudioInput]) feeding a
 * [PitchTracker] and a [Strobe] on the microphone's thread, with what they read published as
 * state for the screen. [start] begins listening for an instrument whose lowest string is
 * `lowestHz`; [stop] ends it. Settings ([thresholdDb], [ignoreRoomTones], [micResponse]) reach a running tracker
 * at once, and [aimHz] is the note the strobe compares with (0 for none).
 *
 * Called on the main thread; [hz] and the rest are updated from the microphone's.
 */
class TunerEngine(private val input: AudioInput?, private val log: TunerLog? = null) {
    private val _hz = MutableStateFlow<Double?>(null)
    /** The pitch heard, Hz, or null while nothing is. */
    val hz: StateFlow<Double?> = _hz.asStateFlow()

    private val _sure = MutableStateFlow(false)
    /** Whether the tracker calls [hz] settled (the last few readings agree). */
    val sure: StateFlow<Boolean> = _sure.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    /** Why the microphone can't be used, if it can't. */
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _loudest = MutableStateFlow<Double?>(null)
    /** How far the loudest sound of the last quarter second stood over the noise, dB, for setting the sensitivity. */
    val loudest: StateFlow<Double?> = _loudest.asStateFlow()

    private val _roomTones = MutableStateFlow<List<Int>>(emptyList())
    /** The room's steady tones the tracker has measured, to the hertz. */
    val roomTones: StateFlow<List<Int>> = _roomTones.asStateFlow()

    private val matching = AtomicReference<PitchMatch?>(null)
    private val _matched = MutableStateFlow<PitchMatch.Match?>(null)
    /** What [match] heard, once it has: the concert pitch another instrument is at. */
    val matched: StateFlow<PitchMatch.Match?> = _matched.asStateFlow()

    private val listening = AtomicReference<PitchTracker?>(null)
    private val shown = AtomicReference<StrobeView?>(null)

    /** What the strobe shows after the latest samples, or null; read it every frame. */
    val strobe: StrobeView? get() = shown.get()

    /** The note the strobe compares with, Hz, or 0 for none. */
    @Volatile var aimHz = 0.0

    /** The sensitivity: how far a sound must stand over the room's noise to be a note, dB. */
    @Volatile var thresholdDb = TUNER_THRESHOLD_DB
        set(value) {
            field = value
            listening.get()?.overFloorDb = value.toDouble()
        }

    /** Whether the room's steady tones are left out of what's read. */
    @Volatile var ignoreRoomTones = TUNER_IGNORE_ROOM_TONES
        set(value) {
            field = value
            listening.get()?.ignoreRoomTones = value
        }

    /** The microphone's measured response, corrected for in what's read; null for none. */
    @Volatile var micResponse: MicResponse? = null
        set(value) {
            field = value
            listening.get()?.micResponse = value
        }

    /** Whether there's a microphone to listen with at all. */
    val canListen: Boolean get() = input != null

    /** What's listening, for a recording's notes. */
    val description: String get() = input?.description.orEmpty()

    /** Starts listening for an instrument whose lowest string is [lowestHz] ([instrument] names it in the log). */
    fun start(lowestHz: Double, instrument: String) {
        stop()
        val tracker = PitchTracker(TUNER_SAMPLE_RATE, lowestHz).apply {
            overFloorDb = thresholdDb.toDouble()
            ignoreRoomTones = this@TunerEngine.ignoreRoomTones
            micResponse = this@TunerEngine.micResponse
        }
        listening.set(tracker)
        _error.value = null
        shown.set(null)
        val input = input ?: return
        log?.started(TUNER_SAMPLE_RATE, lowestHz, instrument)
        tracker.onFrame = { frame ->
            log?.frame(frame)
            matching.get()?.let { m ->
                val match = m.add(frame.hz, frame.sure && tracker.speed == 0.0)
                if (match != null && matching.compareAndSet(m, null)) _matched.value = match
            }
        }
        val strobe = Strobe(TUNER_SAMPLE_RATE).apply { noise = tracker::noiseDb }
        var loudestNow = Double.NaN
        var sinceShown = 0
        input.start(TUNER_SAMPLE_RATE, { block, count ->
            log?.heard(block, count)
            Tape.recording?.write(block, count)
            val changed = tracker.feed(block, count)
            val target = aimHz
            strobe.targetHz = target
            if (target > 0) {
                strobe.stiffness = tracker.stiffnessAt(target)
                strobe.feed(block, count)
            }
            shown.set(strobe.view)
            if (changed) {
                _hz.value = tracker.hz
                _sure.value = tracker.sure
            }
            val margin = tracker.marginDb
            if (!margin.isNaN() && (loudestNow.isNaN() || margin > loudestNow)) loudestNow = margin
            sinceShown += count
            if (sinceShown >= TUNER_SAMPLE_RATE / 4) {
                _loudest.value = loudestNow.takeUnless { it.isNaN() }
                _roomTones.value = tracker.roomTones.map { it.roundToInt() }.distinct()
                loudestNow = Double.NaN
                sinceShown = 0
            }
        }) { _error.value = it }
    }

    /**
     * Works out concert pitch from the next note held about a second on another instrument (see [PitchMatch]),
     * its notes named with A4 at [referenceA]: the answer comes in [matched]. [cancelMatch] gives up.
     */
    fun match(referenceA: Double) {
        _matched.value = null
        matching.set(PitchMatch(referenceA))
    }

    fun cancelMatch() {
        matching.set(null)
        _matched.value = null
    }

    /** Stops listening and clears what was heard. */
    fun stop() {
        listening.getAndSet(null) ?: return
        if (input != null) {
            input.stop()
            log?.stopped()
        }
        shown.set(null)
        _hz.value = null
        _sure.value = false
        _loudest.value = null
        _roomTones.value = emptyList()
    }
}

/**
 * The tuner's recording of its microphone, if one is running ([MicRecording]): kept outside the
 * screen so it carries on when the screen turns (and the screen is built again), and ended only
 * when it's switched off or the tuner closes.
 */
internal object Tape {
    @Volatile var recording: MicRecording? = null

    /** A new temporary file for a recording; any left over from a day ago (the app closed mid-way) go. */
    fun newFile(): File {
        val dayAgo = System.currentTimeMillis() - 86_400_000
        File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith(PREFIX) && f.lastModified() < dayAgo }
            ?.forEach { it.delete() }
        return File.createTempFile(PREFIX, ".wav")
    }

    private const val PREFIX = "neckscape-mic-"
}
