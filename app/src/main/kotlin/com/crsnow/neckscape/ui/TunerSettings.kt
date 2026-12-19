package com.crsnow.neckscape.ui

import com.crsnow.neckscape.bridge.SettingsStore
import com.crsnow.neckscape.theory.TunerInstruments

/**
 * The tuner's settings, kept between launches in a [SettingsStore] (private preferences on
 * Android, the settings file on desktop): concert pitch, sensitivity, room tones and sweetened
 * tunings. The one place that knows their keys, defaults and ranges; [NeckScapeViewModel] loads
 * them at start ([NeckScapeViewModel.attachTunerSettings]) and saves each change.
 */
class TunerSettingsRepository(private val store: SettingsStore) {
    var referenceA: Int
        get() = store.get(KEY_REFERENCE_A)?.toIntOrNull()?.coerceIn(MIN_REFERENCE_A, MAX_REFERENCE_A) ?: 440
        set(value) = store.put(KEY_REFERENCE_A, value.coerceIn(MIN_REFERENCE_A, MAX_REFERENCE_A).toString())

    var thresholdDb: Int
        get() = store.get(KEY_THRESHOLD)?.toIntOrNull()?.coerceIn(MIN_TUNER_THRESHOLD_DB, MAX_TUNER_THRESHOLD_DB) ?: TUNER_THRESHOLD_DB
        set(value) = store.put(KEY_THRESHOLD, value.coerceIn(MIN_TUNER_THRESHOLD_DB, MAX_TUNER_THRESHOLD_DB).toString())

    var ignoreRoomTones: Boolean
        get() = store.get(KEY_IGNORE_ROOM_TONES)?.toBooleanStrictOrNull() ?: TUNER_IGNORE_ROOM_TONES
        set(value) = store.put(KEY_IGNORE_ROOM_TONES, value.toString())

    /** A sweetened tuning for an instrument type ([kind]): each string's offset in cents, the top string first. */
    fun sweetening(kind: String): List<Double> =
        store.get(KEY_SWEETEN + kind)?.split(",")?.mapNotNull { it.trim().toDoubleOrNull() }
            ?.map { it.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS) } ?: emptyList()

    fun setSweetening(kind: String, cents: List<Double>) =
        store.put(KEY_SWEETEN + kind, cents.joinToString(",") { it.coerceIn(-MAX_SWEETEN_CENTS, MAX_SWEETEN_CENTS).toString() })

    /** Every type's sweetening that has any. */
    fun sweetenings(): Map<String, List<Double>> = KINDS.associateWith(::sweetening).filterValues { it.isNotEmpty() }

    companion object {
        /** The instrument types the tuner keeps a sweetening for: the neck's guitar or bass, and the bowed instruments. */
        val KINDS: List<String> = listOf("Guitar", "Bass") + TunerInstruments.all.map { it.name }
        private const val KEY_REFERENCE_A = "tuner.referenceA"
        private const val KEY_THRESHOLD = "tuner.thresholdDb"
        private const val KEY_IGNORE_ROOM_TONES = "tuner.ignoreRoomTones"
        private const val KEY_SWEETEN = "tuner.sweeten."
    }
}
