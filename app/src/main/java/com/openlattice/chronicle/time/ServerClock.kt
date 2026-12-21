package com.openlattice.chronicle.time

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import java.time.Instant
import java.util.UUID

/**
 * The phone's one mapping between the server's clock and its own wall clock:
 * every phone-side boundary that comes from the server goes through [toPhone] or [toServer].
 *
 * Measured from the status response's `serverTime` (the database's `clock_timestamp()`, millisecond precision),
 * anchored on [SystemClock.elapsedRealtime] at the request midpoint. The HTTP `Date` header was the alternative;
 * its one-second resolution would put every window boundary up to a second off, and it is the proxy's clock, not
 * the database's. Because the anchor is the monotonic clock, a later manual wall-clock change is tracked without
 * a new measurement. A reboot resets elapsed time, so the offset last measured stands until the next status poll
 * (boot, `TIME_SET` and the periodic monitor all poll). A time zone change moves no epoch instant and needs nothing.
 * Before the first measurement the clocks are taken as equal.
 */
class ServerClock internal constructor(
    private val prefs: SharedPreferences,
    private val wall: () -> Long,
    private val elapsed: () -> Long,
    private val boot: () -> Int,
) {
    /** A server instant on this phone's wall clock, in epoch milliseconds. */
    fun toPhone(server: Instant): Long = server.toEpochMilli() - offsetMillis()

    /** A phone wall-clock time as the server's instant. */
    fun toServer(phoneWallMillis: Long): Instant = Instant.ofEpochMilli(phoneWallMillis + offsetMillis())

    /** [sentElapsed] and [receivedElapsed] bracket the request that returned [serverTime]. */
    fun measure(serverTime: Instant, sentElapsed: Long, receivedElapsed: Long) {
        val duration = receivedElapsed - sentElapsed
        val anchor = sentElapsed + duration / 2
        val wallAtAnchor = wall() - (elapsed() - anchor)
        val editor = prefs.edit()
        val previous = prefs.getLong(OFFSET, 0)
        val serverMillis = serverTime.toEpochMilli()
        val offset = serverMillis - wallAtAnchor
        var clockEpoch = prefs.getString(CLOCK_EPOCH, null)
        if (prefs.contains(OFFSET)) {
            val previousAnchor = prefs.getLong(ELAPSED_ANCHOR, 0)
            val previousServer = prefs.getLong(SERVER_AT_ANCHOR, 0)
            val previousUncertainty = prefs.getLong(UNCERTAINTY, 0)
            val sameBoot = prefs.getInt(BOOT, Int.MIN_VALUE) == boot() && anchor >= previousAnchor
            val projectedPreviousServer = previousServer + if (sameBoot) anchor - previousAnchor else 0
            // A server step or reboot breaks the continuity behind elapsed-time capture evidence.
            if (!sameBoot || kotlin.math.abs(projectedPreviousServer - serverMillis) > previousUncertainty + duration) {
                clockEpoch = null
            }
            val wallStepped = sameBoot && kotlin.math.abs(wallAtAnchor - (projectedPreviousServer - previous)) >= 1_000L
            val offsetStepped = kotlin.math.abs(previous - offset) >= 1_000L + previousUncertainty + duration
            if (wallStepped || offsetStepped) {
                val start = prefs.getLong(FRAME_START, Long.MIN_VALUE)
                // A backwards correction can make the previous clock's last time later than the new response.
                val end = maxOf(serverMillis + duration, projectedPreviousServer + previousUncertainty + duration)
                val frames = prefs.getStringSet(FRAMES, emptySet()).orEmpty()
                editor.putStringSet(FRAMES, frames + "$start:$end:$previous")
                    .putLong(FRAME_START, minOf(previousServer - previousUncertainty, serverMillis - duration))
            }
        }
        checkLocalStoreWrite(editor.putLong(UNCERTAINTY, duration)
            .putLong(SERVER_AT_ANCHOR, serverMillis)
            .putLong(ELAPSED_ANCHOR, anchor)
            .putInt(BOOT, boot())
            .putLong(OFFSET, offset)
            .putString(CLOCK_EPOCH, clockEpoch ?: UUID.randomUUID().toString())
            .commit()) { "Unable to persist the server clock" }
    }

    /** The full request duration bounds the uncertainty in the server time at the sampled elapsed instant. */
    internal fun serverTimeBoundsAt(elapsedMillis: Long): LongRange? = boundsAt(prefs.all, elapsedMillis)

    internal fun captureTimeEvidenceAt(elapsedMillis: Long): CaptureClockEvidence? {
        val measurement = prefs.all
        val epoch = measurement[CLOCK_EPOCH] as? String ?: return null
        return boundsAt(measurement, elapsedMillis)?.let { CaptureClockEvidence(it, epoch) }
    }

    internal fun captureClockEpochNow(): String? = captureTimeEvidenceAt(elapsed())?.clockEpoch

    private fun boundsAt(measurement: Map<String, *>, elapsedMillis: Long): LongRange? {
        val anchor = measurement[ELAPSED_ANCHOR] as? Long
        val uncertainty = measurement[UNCERTAINTY] as? Long
        val serverAtAnchor = measurement[SERVER_AT_ANCHOR] as? Long
        if (anchor == null || uncertainty == null || serverAtAnchor == null) return null
        val currentBoot = boot()
        if (currentBoot < 0 || measurement[BOOT] != currentBoot) return null
        if (elapsedMillis < anchor || uncertainty < 0) return null
        val estimate = serverAtAnchor + (elapsedMillis - anchor)
        return (estimate - uncertainty)..(estimate + uncertainty)
    }

    fun serverUpperBoundNow(): Long? = serverTimeBoundsAt(elapsed())?.last

    /** This boot's count, the one a measurement and an elapsed-clock instant are tied to. */
    internal fun bootCount(): Int = boot()

    /** Whether the server's clock was ever measured. */
    internal fun measured(): Boolean = prefs.contains(OFFSET)

    /**
     * The latest server time [elapsedMillis] of boot [bootCount] can have been, from a measurement taken in that boot
     * before or after it: elapsed time runs at the server's rate across manual wall-clock changes. Null without one.
     */
    internal fun serverUpperBoundAt(elapsedMillis: Long, bootCount: Int): Long? {
        if (bootCount < 0 || elapsedMillis < 0) return null
        val measurement = prefs.all.takeIf { it[BOOT] == bootCount } ?: return null
        val anchor = measurement[ELAPSED_ANCHOR] as? Long ?: return null
        val uncertainty = (measurement[UNCERTAINTY] as? Long)?.takeIf { it >= 0 } ?: return null
        val serverAtAnchor = measurement[SERVER_AT_ANCHOR] as? Long ?: return null
        return serverAtAnchor + (elapsedMillis - anchor) + uncertainty
    }

    internal fun wallAgreesWithServer(
        wallMillis: Long = wall(),
        elapsedMillis: Long = elapsed(),
        toleranceMillis: Long = 2_000L,
    ): Boolean {
        val bounds = serverTimeBoundsAt(elapsedMillis) ?: return false
        return bounds.first >= wallMillis - toleranceMillis && bounds.last <= wallMillis + toleranceMillis
    }

    /** Earlier mappings are used only to withhold an uncertain historical sample from upload or destruction. */
    internal fun previousFrames(): List<HistoricalClockFrame> {
        val frames = prefs.getStringSet(FRAMES, emptySet()).orEmpty().map {
            val (first, last, offset) = it.split(':').map(String::toLong)
            HistoricalClockFrame(first..last, offset)
        }
        // A manual retry can run after TIME_SET and before the first fresh status response.
        val upper = serverUpperBoundNow() ?: return frames
        val oldOffset = prefs.getLong(OFFSET, 0)
        if (kotlin.math.abs(offsetMillis() - oldOffset) < 1_000L) return frames
        return frames + HistoricalClockFrame(prefs.getLong(FRAME_START, Long.MIN_VALUE)..upper, oldOffset)
    }

    private fun offsetMillis(currentWall: Long? = null): Long {
        if (!prefs.contains(OFFSET)) return 0
        val anchor = prefs.getLong(ELAPSED_ANCHOR, 0)
        val now = elapsed()
        if (prefs.getInt(BOOT, Int.MIN_VALUE) != boot() || now < anchor) return prefs.getLong(OFFSET, 0)
        return prefs.getLong(SERVER_AT_ANCHOR, 0) + (now - anchor) - (currentWall ?: wall())
    }

    companion object {
        private const val PREFS = "server_clock"
        private const val SERVER_AT_ANCHOR = "server_at_anchor"
        private const val ELAPSED_ANCHOR = "elapsed_anchor"
        private const val BOOT = "boot_count"
        private const val OFFSET = "offset"
        private const val UNCERTAINTY = "request_duration"
        private const val FRAMES = "previous_frames"
        private const val FRAME_START = "frame_start"
        private const val CLOCK_EPOCH = "clock_epoch"

        /** Anchor participant answers and the silence interval to the same clock as the server's history. */
        internal fun nowMillis(context: Context): Long {
            val clock = of(context)
            // A wall-clock step between two reads must not shift this answer off its elapsed-time anchor.
            val wall = clock.wall()
            return wall + clock.offsetMillis(wall)
        }

        fun of(context: Context): ServerClock {
            val app = context.applicationContext
            return ServerClock(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE), System::currentTimeMillis,
                SystemClock::elapsedRealtime) { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }
        }
    }
}

internal data class HistoricalClockFrame(val possibleServerTimes: LongRange, val offset: Long)
