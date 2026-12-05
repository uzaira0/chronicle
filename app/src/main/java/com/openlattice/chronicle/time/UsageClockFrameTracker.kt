package com.openlattice.chronicle.time

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import java.security.SecureRandom
import kotlin.math.abs

/**
 * The wall-clock steps Android's UsageStats has applied to its stored history, summed as [UsageClockFrame.shift], so
 * the usage cursor and the boundaries compared with UsageStats times move by the same amount as the history.
 *
 * UsageStatsService.checkAndGetTimeLocked keeps a reference of wall time minus elapsed time. When that difference moves
 * by more than two seconds it moves every stored interval file by the step (UsageStatsDatabase.onTimeChanged, logged
 * on the 4 Dec emulator run as "files moved: 4") and takes the new value as its reference. A reboot takes a new
 * reference and moves nothing. [observe] applies the same rule to a reference of its own. It runs at boot, after an
 * app update, on TIME_SET and around every usage poll: a step read later than UsageStats read it is the same step.
 *
 * The recorded device times themselves are not changed: events go up with the times UsageStats returns.
 */
class UsageClockFrameTracker internal constructor(
    private val prefs: SharedPreferences,
    private val wall: () -> Long,
    private val elapsed: () -> Long,
    private val boot: () -> Int,
) {
    /** Reads the clocks, records a step or a new boot, and returns the current frame. */
    fun observe(): UsageClockFrame = synchronized(LOCK) {
        val wallNow = wall()
        val elapsedNow = elapsed()
        val bootNow = boot()
        val reference = wallNow - elapsedNow
        if (!prefs.contains(EPOCH)) {
            val epoch = generateSequence { RANDOM.nextLong() }.first { it != 0L }
            write(epoch, 0, reference, bootNow, elapsedNow)
            return UsageClockFrame(epoch, 0)
        }
        val epoch = prefs.getLong(EPOCH, 0)
        val shift = prefs.getLong(SHIFT, 0)
        // Elapsed time restarts at boot; a lower reading is another boot even if the boot count is unavailable.
        val sameBoot = prefs.getInt(BOOT, Int.MIN_VALUE) == bootNow && elapsedNow >= prefs.getLong(ELAPSED, Long.MAX_VALUE)
        if (!sameBoot) {
            write(epoch, shift, reference, bootNow, elapsedNow)
            return UsageClockFrame(epoch, shift)
        }
        val step = reference - prefs.getLong(REFERENCE, reference)
        if (abs(step) > STEP_MILLIS) {
            write(epoch, shift + step, reference, bootNow, elapsedNow)
            return UsageClockFrame(epoch, shift + step)
        }
        // Nothing to write: the elapsed reading kept from earlier in this boot still detects the next boot.
        UsageClockFrame(epoch, shift)
    }

    private fun write(epoch: Long, shift: Long, reference: Long, boot: Int, elapsed: Long) {
        checkLocalStoreWrite(prefs.edit().putLong(EPOCH, epoch).putLong(SHIFT, shift).putLong(REFERENCE, reference)
            .putInt(BOOT, boot).putLong(ELAPSED, elapsed).commit()) { "Unable to persist the usage clock frame" }
    }

    companion object {
        // AOSP UsageStatsService.TIME_CHANGE_THRESHOLD_MILLIS.
        private const val STEP_MILLIS = 2_000L
        private const val PREFS = "usage_clock_frame"
        private const val EPOCH = "epoch"
        private const val SHIFT = "shift"
        private const val REFERENCE = "wall_minus_elapsed"
        private const val BOOT = "boot_count"
        private const val ELAPSED = "elapsed"
        private val LOCK = Any()
        private val RANDOM = SecureRandom()

        fun of(context: Context): UsageClockFrameTracker {
            val app = context.applicationContext
            return UsageClockFrameTracker(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE), System::currentTimeMillis,
                SystemClock::elapsedRealtime) { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }
        }
    }
}
