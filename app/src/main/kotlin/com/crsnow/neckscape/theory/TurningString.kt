package com.crsnow.neckscape.theory

import kotlin.math.abs
import kotlin.math.pow

/**
 * One analysis' pitch: [at] is the middle of what was read, in samples fed; [speed] is how fast the pitch was
 * moving, in cents a second (+ rising), give or take [unsure].
 */
internal class Reading(val hz: Double, val at: Long, val speed: Double = 0.0, val unsure: Double = 0.0)

/**
 * Keeps up with a string while it's being turned.
 *
 * The middle of a note's last few readings is steady, but late: a reading is the average over a frame, so it was
 * true a tenth of a second ago, and the middle one of five is a tenth older still. With a peg turned 40 cents in
 * half a second, the needle trailed it by 25. Knowing how fast the pitch was moving in each ([PitchSpeed]), the last
 * few can each be brought up to now instead: that left 8.
 *
 * A string at rest is better left to the middle of the last few, so how much of the difference is made up goes by
 * how far its speed stands clear of what can be told, and of the wavering a double bass' notes have on their own.
 * Vibrato, or two strings beating, turns back again and again, and would be overshot every time: it isn't followed.
 */
internal class TurningString(private val sampleRate: Int) {
    /** How fast the pitch given is moving now, cents a second (+ rising): 0 for a string at rest, or none that's clear. */
    var speed = 0.0
        private set

    /** How far apart the last [CARRIED] readings are, in cents, once brought up to now. */
    var spread = 0.0
        private set

    /** How much of the difference between the middle of the last few and what they say of now is made up, 0 to 1. */
    private var share = 0.0
    /** The last speed that was clearly up or down; and the readings since that changed, and since it changed before that. */
    private var way = 0.0
    private var sinceBack = LONG
    private var sinceBackBefore = LONG

    /** Another note, or none. */
    fun reset() {
        speed = 0.0
        share = 0.0
        way = 0.0
        sinceBack = LONG
        sinceBackBefore = LONG
    }

    /** The pitch [now] (in samples fed), from the last few readings of one note, oldest first. */
    fun pitch(recent: List<Reading>, now: Long): Double {
        val last = recent.takeLast(CARRIED)
        val latest = last.last()
        val before = last.getOrNull(last.size - 2)
        val clear = maxOf(CLEAR_SPEED, CLEAR_ERRORS * latest.unsure)
        sinceBack++
        sinceBackBefore++
        if (abs(latest.speed) >= clear) {
            if (latest.speed * way < 0) {
                sinceBackBefore = sinceBack
                sinceBack = 0
            }
            way = latest.speed
        }
        val turnsBack = sinceBack < BACK_ONCE || sinceBackBefore < BACK_TWICE
        val moving = if (before == null) 0.0 else speedNow(before, latest)
        if (turnsBack || last.all { abs(it.speed) < REST_SPEED }) share = 0.0
        else if (abs(moving) > clear && (share > 0 || agree(before!!, latest))) share = maxOf(share, 1 - (clear / moving).pow(2))
        speed = moving * share
        val steady = middle(recent.map { it.hz })
        if (share == 0.0) {
            spread = spread(last.map { it.hz })
            return steady
        }
        val carried = last.indices.map { i ->
            var by = moving * (now - latest.at)
            for (j in i until last.size - 1) by += (last[j].speed + last[j + 1].speed) / 2 * (last[j + 1].at - last[j].at)
            last[i].hz * ratio(by / sampleRate)
        }
        spread = spread(carried)
        return steady * ratio(share * cents(middle(carried), steady))
    }

    /**
     * The speed now, from the last two readings: the middle one of the latest's, the gentler of the two (0 if they
     * disagree which way), and what the change in pitch between them makes the latest. A peg that has just stopped
     * shows in the last two before it shows in the first.
     */
    private fun speedNow(before: Reading, latest: Reading): Double {
        val gentler = if (latest.speed * before.speed <= 0) 0.0 else if (abs(latest.speed) < abs(before.speed)) latest.speed else before.speed
        val changed = 2 * cents(latest.hz, before.hz) * sampleRate / (latest.at - before.at) - before.speed
        return middle(listOf(latest.speed, gentler, changed))
    }

    /** Whether the pitch has changed from one reading to the next as their speeds say it should: a turn begins only when it has. */
    private fun agree(before: Reading, latest: Reading): Boolean {
        val due = (before.speed + latest.speed) / 2 * (latest.at - before.at) / sampleRate
        return abs(cents(latest.hz, before.hz) - due) <= AGREE_CENTS + AGREE_SHARE * abs(due)
    }

    private fun middle(values: List<Double>) = values.sorted()[values.size / 2]
    private fun spread(hz: List<Double>) = cents(hz.max(), hz.min())
    private fun ratio(cents: Double) = 2.0.pow(cents / 1200)

    companion object {
        /** Slower than this, cents a second, or than this many times its error, a speed says nothing clear. */
        const val CLEAR_SPEED = 16.0
        const val CLEAR_ERRORS = 3.0
        /** A string is at rest again once its last [CARRIED] speeds are all under this. */
        const val REST_SPEED = 12.0
        const val CARRIED = 3
        /** How far a change in pitch may be from what the speeds say, cents, and as a share of it. */
        const val AGREE_CENTS = 1.0
        const val AGREE_SHARE = 0.3
        /** Readings to wait after the pitch turns back, and after it has done so twice, before following it again. */
        const val BACK_ONCE = 2
        const val BACK_TWICE = 12
        private const val LONG = 1000
    }
}
