package com.crsnow.neckscape

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.crsnow.neckscape.ui.AudioOutput

/** One static AudioTrack per clip; starting a new clip stops and frees the last. */
class AndroidAudioOutput : AudioOutput {
    private var track: AudioTrack? = null

    @Synchronized
    override fun play(pcm: ShortArray, sampleRate: Int) {
        release()
        if (pcm.isEmpty()) return
        // The system can refuse a track (too many open): that note is silent rather than a crash.
        track = runCatching { build(pcm, sampleRate) }.getOrNull()
    }

    private fun build(pcm: ShortArray, sampleRate: Int): AudioTrack =
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
            .apply {
                try {
                    write(pcm, 0, pcm.size)
                    play()
                } catch (e: Exception) {
                    release()
                    throw e
                }
            }

    @Synchronized
    override fun release() {
        track?.run {
            runCatching { stop() }
            release()
        }
        track = null
    }
}
