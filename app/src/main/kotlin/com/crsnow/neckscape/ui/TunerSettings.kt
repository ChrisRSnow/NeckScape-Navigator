package com.crsnow.neckscape.ui

import com.crsnow.neckscape.bridge.SettingsStore
import com.crsnow.neckscape.theory.MicResponse
import com.crsnow.neckscape.theory.TunerInstruments

/**
 * The tuner's settings, kept between launches in a [SettingsStore] (private preferences on
 * Android, the settings file on desktop): concert pitch, sensitivity, room tones and sweeter
 * tuning offsets. The one place that knows their keys, defaults and ranges; [NeckScapeViewModel] loads
 * them at start ([NeckScapeViewModel.attachTunerSettings]) and saves each change.
 */
class TunerSettingsRepository(private val store: SettingsStore) {
    var referenceA: Double
        get() = store.get(KEY_REFERENCE_A)?.toDoubleOrNull()?.takeIf { it.isFinite() }?.coerceIn(MIN_REFERENCE_A, MAX_REFERENCE_A) ?: 440.0
        // A whole number as it always was, which an earlier version can read.
        set(value) = store.put(KEY_REFERENCE_A, concertPitch(value).toString().removeSuffix(".0"))

    var thresholdDb: Int
        get() = store.get(KEY_THRESHOLD)?.toIntOrNull()?.coerceIn(MIN_TUNER_THRESHOLD_DB, MAX_TUNER_THRESHOLD_DB) ?: TUNER_THRESHOLD_DB
        set(value) = store.put(KEY_THRESHOLD, value.coerceIn(MIN_TUNER_THRESHOLD_DB, MAX_TUNER_THRESHOLD_DB).toString())

    var ignoreRoomTones: Boolean
        get() = store.get(KEY_IGNORE_ROOM_TONES)?.toBooleanStrictOrNull() ?: TUNER_IGNORE_ROOM_TONES
        set(value) = store.put(KEY_IGNORE_ROOM_TONES, value.toString())

    /** Sweeter tuning offsets for an instrument type ([kind]): each string's offset in cents, the top string first. */
    fun sweetening(kind: String): List<Double> =
        store.get(KEY_SWEETEN + kind)?.split(",")?.mapNotNull { it.trim().toDoubleOrNull() }
            ?.map { it.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS) } ?: emptyList()

    fun setSweetening(kind: String, cents: List<Double>) =
        store.put(KEY_SWEETEN + kind, cents.joinToString(",") { it.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS).toString() })

    /** Every type's offsets, for the types that have any. */
    fun sweetenings(): Map<String, List<Double>> = KINDS.associateWith(::sweetening).filterValues { it.isNotEmpty() }

    /**
     * The user's saved sweeter tuning offsets for an instrument type ([kind]), in the order saved. Kept one to a
     * line, the name then a tab then the offsets; a line that doesn't read back is skipped.
     */
    fun sweetenPresets(kind: String): List<SweetenPreset> =
        store.get(KEY_PRESETS + kind).orEmpty().lines().mapNotNull { line ->
            val name = line.substringBefore('\t', "").trim()
            if (name.isEmpty()) return@mapNotNull null
            val cents = line.substringAfter('\t').split(",").filter { it.isNotBlank() }
                .map { it.trim().toDoubleOrNull()?.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS) ?: return@mapNotNull null }
            SweetenPreset(name, cents)
        }

    fun setSweetenPresets(kind: String, presets: List<SweetenPreset>) =
        store.put(KEY_PRESETS + kind, presets.joinToString("\n") { p ->
            SweetenPreset.clean(p.name) + "\t" + p.cents.joinToString(",") { it.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS).toString() }
        })

    /** Every type's saved presets, for the types that have any. */
    fun allSweetenPresets(): Map<String, List<SweetenPreset>> = KINDS.associateWith(::sweetenPresets).filterValues { it.isNotEmpty() }

    /** The microphone's response file, as its points, and the file's name; null for none. */
    var micResponse: Pair<String, MicResponse>?
        get() {
            val name = store.get(KEY_MIC_NAME)?.takeIf { it.isNotEmpty() } ?: return null
            return MicResponse.parse(store.get(KEY_MIC_POINTS).orEmpty())?.let { name to it }
        }
        set(value) {
            store.put(KEY_MIC_POINTS, value?.second?.toText().orEmpty())
            store.put(KEY_MIC_NAME, value?.first.orEmpty())
        }

    companion object {
        /** The instrument types the tuner keeps offsets for: the neck's guitar or bass, and the bowed instruments. */
        val KINDS: List<String> = listOf("Guitar", "Bass") + TunerInstruments.all.map { it.name }
        private const val KEY_REFERENCE_A = "tuner.referenceA"
        private const val KEY_THRESHOLD = "tuner.thresholdDb"
        private const val KEY_IGNORE_ROOM_TONES = "tuner.ignoreRoomTones"
        private const val KEY_SWEETEN = "tuner.sweeten."
        private const val KEY_PRESETS = "tuner.sweetenPresets."
        private const val KEY_MIC_NAME = "tuner.micResponseName"
        private const val KEY_MIC_POINTS = "tuner.micResponse"
    }
}

/** Sweeter tuning offsets the user saved under a [name]: each string's offset in cents, the top string first. */
data class SweetenPreset(val name: String, val cents: List<Double>) {
    /** Whether it's the same as the offsets in use: trailing zeros (strings left alone) don't count. */
    fun matches(sweeten: List<Double>) = cents.dropLastWhile { it == 0.0 } == sweeten.dropLastWhile { it == 0.0 }

    companion object {
        /** The longest name kept. */
        const val MAX_NAME = 40

        /** A name as kept: one line, no tabs, trimmed, at most [MAX_NAME] characters. */
        fun clean(name: String) = name.replace(Regex("[\\t\\r\\n]+"), " ").trim().take(MAX_NAME).trim()
    }
}
