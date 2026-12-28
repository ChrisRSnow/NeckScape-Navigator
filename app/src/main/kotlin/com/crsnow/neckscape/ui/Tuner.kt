package com.crsnow.neckscape.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Brush
import androidx.compose.animation.core.Animatable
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.clip
import com.crsnow.neckscape.theory.PitchMatch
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
import com.crsnow.neckscape.theory.TunedStrings
import com.crsnow.neckscape.theory.TunerInstruments
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import com.crsnow.neckscape.theory.MicResponse
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import com.crsnow.neckscape.theory.Tuning
import com.crsnow.neckscape.theory.openNote
import com.crsnow.neckscape.theory.tunerReading
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** Provided by each platform's entry point; null (no tuner) where there's no microphone. */
val LocalAudioInput = staticCompositionLocalOf<AudioInput?> { null }

/**
 * Called with true while the tuner is open and false when it closes, so a phone
 * can keep its screen on (and show the tuner over the lock screen) while both
 * hands are on the instrument. Null where there's nothing to do.
 */
val LocalKeepAwake = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }

/** A debug build's record of what the tuner heard and read ([TunerLog]); null in release builds and on desktop. */
val LocalTunerLog = staticCompositionLocalOf<TunerLog?> { null }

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
    referenceA: Double = 440.0,
    onReferenceA: ((Double) -> Unit)? = null,
    thresholdDb: Int = TUNER_THRESHOLD_DB,
    onThresholdDb: ((Int) -> Unit)? = null,
    ignoreRoomTones: Boolean = TUNER_IGNORE_ROOM_TONES,
    onIgnoreRoomTones: ((Boolean) -> Unit)? = null,
    sweetenings: Map<String, List<Double>> = emptyMap(),
    onSweeten: ((kind: String, cents: List<Double>) -> Unit)? = null,
    presets: Map<String, List<SweetenPreset>> = emptyMap(),
    onSavePreset: ((kind: String, name: String) -> Unit)? = null,
    onDeletePreset: ((kind: String, name: String) -> Unit)? = null,
    micResponse: Pair<String, MicResponse>? = null,
    /** Reads a response file; how many points it had, or null if it had none. */
    onLoadMicResponse: ((name: String, text: String) -> Int?)? = null,
    onRemoveMicResponse: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val input = LocalAudioInput.current
    val saver = LocalFileSaver.current
    val player = LocalNotePlayer.current
    val log = LocalTunerLog.current
    // The microphone, tracker and strobe: the dialog only shows what the engine reads.
    val engine = remember(input, log) { TunerEngine(input, log) }
    val hz by engine.hz.collectAsState()
    val sure by engine.sure.collectAsState()
    val error by engine.error.collectAsState()
    val loudest by engine.loudest.collectAsState()
    val tones by engine.roomTones.collectAsState()
    LaunchedEffect(engine, thresholdDb) { engine.thresholdDb = thresholdDb }
    LaunchedEffect(engine, ignoreRoomTones) { engine.ignoreRoomTones = ignoreRoomTones }
    LaunchedEffect(engine, micResponse) { engine.micResponse = micResponse?.second }
    val opener = LocalFileOpener.current
    // Why the last file picked couldn't be used, shown under the response row.
    var micNote by remember { mutableStateOf<String?>(null) }
    // The neck's own tuning unless another instrument is picked (they're for the tuner only).
    var other by remember { mutableStateOf<Tuning?>(null) }
    val tuning = other ?: neck
    val tuningName = other?.name ?: neckName
    // Sweeter tuning offsets are kept per instrument type, from the top string down, so a 7-string guitar shares a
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
    LifecycleStartEffect(engine, lowestHz) {
        engine.start(lowestHz, tuningName)
        onStopOrDispose { engine.stop() }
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
            "NeckScape $APP_VERSION tuner microphone, $TUNER_SAMPLE_RATE Hz",
            engine.description,
            "listening for $tuningName",
            "sensitivity $thresholdDb dB",
            if (ignoreRoomTones) "room tones ignored" else "",
            "started " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
        ).filter { it.isNotEmpty() }.joinToString("; ")
        MicRecording(Tape.newFile(), TUNER_SAMPLE_RATE, comment).let {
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

    val reading = hz?.let { tunerReading(it, tuning, locked, previous, referenceA, perString) }
    // The strobe compares with the string being tuned, or the note itself when it's near no string, and keeps
    // the last one while nothing's heard, as the note fades.
    // A string's target carries its tuning offset, in cents (a note near no string is plain equal temperament).
    val noteNow = reading?.let {
        if (it.onString) tuning.midi[it.string] + perString[it.string] / 100
        else (69 + 12 * log2(it.hz / referenceA)).roundToInt().toDouble()
    }
    var strobeNote by remember(tuning) { mutableStateOf<Double?>(null) }
    LaunchedEffect(noteNow) { if (noteNow != null) strobeNote = noteNow }
    LaunchedEffect(strobeNote, referenceA) {
        engine.aimHz = strobeNote?.let { referenceA * 2.0.pow((it - 69) / 12.0) } ?: 0.0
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
                // The neck's own instrument, or one of the bowed instruments, from a menu.
                val neckKind = if (neck.midi.min() < 36) "Bass" else "Guitar"
                Picker(
                    "Instrument", other?.name?.substringBefore(" (") ?: neckKind, listOf<Tuning?>(null) + TunerInstruments.all,
                    { it?.name?.substringBefore(" (") ?: neckKind }, { it == other }, Modifier.fillMaxWidth(),
                ) { other = it }
                Text(
                    tuningName + if (referenceA != 440.0) "  ·  A4 = ${referenceText(referenceA)}" else "",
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
                // The needle and the strobe together: the needle for how far off, the strobe for the last fraction of a cent.
                CentsMeter(reading?.cents, dim)
                StrobeBands({ engine.strobe }, dim)
                // Compact pills in one row: Auto, then each string (tap one to hear it and tune just that one).
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    StringPill("Auto", locked == null, Modifier.weight(1.3f)) { locked = null }
                    for (s in tuning.midi.indices) {
                        val target = reading?.onString == true && reading.string == s
                        StringPill(
                            tuning.openNote(s) + if (s in tunedNow) "✓" else "",
                            locked == s, Modifier.weight(1f), bold = target, color = if (s in tunedNow) InTune else Color.Unspecified,
                        ) {
                            locked = if (locked == s) null else s
                            player?.playNote(tuning.midi[s])
                            referenceUntil = System.nanoTime() + 2_500_000_000L
                        }
                    }
                }
                onReferenceA?.let { ReferencePitch(referenceA, it, engine.takeIf { input != null }?.let { matchFor(it, referenceA, onReferenceA) }) }
                onSweeten?.let { change ->
                    val presetActions = PresetActions(
                        presets[kind].orEmpty(), sweeten,
                        onSavePreset?.let { save -> { name: String -> save(kind, name) } },
                        { p: SweetenPreset -> change(kind, p.cents) },
                        onDeletePreset?.let { delete -> { name: String -> delete(kind, name) } },
                    )
                    Sweetening(tuning, kind.lowercase(), perString, presetActions) { next ->
                        val top = MutableList(maxOf(sweeten.size, strings)) { sweeten.getOrElse(it) { 0.0 } }
                        for (i in 0 until strings) top[strings - 1 - i] = next.getOrElse(i) { 0.0 }
                        change(kind, if (next.isEmpty()) emptyList() else top.dropLastWhile { it == 0.0 })
                    }
                }
                // Recording the microphone is a debug build's tool, for testing the tuner on a room's noise.
                val canRecord = saver != null && log != null
                val canCorrect = opener != null && onLoadMicResponse != null
                if (input != null && (onThresholdDb != null || onIgnoreRoomTones != null || canRecord || canCorrect)) {
                    var open by rememberSaveable { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Microphone", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(
                            listOfNotNull(
                                (if (ignoreRoomTones && onIgnoreRoomTones != null) "$thresholdDb dB" else "sensitivity $thresholdDb dB")
                                    .takeIf { onThresholdDb != null },
                                "ignoring room tones".takeIf { ignoreRoomTones && onIgnoreRoomTones != null },
                                "response corrected".takeIf { micResponse != null },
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
                        if (canCorrect) MicResponseRow(
                            micResponse, micNote,
                            onLoad = {
                                opener!!.openAny { name, bytes ->
                                    val points = onLoadMicResponse!!(name, bytes.toString(Charsets.UTF_8))
                                    micNote = if (points == null) "No frequency and dB pairs found in $name" else null
                                }
                            },
                            onRemove = onRemoveMicResponse?.let { remove -> { micNote = null; remove() } },
                        )
                        if (canRecord) RecordSwitch(recording != null, recorded) { on -> if (on) startRecording() else stopRecording() }
                    }
                }
            }
        },
    )
}

/**
 * A button showing what's picked under its [label], opening a menu of the [choices]: [named] gives each its
 * text, [picked] marks the one in use (in bold).
 */
@Composable
private fun <T> Picker(
    label: String, value: String, choices: List<T>, named: (T) -> String, picked: (T) -> Boolean,
    modifier: Modifier = Modifier, onPick: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(" ▼", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (c in choices) {
                DropdownMenuItem(
                    text = { Text(named(c), fontWeight = if (picked(c)) FontWeight.Bold else FontWeight.Normal) },
                    onClick = { open = false; onPick(c) },
                )
            }
        }
    }
}

/**
 * The microphone's response file: which is in use, with buttons to load one (a calibration file, as REW or a
 * measurement microphone's maker gives it) or stop using it.
 */
@Composable
private fun MicResponseRow(response: Pair<String, MicResponse>?, note: String?, onLoad: () -> Unit, onRemove: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Microphone response", style = MaterialTheme.typography.bodyMedium)
            Text(
                response?.let { (name, r) -> "Correcting for $name (${r.points} points)" } ?: "None: levels as the microphone gives them",
                style = MaterialTheme.typography.bodySmall,
                color = if (response != null) InTune else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Text(
                "A calibration file of frequency and dB pairs. The tuner lifts what the microphone hears weakly, " +
                    "such as a phone's low end, so partials compare as they sound.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            TextButton(onClick = onLoad) { Text(if (response == null) "Load…" else "Replace…") }
            if (response != null && onRemove != null) TextButton(onClick = onRemove) { Text("Remove") }
        }
    }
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
 * Concert pitch: A4 in Hz, a hertz or a tenth at a time, one of the usual ones (432,
 * 440, the 442–443 many orchestras tune to, the 415 of baroque ensembles), or, given
 * a [match], what another instrument is at, from a note played on it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReferencePitch(hz: Double, onChange: (Double) -> Unit, match: PitchMatching? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // The label goes on a line of its own where a phone hasn't the width for both.
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Concert pitch", Modifier.align(Alignment.CenterVertically).padding(end = 4.dp), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((label, step) in listOf("−1" to -1.0, "−.1" to -0.1)) {
                    OutlinedButton(onClick = { onChange(hz + step) }, enabled = hz > MIN_REFERENCE_A, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text(label) }
                }
                Text("A4 = ${referenceText(hz)}", Modifier.width(102.dp), textAlign = TextAlign.Center, maxLines = 1, softWrap = false, style = MaterialTheme.typography.titleSmall)
                for ((label, step) in listOf("+.1" to 0.1, "+1" to 1.0)) {
                    OutlinedButton(onClick = { onChange(hz + step) }, enabled = hz < MAX_REFERENCE_A, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text(label) }
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (preset in listOf(415, 432, 440, 442, 443)) {
                FilterChip(selected = hz == preset.toDouble(), onClick = { onChange(preset.toDouble()) }, label = { Text("$preset") })
            }
        }
        if (match != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    match.listening -> "Play a note on the other instrument, an A if you can, and let it ring."
                    else -> match.said ?: "To tune to a piano or another instrument, set this from a note played on it."
                },
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = if (match.listening) match.onStop else match.onStart) { Text(if (match.listening) "Cancel" else "Listen") }
        }
    }
}

/** Concert pitch as shown: to a tenth of a hertz, unless it's a whole number. */
private fun referenceText(hz: Double) = (if (hz == Math.rint(hz)) "%.0f" else "%.1f").format(hz) + " Hz"

/** Setting concert pitch from another instrument: whether it's listening for a note, what the last one did, and how to start and stop. */
class PitchMatching(val listening: Boolean, val said: String?, val onStart: () -> Unit, val onStop: () -> Unit)

/** What [match] did, with concert pitch now at [referenceA]: null once that has been set some other way. */
internal fun matchSaid(match: PitchMatch.Match, referenceA: Double): String? = when {
    match.a4 !in MIN_REFERENCE_A..MAX_REFERENCE_A ->
        "That makes A4 ${"%.1f".format(match.a4)} Hz, but this only goes from ${"%.0f to %.0f".format(MIN_REFERENCE_A, MAX_REFERENCE_A)}."
    // It's set to a tenth of a hertz.
    abs(match.a4 - referenceA) < 0.06 -> "Set from ${match.note} at ${"%.1f".format(match.hz)} Hz."
    else -> null
}

/** [engine]'s [TunerEngine.match] for [ReferencePitch]: its answer goes to [onReferenceA]. */
@Composable
private fun matchFor(engine: TunerEngine, referenceA: Double, onReferenceA: (Double) -> Unit): PitchMatching {
    var listening by remember(engine) { mutableStateOf(false) }
    val matched by engine.matched.collectAsState()
    val set by rememberUpdatedState(onReferenceA)
    LaunchedEffect(matched) {
        val m = matched ?: return@LaunchedEffect
        if (m.a4 in MIN_REFERENCE_A..MAX_REFERENCE_A) set(m.a4)
        listening = false
    }
    return PitchMatching(
        listening, matched?.let { matchSaid(it, referenceA) },
        onStart = { engine.match(referenceA); listening = true },
        onStop = { engine.cancelMatch(); listening = false },
    )
}

/**
 * Sweeter tuning offsets: each string's target moved a few cents, as some players tune a guitar's B and top E a
 * little flat so chords ring truer. [cents] is the lowest string first, in tenths of a cent, kept for the
 * instrument type ([kind]). Folded away until opened, and marked when any string is moved.
 */
@Composable
private fun Sweetening(tuning: Tuning, kind: String, cents: List<Double>, presets: PresetActions, onChange: (List<Double>) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val moved = tuning.midi.indices.any { cents.getOrElse(it) { 0.0 } != 0.0 }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sweeter tuning offsets" + if (moved) " (on)" else "", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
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
        SweetenPresets(kind, moved, presets)
    }
}

/** The saved sweeter tuning offsets for the instrument type: what's saved, the one in use (top string first) and what to do with them. */
private class PresetActions(
    val saved: List<SweetenPreset>,
    val inUse: List<Double>,
    val onSave: ((String) -> Unit)?,
    val onApply: ((SweetenPreset) -> Unit)?,
    val onDelete: ((String) -> Unit)?,
)

/**
 * The user's own sweeter tuning offsets for the instrument type ([kind]): a menu to put one in use or delete it,
 * and a button to save the one in use under a name.
 */
@Composable
private fun SweetenPresets(kind: String, moved: Boolean, presets: PresetActions) {
    val save = presets.onSave ?: return
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SweetenPreset?>(null) }
    val current = presets.saved.firstOrNull { it.matches(presets.inUse) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (presets.saved.isEmpty()) {
            Text(
                "Save a set of offsets to switch back to it later.",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            var open by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { open = true }, Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("My $kind presets", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(current?.name ?: if (moved) "Unsaved" else "None in use", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(" ▼", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    for (p in presets.saved) {
                        DropdownMenuItem(
                            text = { Text(p.name, fontWeight = if (p == current) FontWeight.Bold else FontWeight.Normal) },
                            onClick = { open = false; presets.onApply?.invoke(p) },
                            trailingIcon = presets.onDelete?.let {
                                { TextButton(onClick = { open = false; deleting = p }) { Text("Delete") } }
                            },
                        )
                    }
                }
            }
        }
        TextButton(onClick = { naming = true }, enabled = moved) { Text("Save as…") }
    }
    if (naming) {
        var name by remember { mutableStateOf(current?.name.orEmpty()) }
        val clean = SweetenPreset.clean(name)
        val replaces = presets.saved.any { it.name == clean }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text("Save these offsets") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = name, onValueChange = { name = it.take(SweetenPreset.MAX_NAME) },
                        label = { Text("Name") }, singleLine = true,
                    )
                    Text(
                        if (replaces) "Replaces the saved \"$clean\"." else "Kept for every $kind tuning.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { save(clean); naming = false }, enabled = clean.isNotEmpty()) { Text(if (replaces) "Replace" else "Save") }
            },
            dismissButton = { TextButton(onClick = { naming = false }) { Text("Cancel") } },
        )
    }
    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete \"${p.name}\"?") },
            text = { Text("The offsets in use stay as they are.") },
            confirmButton = { TextButton(onClick = { presets.onDelete?.invoke(p.name); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}


/** How far a sweeter tuning offset may move a string, cents. */
const val MAX_SWEETEN_CENTS = 20.0

/** A small pill for Auto or a string: outlined, filled when picked, its text bold when it's the string heard. */
@Composable
private fun StringPill(text: String, selected: Boolean, modifier: Modifier, bold: Boolean = false, color: Color = Color.Unspecified, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier.height(30.dp).clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .border(1.dp, if (selected) Color.Transparent else MaterialTheme.colorScheme.outline, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            color = if (color != Color.Unspecified) color
            else if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        )
    }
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
    // Deeper on a phone held upright, where there's height to spare and the bands are narrow.
    val window = LocalWindowInfo.current.containerSize
    val deep = window.height > window.width && with(LocalDensity.current) { window.width.toDp() } < PHONE_WIDTH
    val noteHeight = if (deep) 96.dp else 44.dp
    val partialHeight = if (deep) 30.dp else 16.dp
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for ((label, partial, height) in listOf(Triple("Note", 0, noteHeight), Triple("2nd", 2, partialHeight), Triple("4th", 4, partialHeight))) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.width(38.dp), style = MaterialTheme.typography.labelSmall, color = quiet)
                StrobeStripes(view, partial, height, dim) { frame }
            }
        }
        Text(
            "Still: in tune  ·  drifting right: sharp, left: flat",
            style = MaterialTheme.typography.bodySmall, color = quiet,
        )
    }
}

/** Narrower than this, upright, is a phone's screen. */
private val PHONE_WIDTH = 600.dp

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
    // It appears where the note is, and glides from there from reading to reading.
    val needle = remember { Animatable(0f) }
    var shown by remember { mutableStateOf(false) }
    val aim = cents?.coerceIn(-50.0, 50.0)?.toFloat()
    LaunchedEffect(aim) {
        if (aim != null) if (shown) needle.animateTo(aim) else needle.snapTo(aim)
        shown = aim != null
    }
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
        if (cents != null && shown) {
            val color = centsColor(cents).copy(alpha = alpha)
            val at = x(needle.value)
            drawLine(color, Offset(at, 0f), Offset(at, mid + 8.dp.toPx()), 4.dp.toPx())
            drawCircle(color, 6.dp.toPx(), Offset(at, mid))
        }
    }
}
