package com.crsnow.neckscape

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.crsnow.neckscape.ui.AudioInput
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The microphone for the tuner, read on its own thread. [askPermission] gets the
 * RECORD_AUDIO permission (asking the first time) and answers whether it's granted.
 *
 * In a debug build, files in the app's files can pick the source and microphone, for comparing
 * them (`adb shell run-as <package> sh -c 'echo mic > files/mic-source'`): mic-source holds
 * unprocessed, voice_recognition, mic or camcorder, and mic-device a microphone's address, such as
 * bottom or back. Which ones opened goes to logcat under [AndroidTunerLog.TAG].
 */
class AndroidAudioInput(
    private val context: Context,
    private val askPermission: (answer: (Boolean) -> Unit) -> Unit,
) : AudioInput {
    private val debug by lazy { context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
    /** The running session's flag: each start gets its own, so a slow old thread can't be revived by the next start. */
    private var running: AtomicBoolean? = null
    private var thread: Thread? = null
    /** Bumped by every start and stop, so a permission answer that comes after a stop starts nothing. */
    private var generation = 0

    @Volatile override var description = ""
        private set

    override fun start(sampleRate: Int, onBlock: (FloatArray, Int) -> Unit, onError: (String) -> Unit) {
        val asked = ++generation
        askPermission { granted ->
            if (asked != generation) return@askPermission
            if (granted) record(sampleRate, onBlock, onError)
            else onError("The tuner needs permission to use the microphone (Settings → Apps → NeckScape → Permissions).")
        }
    }

    @SuppressLint("MissingPermission") // checked by askPermission
    private fun record(sampleRate: Int, onBlock: (FloatArray, Int) -> Unit, onError: (String) -> Unit) {
        halt()
        val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        // The rawest source the phone offers: automatic gain and noise suppression bend a tuner's signal.
        val unprocessed = context.getSystemService(AudioManager::class.java)
            ?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val sources = debugSetting("mic-source")?.let { listOfNotNull(SOURCES[it]) } ?: listOfNotNull(
            MediaRecorder.AudioSource.UNPROCESSED.takeIf { unprocessed },
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        var opened = 0
        val recorder = if (min <= 0) null else sources.firstNotNullOfOrNull { source ->
            opened = source
            runCatching {
                AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT, maxOf(min, 16 * 1024))
            }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED || run { it.release(); false } }
        }
        if (recorder == null) {
            onError("Couldn't open the microphone.")
            return
        }
        microphone(debugSetting("mic-device") ?: "bottom")?.let(recorder::setPreferredDevice)
        val alive = AtomicBoolean(true)
        running = alive
        thread = Thread({
            val block = FloatArray(1024)
            recorder.startRecording()
            val routed = recorder.routedDevice
            val address = if (Build.VERSION.SDK_INT >= 28) routed?.address else null
            val source = SOURCES.entries.firstOrNull { it.value == opened }?.key ?: "$opened"
            val mic = address?.takeIf { it.isNotEmpty() } ?: routed?.productName?.toString().orEmpty()
            description = "${Build.MANUFACTURER} ${Build.MODEL}, $source source" + if (mic.isNotEmpty()) ", $mic microphone" else ""
            if (debug) Log.i(AndroidTunerLog.TAG, "source\t$source\t$mic")
            while (alive.get()) {
                val n = recorder.read(block, 0, block.size, AudioRecord.READ_BLOCKING)
                if (n > 0) onBlock(block, n)
                else if (n < 0) {
                    onError("The microphone stopped (error $n).")
                    break
                }
            }
            recorder.stop()
            recorder.release()
        }, "tuner-mic").apply { start() }
    }

    /**
     * The phone's built-in microphone named [address], if it names them (most do: bottom, back, top).
     * The bottom one is the main microphone, nearest an instrument held below the phone; left to
     * itself a phone may record the raw source from another, such as the back one it uses for video.
     */
    private fun microphone(address: String): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < 28) return null
        return context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address.equals(address, ignoreCase = true) }
    }

    /** A debug build's setting from a file in the app's files, or null. */
    private fun debugSetting(name: String): String? =
        if (!debug) null else File(context.filesDir, name).takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

    override fun stop() {
        generation++
        halt()
    }

    /** Ends the running session, if any, waiting briefly for its thread. */
    private fun halt() {
        running?.set(false)
        running = null
        thread?.join(500)
        thread = null
    }

    private companion object {
        val SOURCES = mapOf(
            "unprocessed" to MediaRecorder.AudioSource.UNPROCESSED,
            "voice_recognition" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
            "mic" to MediaRecorder.AudioSource.MIC,
            "camcorder" to MediaRecorder.AudioSource.CAMCORDER,
        )
    }
}
