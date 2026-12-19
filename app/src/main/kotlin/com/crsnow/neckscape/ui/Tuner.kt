package com.crsnow.neckscape.ui

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Brush
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.clip
import com.crsnow.neckscape.theory.Strobe
import com.crsnow.neckscape.theory.StrobeView
import kotlin.math.log2
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.crsnow.neckscape.theory.PitchTracker
import com.crsnow.neckscape.theory.TunedStrings
import com.crsnow.neckscape.theory.TunerInstruments
import com.crsnow.neckscape.theory.Tuning
import com.crsnow.neckscape.theory.openNote
import com.crsnow.neckscape.theory.tunerReading
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.pow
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

/** Provided by each platform's entry point; null (no tuner) where there's no microphone. */
val LocalAudioInput = staticCompositionLocalOf<AudioInput?> { null }

/**
 * Called with true while the tuner is open and false when it closes, so a phone
 * can keep its screen on (and show the tuner over the lock screen) while both
 * hands are on the instrument. Null where there's nothing to do.
 */
val LocalKeepAwake = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }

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

val LocalTunerLog = staticCompositionLocalOf<TunerLog?> { null }

private const val SAMPLE_RATE = 44_100

/**
 * The tuner's recording of its microphone, if one is running ([MicRecording]): kept outside the
 * dialog so it carries on when the screen turns (and the dialog is built again), and ended only
 * when it's switched off or the tuner closes.
 */
private object Tape {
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
private val InTune = Color(0xFF43A047)
private val Near = Color(0xFFFB8C00)
private val Off = Color(0xFFE53935)

private fun centsColor(cents: Double) = when {
    abs(cents) <= 5 -> InTune
    abs(cents) <= 15 -> Near
    else -> Off
}

/**
 * Listens to the microphone and shows how far the string being played is from
 * its note in the neck's tuning, or a bowed string instrument's ([TunerInstruments]):
 * the string is found automatically (or picked), a needle
 * shows the cents, and each string gets a tick once it's held in tune. Tapping a
 * string also plays its note, for tuning by ear.
 */
@OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun TunerDialog(
    neck: Tuning,
    neckName: String,
    referenceA: Int = 440,
    onReferenceA: ((Int) -> Unit)? = null,
    thresholdDb: Int = TUNER_THRESHOLD_DB,
    onThresholdDb: ((Int) -> Unit)? = null,
    ignoreRoomTones: Boolean = TUNER_IGNORE_ROOM_TONES,
    onIgnoreRoomTones: ((Boolean) -> Unit)? = null,
    strobeView: Boolean = false,
    onStrobeView: ((Boolean) -> Unit)? = null,
    sweetenings: Map<String, List<Double>> = emptyMap(),
    onSweeten: ((kind: String, cents: List<Double>) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val input = LocalAudioInput.current
    val saver = LocalFileSaver.current
    val player = LocalNotePlayer.current
    val heard = remember { MutableStateFlow<Double?>(null) }
    val settled = remember { MutableStateFlow(false) }
    val problem = remember { MutableStateFlow<String?>(null) }
    val hz by heard.collectAsState()
    val sure by settled.collectAsState()
    val error by problem.collectAsState()
    // How far the loudest sound of the last quarter second stood over the noise, for setting the sensitivity.
    val loudness = remember { MutableStateFlow<Double?>(null) }
    val loudest by loudness.collectAsState()
    // The room's steady tones the tracker has measured, to the hertz.
    val roomTones = remember { MutableStateFlow<List<Int>>(emptyList()) }
    val tones by roomTones.collectAsState()
    val threshold by rememberUpdatedState(thresholdDb)
    val ignore by rememberUpdatedState(ignoreRoomTones)
    val listening = remember { AtomicReference<PitchTracker?>(null) }
    // The strobe, while it's shown: the note it compares with (0 for none) and what it shows, from the microphone's thread.
    val aim = remember { StrobeAim() }
    val strobeShown = remember { AtomicReference<StrobeView?>(null) }
    LaunchedEffect(thresholdDb) { listening.get()?.overFloorDb = thresholdDb.toDouble() }
    LaunchedEffect(ignoreRoomTones) { listening.get()?.ignoreRoomTones = ignoreRoomTones }
    // The neck's own tuning unless another instrument is picked (they're for the tuner only).
    var other by remember { mutableStateOf<Tuning?>(null) }
    val tuning = other ?: neck
    val tuningName = other?.name ?: neckName
    // A sweetened tuning is kept per instrument type, from the top string down, so a 7-string guitar shares a
    // 6-string's and a 5-string bass a 4-string's; here it's lowest first, as the tuning's strings are.
    val kind = other?.name ?: if (tuning.midi.min() < 36) "Bass" else "Guitar"
    val sweeten = sweetenings[kind] ?: emptyList()
    val strings = tuning.midi.size
    val perString = remember(sweeten, strings) { List(strings) { sweeten.getOrElse(strings - 1 - it) { 0.0 } } }
    var locked by remember(tuning) { mutableStateOf<Int?>(null) }
    var previous by remember(tuning) { mutableStateOf<Int?>(null) }
    // A new tuning or reference pitch moves the targets, so the ticks start again.
    val tuned = remember(tuning, referenceA) { TunedStrings() }
    var tunedNow by remember(tuning, referenceA) { mutableStateOf(emptySet<Int>()) }
    // While a reference note plays, the microphone hears it: don't let it tick the string.
    var referenceUntil by remember { mutableLongStateOf(0L) }

    val keepAwake = LocalKeepAwake.current
    DisposableEffect(keepAwake) {
        keepAwake?.invoke(true)
        onDispose { keepAwake?.invoke(false) }
    }

    // Listening is set for the instrument's lowest string: a longer frame for the cello, double bass,
    // bass and 7-string, and nothing heard far under it (two strings ringing at once can look like one
    // lower note). Picking another instrument starts the microphone again.
    val lowestHz = 440.0 * 2.0.pow((tuning.midi.min() - 69) / 12.0)

    // Only while the app is on screen: the microphone stops in the background.
    val log = LocalTunerLog.current
    LifecycleStartEffect(input, lowestHz) {
        val tracker = PitchTracker(SAMPLE_RATE, lowestHz).apply {
            overFloorDb = threshold.toDouble()
            this.ignoreRoomTones = ignore
        }
        listening.set(tracker)
        problem.value = null
        if (log != null && input != null) {
            log.started(SAMPLE_RATE, lowestHz, tuningName)
            tracker.onFrame = log::frame
        }
        var loudestNow = Double.NaN
        var sinceShown = 0
        val strobe = Strobe(SAMPLE_RATE).apply { noise = tracker::noiseDb }
        strobeShown.set(null)
        input?.start(SAMPLE_RATE, { block, count ->
            log?.heard(block, count)
            Tape.recording?.write(block, count)
            val changed = tracker.feed(block, count)
            val target = aim.hz
            strobe.targetHz = target
            if (target > 0) {
                strobe.stiffness = tracker.stiffnessAt(target)
                strobe.feed(block, count)
            }
            strobeShown.set(strobe.view)
            if (changed) {
                heard.value = tracker.hz
                settled.value = tracker.sure
            }
            val margin = tracker.marginDb
            if (!margin.isNaN() && (loudestNow.isNaN() || margin > loudestNow)) loudestNow = margin
            sinceShown += count
            if (sinceShown >= SAMPLE_RATE / 4) {
                loudness.value = loudestNow.takeUnless { it.isNaN() }
                roomTones.value = tracker.roomTones.map { it.roundToInt() }.distinct()
                loudestNow = Double.NaN
                sinceShown = 0
            }
        }) { problem.value = it }
        onStopOrDispose {
            input?.stop()
            if (input != null) log?.stopped()
            listening.compareAndSet(tracker, null)
            heard.value = null
            settled.value = false
            loudness.value = null
            roomTones.value = emptyList()
        }
    }

    // Recording what the microphone hears: switched off (or the tuner closed), it's offered to save.
    var recording by remember { mutableStateOf(Tape.recording) }
    var recorded by remember { mutableStateOf(0.0) }
    fun stopRecording() {
        val rec = Tape.recording ?: return
        Tape.recording = null
        recording = null
        val file = rec.finish()
        if (saver != null) saver.saveFile(rec.fileName, "audio/wav", file) else file.delete()
    }
    fun startRecording() {
        stopRecording()
        val comment = listOf(
            "NeckScape $APP_VERSION tuner microphone, $SAMPLE_RATE Hz",
            input?.description.orEmpty(),
            "listening for $tuningName",
            "sensitivity $thresholdDb dB",
            if (ignoreRoomTones) "room tones ignored" else "",
            "started " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
        ).filter { it.isNotEmpty() }.joinToString("; ")
        MicRecording(Tape.newFile(), SAMPLE_RATE, comment).let {
            Tape.recording = it
            recording = it
        }
    }
    LaunchedEffect(recording) {
        val rec = recording ?: return@LaunchedEffect
        while (true) {
            recorded = rec.seconds
            if (rec.full) {
                stopRecording()
                break
            }
            delay(250)
        }
    }
    val close = {
        stopRecording()
        onDismiss()
    }

    val reading = hz?.let { tunerReading(it, tuning, locked, previous, referenceA.toDouble(), perString) }
    // The strobe compares with the string being tuned, or the note itself when it's near no string, and keeps
    // the last one while nothing's heard, as the note fades.
    // A string's target carries its sweetening, in cents (a note near no string is plain equal temperament).
    val noteNow = reading?.let {
        if (it.onString) tuning.midi[it.string] + perString[it.string] / 100
        else (69 + 12 * log2(it.hz / referenceA)).roundToInt().toDouble()
    }
    var strobeNote by remember(tuning) { mutableStateOf<Double?>(null) }
    LaunchedEffect(noteNow) { if (noteNow != null) strobeNote = noteNow }
    LaunchedEffect(strobeNote, referenceA, strobeView) {
        aim.hz = strobeNote?.takeIf { strobeView }?.let { referenceA * 2.0.pow((it - 69) / 12.0) } ?: 0.0
    }
    // An unsettled reading (the last few disagree, or one was just set aside) is shown dimmed,
    // and neither ticks a string nor unticks one.
    val dim = if (sure) 1f else 0.45f
    LaunchedEffect(reading, sure) {
        if (reading != null && reading.onString) previous = reading.string
        val now = System.nanoTime()
        if (now >= referenceUntil && tuned.update(reading?.takeIf { sure }, now / 1e9)) tunedNow = tuned.strings.toSet()
    }

    AlertDialog(
        onDismissRequest = close,
        confirmButton = { TextButton(onClick = close) { Text("Done") } },
        title = { Text("Tuner") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = other == null, onClick = { other = null }, label = { Text("Guitar") })
                    for (instrument in TunerInstruments.all) {
                        FilterChip(
                            selected = other == instrument,
                            onClick = { other = instrument },
                            label = { Text(instrument.name.substringBefore(" (")) },
                        )
                    }
                }
                Text(
                    tuningName + if (referenceA != 440) "  ·  A4 = $referenceA Hz" else "",
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when {
                    input == null -> Text("There's no microphone to listen with.")
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                }
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        // The string being tuned, or the note itself when it's near no string.
                        reading?.let { if (it.onString) tuning.openNote(it.string) else it.note } ?: "–",
                        fontSize = 44.sp, fontWeight = FontWeight.Bold,
                        color = reading?.let { centsColor(it.cents).copy(alpha = dim) } ?: MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(Modifier.padding(bottom = 8.dp).alpha(if (reading != null) dim else 1f)) {
                        Text(
                            reading?.let {
                                val c = it.cents.roundToInt()
                                when {
                                    abs(it.cents) <= 5 -> "In tune"
                                    c < 0 -> "−${-c} ¢ · tune up"
                                    else -> "+$c ¢ · tune down"
                                }
                            } ?: "Play one string",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            // To a hundredth of a hertz on the low strings, where a cent is a twentieth of one.
                            reading?.let {
                                val heard = (if (it.hz < 100) "%.2f" else "%.1f").format(it.hz)
                                if (it.onString) "Hearing ${it.note}  ·  $heard Hz" else "$heard Hz  ·  no string near: the note itself"
                            } ?: " ",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (onStrobeView != null) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SegmentedButton(selected = !strobeView, onClick = { onStrobeView(false) }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
                            Text("Needle")
                        }
                        SegmentedButton(selected = strobeView, onClick = { onStrobeView(true) }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
                            Text("Strobe")
                        }
                    }
                }
                if (strobeView) StrobeBands({ strobeShown.get() }, dim) else CentsMeter(reading?.cents, dim)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = locked == null, onClick = { locked = null }, label = { Text("Auto") })
                    for (s in tuning.midi.indices) {
                        val target = reading?.onString == true && reading.string == s
                        FilterChip(
                            selected = locked == s,
                            onClick = {
                                locked = if (locked == s) null else s
                                player?.playNote(tuning.midi[s])
                                referenceUntil = System.nanoTime() + 2_500_000_000L
                            },
                            label = {
                                Text(
                                    tuning.openNote(s) + if (s in tunedNow) " ✓" else "",
                                    fontWeight = if (target) FontWeight.Bold else FontWeight.Normal,
                                    color = if (s in tunedNow) InTune else Color.Unspecified,
                                )
                            },
                        )
                    }
                }
                Text(
                    "Tap a string to hear its note and tune just that one; Auto follows whichever you play, " +
                        "and names any note that isn't near a string (a fretted one) as itself.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                onReferenceA?.let { ReferencePitch(referenceA, it) }
                onSweeten?.let { change ->
                    Sweetening(tuning, kind.lowercase(), perString) { next ->
                        val top = MutableList(maxOf(sweeten.size, strings)) { sweeten.getOrElse(it) { 0.0 } }
                        for (i in 0 until strings) top[strings - 1 - i] = next.getOrElse(i) { 0.0 }
                        change(kind, if (next.isEmpty()) emptyList() else top.dropLastWhile { it == 0.0 })
                    }
                }
                // Recording the microphone is a debug build's tool, for testing the tuner on a room's noise.
                val canRecord = saver != null && log != null
                if (input != null && (onThresholdDb != null || onIgnoreRoomTones != null || canRecord)) {
                    var open by rememberSaveable { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Microphone", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(
                            listOfNotNull(
                                (if (ignoreRoomTones && onIgnoreRoomTones != null) "$thresholdDb dB" else "sensitivity $thresholdDb dB")
                                    .takeIf { onThresholdDb != null },
                                "ignoring room tones".takeIf { ignoreRoomTones && onIgnoreRoomTones != null },
                                recording?.let { "● recording ${clock(recorded)}" },
                            ).joinToString("  ·  "),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (recording != null) Off else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(if (open) "  ▴" else "  ▾", style = MaterialTheme.typography.titleSmall)
                    }
                    if (open) {
                        onThresholdDb?.let { Sensitivity(thresholdDb, loudest, it) }
                        onIgnoreRoomTones?.let { RoomTonesSwitch(ignoreRoomTones, tones, it) }
                        if (canRecord) RecordSwitch(recording != null, recorded) { on -> if (on) startRecording() else stopRecording() }
                    }
                }
            }
        },
    )
}

/**
 * The tuner's sensitivity: how far a sound must stand over the room's noise to be read as a note,
 * with how far the loudest sound of the last moment stood ([loudestDb]), so it can be set just
 * over a noisy room's.
 */
@Composable
private fun Sensitivity(thresholdDb: Int, loudestDb: Double?, onChange: (Int) -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Sensitivity", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(
                "$thresholdDb dB over the noise",
                style = MaterialTheme.typography.labelMedium, color = quiet,
            )
        }
        // More sensitive to the right: a lower threshold.
        Slider(
            value = -thresholdDb.toFloat(),
            onValueChange = { onChange(-it.roundToInt()) },
            valueRange = -MAX_TUNER_THRESHOLD_DB.toFloat()..-MIN_TUNER_THRESHOLD_DB.toFloat(),
            steps = (MAX_TUNER_THRESHOLD_DB - MIN_TUNER_THRESHOLD_DB) / 3 - 1,
        )
        Row {
            Text("Ignores more noise", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = quiet)
            Text("Hears quieter notes", style = MaterialTheme.typography.bodySmall, color = quiet)
        }
        Text(
            "Loudest sound now: " + (loudestDb?.let { "${it.roundToInt()} dB over the noise" } ?: "–"),
            style = MaterialTheme.typography.bodySmall,
            color = if (loudestDb != null && loudestDb >= thresholdDb) InTune else quiet,
        )
    }
}

/**
 * Whether the room's steady tones (hum, a fan, a light's buzz), which the tuner measures between notes
 * all the time, are left out of what it reads; with the ones it has [heard], in Hz.
 */
@Composable
private fun RoomTonesSwitch(on: Boolean, heard: List<Int>, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Ignore the room's steady tones", style = MaterialTheme.typography.bodyMedium)
            Text(
                when {
                    heard.isEmpty() -> "None heard"
                    heard.size <= SHOWN_TONES -> "Heard: ${heard.joinToString(", ")} Hz"
                    else -> "Heard: ${heard.take(SHOWN_TONES).joinToString(", ")} Hz and ${heard.size - SHOWN_TONES} more"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (heard.isNotEmpty() && on) InTune else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Hum, fans and lights, measured between notes. Switched on, they're left out unless a string is louder at the same pitch.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = onChange)
    }
}

private const val SHOWN_TONES = 6

/** Records what the tuner hears to a WAV file, offered to save when switched off. */
@Composable
private fun RecordSwitch(on: Boolean, seconds: Double, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Record the microphone", style = MaterialTheme.typography.bodyMedium)
            Text(
                if (on) "Recording ${clock(seconds)} (up to ${MicRecording.MAX_SECONDS / 60} min): switch off to save it"
                else "Saves what the tuner hears as a WAV file. A minute of a noisy room lets the tuner be tested on that room's noise.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = onChange)
    }
}

private fun clock(seconds: Double) = "%d:%02d".format(seconds.toInt() / 60, seconds.toInt() % 60)

/**
 * Concert pitch: A4 in Hz, a hertz at a time or one of the usual ones (432,
 * 440, the 442–443 many orchestras tune to, the 415 of baroque ensembles).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReferencePitch(hz: Int, onChange: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Concert pitch", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { onChange(hz - 1) }, enabled = hz > MIN_REFERENCE_A, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text("−") }
            Text("A4 = $hz Hz", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 6.dp))
            OutlinedButton(onClick = { onChange(hz + 1) }, enabled = hz < MAX_REFERENCE_A, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text("+") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (preset in listOf(415, 432, 440, 442, 443)) {
                FilterChip(selected = hz == preset, onClick = { onChange(preset) }, label = { Text("$preset") })
            }
        }
    }
}

/**
 * A sweetened tuning: each string's target moved a few cents, as some players tune a guitar's B and top E a
 * little flat so chords ring truer. [cents] is the lowest string first, in tenths of a cent, kept for the
 * instrument type ([kind]). Folded away until opened, and marked when any string is moved.
 */
@Composable
private fun Sweetening(tuning: Tuning, kind: String, cents: List<Double>, onChange: (List<Double>) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val moved = tuning.midi.indices.any { cents.getOrElse(it) { 0.0 } != 0.0 }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sweetened tuning" + if (moved) " (on)" else "", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(if (open) "▲" else "▼", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!open) return@Column
        fun set(s: Int, v: Double) {
            val next = MutableList(tuning.midi.size) { cents.getOrElse(it) { 0.0 } }
            next[s] = (Math.round(v.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS) * 10) / 10.0)
            onChange(next)
        }
        for (s in tuning.midi.indices.reversed()) {
            val c = cents.getOrElse(s) { 0.0 }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(tuning.openNote(s), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                for ((label, step) in listOf("−1" to -1.0, "−.1" to -0.1)) {
                    OutlinedButton(onClick = { set(s, c + step) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(44.dp, 36.dp)) { Text(label) }
                }
                Text("%+.1f ¢".format(c), Modifier.width(64.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                for ((label, step) in listOf("+.1" to 0.1, "+1" to 1.0)) {
                    OutlinedButton(onClick = { set(s, c + step) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(44.dp, 36.dp)) { Text(label) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Each string's target, in cents, for every $kind tuning. Minus tunes it flatter. The needle and the strobe both use it.",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { onChange(emptyList()) }, enabled = moved) { Text("Reset") }
        }
    }
}

/** How far a sweetened tuning may move a string, cents. */
const val MAX_SWEETEN_CENTS = 20.0

/** The note the strobe compares with, Hz (0 for none): set on the main thread, read on the microphone's. */
private class StrobeAim {
    @Volatile var hz = 0.0
}

/**
 * A strobe ([Strobe]): the note's band, and thinner ones for its 2nd and 4th partials with two and four times
 * the stripes, as on a strobe's rings. Each stands still when in tune and drifts right when sharp, left when
 * flat, faster the further off. Every note drifts as fast as an A4 would for the same cents (one stripe a second
 * for each hertz there), so a cent looks alike on every string. Drawn each frame, moved on from the last of [view]
 * at its own speed; a band fades and its stripes blur as it's heard less clearly, so a sharp, dark band can be trusted.
 */
@Composable
private fun StrobeBands(view: () -> StrobeView?, dim: Float) {
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while (true) withFrameNanos { frame = it } }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for ((label, partial, height) in listOf(Triple("Note", 0, 44.dp), Triple("2nd", 2, 16.dp), Triple("4th", 4, 16.dp))) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.width(38.dp), style = MaterialTheme.typography.labelSmall, color = quiet)
                StrobeStripes(view, partial, height, dim) { frame }
            }
        }
        Text(
            "Still when in tune; drifting right when sharp, left when flat. A stiff string's upper partials run " +
                "sharp, so the 2nd and 4th can drift while the note stands still.",
            style = MaterialTheme.typography.bodySmall, color = quiet,
        )
    }
}

/** One band: [partial] 0 for the note, else that partial's own band. Reads [frame] so it's drawn every frame. */
@Composable
private fun StrobeStripes(view: () -> StrobeView?, partial: Int, height: androidx.compose.ui.unit.Dp, dim: Float, frame: () -> Long) {
    val ink = MaterialTheme.colorScheme.onSurface
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(4.dp))) {
        frame()
        drawRect(track)
        val v = view()
        val band = v?.let { if (partial == 0) it.note else it.bands.firstOrNull { b -> b.partial == partial } }
        val k = maxOf(partial, 1)
        val period = STROBE_STRIPE.toPx() / k
        // Phase in cycles of this band's beat, moved on to now at its own speed (not far: the next block is due).
        val since = v?.let { ((System.nanoTime() - it.nanos) / 1e9).coerceIn(0.0, 0.1) } ?: 0.0
        val phase = band?.let { it.phase + it.rate * since } ?: 0.0
        val scale = v?.let { STROBE_REFERENCE_HZ / it.targetHz } ?: 1.0
        val shift = (((phase * scale / k) % 1.0 + 1.0) % 1.0).toFloat() * STROBE_STRIPE.toPx()
        val offset = shift % period
        val clarity = band?.clarity?.toFloat() ?: 0f
        val alpha = (0.08f + 0.85f * clarity) * dim.coerceAtLeast(0.6f)
        // Each stripe's edges soften as the band grows less certain: crisp when clear, a smear when barely heard.
        val soft = (1f - clarity).coerceIn(0f, 1f) * period / 4
        val solid = ink.copy(alpha = alpha)
        // Each edge ramps over 2·soft of the stripe's width plus its two soft margins.
        val ramp = 2 * soft / (period / 2 + 2 * soft)
        var x = offset - period
        while (x < size.width) {
            if (soft < 0.5f) drawRect(solid, Offset(x, 0f), Size(period / 2, size.height))
            else drawRect(
                Brush.horizontalGradient(
                    0f to Color.Transparent, ramp to solid, 1f - ramp to solid, 1f to Color.Transparent,
                    startX = x - soft, endX = x + period / 2 + soft,
                ),
                Offset(x - soft, 0f), Size(period / 2 + 2 * soft, size.height),
            )
            x += period
        }
    }
}

/** The note band's stripe, dark and light: the partials' bands have 2 and 4 in its width. */
private val STROBE_STRIPE = 36.dp

/** The strobe drifts at the speed an A4 would for the same cents off. */
private const val STROBE_REFERENCE_HZ = 440.0

/** −50 … +50 cents, with the in-tune band shaded and a needle at [cents] (none when nothing's heard), [alpha] dimmed. */
@Composable
private fun CentsMeter(cents: Double?, alpha: Float = 1f) {
    val needle by animateFloatAsState((cents ?: 0.0).coerceIn(-50.0, 50.0).toFloat(), label = "needle")
    val scale = MaterialTheme.colorScheme.onSurfaceVariant
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(Modifier.fillMaxWidth().height(48.dp)) {
        fun x(c: Float) = size.width * (c + 50f) / 100f
        val mid = size.height * 0.45f
        drawRoundRect(track, Offset(0f, mid - 6.dp.toPx()), Size(size.width, 12.dp.toPx()), CornerRadius(6.dp.toPx()))
        drawRect(InTune.copy(alpha = 0.35f), Offset(x(-5f), mid - 6.dp.toPx()), Size(x(5f) - x(-5f), 12.dp.toPx()))
        for (c in -50..50 step 10) {
            val long = c % 50 == 0
            drawLine(scale.copy(alpha = if (c == 0) 1f else 0.5f), Offset(x(c.toFloat()), mid + 9.dp.toPx()), Offset(x(c.toFloat()), mid + (if (long) 18 else 14).dp.toPx()), 1.5f.dp.toPx())
        }
        if (cents != null) {
            val color = centsColor(cents).copy(alpha = alpha)
            drawLine(color, Offset(x(needle), 0f), Offset(x(needle), mid + 8.dp.toPx()), 4.dp.toPx())
            drawCircle(color, 6.dp.toPx(), Offset(x(needle), mid))
        }
    }
}
