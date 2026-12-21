package com.openlattice.chronicle.services.lifecycle

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.openlattice.chronicle.utils.recoverLocalFailure
import com.openlattice.chronicle.android.ChronicleUsageEventType
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.sink.SystemEventSampleSink
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SystemEventSampleEntry
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors

/**
 * A System Events row Chronicle records itself (package `android`, a [ChronicleUsageEventType] code of 0x10000 and
 * above). Nothing here reads content: a user switch carries no user name, a clock change only its shift.
 */
data class SystemEventObservation(
    val code: Int,
    val timestampMillis: Long,
    /** CLOCK_SET_MANUALLY only: how far the wall clock moved, in milliseconds (positive is forward). */
    val clockShiftMillis: Long? = null,
    /** ANDROID_UPDATED only: Build.VERSION.RELEASE, SDK_INT, INCREMENTAL and SECURITY_PATCH now, and the release before. */
    val androidVersion: String? = null,
    val androidSdk: Int? = null,
    val androidBuild: String? = null,
    val securityPatch: String? = null,
    val previousAndroidVersion: String? = null,
)

/**
 * Broadcasts that give System Events rows. All are delivered only to receivers registered at run time, and none needs
 * a permission:
 * - ACTION_USER_BACKGROUND / ACTION_USER_FOREGROUND: FLAG_RECEIVER_REGISTERED_ONLY (android-15.0.0_r1
 *   UserController.java:3302-3321), sent when this user leaves or returns to the screen.
 * - ACTION_MANAGED_PROFILE_AVAILABLE / UNAVAILABLE: "only sent to registered receivers" (Intent.java:4379-4391), sent
 *   to the main user when the work profile is turned on or off.
 * - ACTION_TIME_CHANGED: sent when the clock is set by hand or by the network time; [clockShift] keeps only a real move.
 * - PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED (API 23): registered receivers only; the new state is read from
 *   PowerManager.isDeviceIdleMode.
 */
fun systemEventActions(): List<String> = listOf(
    Intent.ACTION_USER_BACKGROUND, Intent.ACTION_USER_FOREGROUND,
    Intent.ACTION_MANAGED_PROFILE_AVAILABLE, Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE,
    Intent.ACTION_TIME_CHANGED, PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED,
)

/**
 * The row for one broadcast. [deviceIdle] is PowerManager.isDeviceIdleMode read at receipt; [clockShiftMillis] is
 * [clockShift]'s result for a time change, and a time change without a real shift gives no row.
 */
fun systemEventFor(action: String?, timestampMillis: Long, deviceIdle: Boolean? = null,
                   clockShiftMillis: Long? = null): SystemEventObservation? = when (action) {
    Intent.ACTION_USER_BACKGROUND -> SystemEventObservation(ChronicleUsageEventType.USER_BACKGROUND.value, timestampMillis)
    Intent.ACTION_USER_FOREGROUND -> SystemEventObservation(ChronicleUsageEventType.USER_FOREGROUND.value, timestampMillis)
    Intent.ACTION_MANAGED_PROFILE_AVAILABLE ->
        SystemEventObservation(ChronicleUsageEventType.WORK_PROFILE_AVAILABLE.value, timestampMillis)
    Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE ->
        SystemEventObservation(ChronicleUsageEventType.WORK_PROFILE_UNAVAILABLE.value, timestampMillis)
    Intent.ACTION_TIME_CHANGED -> clockShiftMillis?.let {
        SystemEventObservation(ChronicleUsageEventType.CLOCK_SET_MANUALLY.value, timestampMillis, clockShiftMillis = it)
    }
    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> deviceIdle?.let {
        SystemEventObservation(
            if (it) ChronicleUsageEventType.DOZE_ENTERED.value else ChronicleUsageEventType.DOZE_EXITED.value,
            timestampMillis)
    }
    else -> null
}

/** Network time corrections of up to this size are drift, not a clock set by hand. */
const val CLOCK_SHIFT_THRESHOLD_MILLIS = 2_000L

/**
 * How far the wall clock moved since the last reading: the wall clock minus the time since boot stays constant while
 * nobody sets the clock, so a change in that difference is the shift. [previousOffsetMillis] is that difference at the
 * last reading (null on the first); returns null when there is nothing to compare or the move is only drift.
 */
fun clockShift(previousOffsetMillis: Long?, wallMillis: Long, elapsedMillis: Long): Long? {
    val shift = (wallMillis - elapsedMillis) - (previousOffsetMillis ?: return null)
    return shift.takeIf { kotlin.math.abs(it) > CLOCK_SHIFT_THRESHOLD_MILLIS }
}

/** An Android update as a System Events row: the release, API level, build and patch now, and the release before. */
fun androidUpdatedEvent(previousRelease: String?, timestampMillis: Long): SystemEventObservation =
    SystemEventObservation(ChronicleUsageEventType.ANDROID_UPDATED.value, timestampMillis,
        androidVersion = Build.VERSION.RELEASE, androidSdk = Build.VERSION.SDK_INT,
        androidBuild = Build.VERSION.INCREMENTAL, securityPatch = Build.VERSION.SECURITY_PATCH?.takeIf { it.isNotBlank() },
        previousAndroidVersion = previousRelease)

/** [observation] as its queued row: package `android`, the device zone, no usage identity. */
fun SystemEventObservation.toSampleEntry(id: String = UUID.randomUUID().toString()): SystemEventSampleEntry =
    SystemEventSampleEntry(
        id = id,
        timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli(timestampMillis), ZoneOffset.UTC).toString(),
        timezone = TimeZone.getDefault().id,
        eventType = code,
        interactionType = usageInteractionType(code),
        appPackageName = ANDROID_SYSTEM_PACKAGE,
        androidVersion = androidVersion,
        androidSdk = androidSdk,
        androidBuild = androidBuild,
        securityPatch = securityPatch,
        previousAndroidVersion = previousAndroidVersion,
        clockShiftMillis = clockShiftMillis,
    )

/**
 * Writes Chronicle's own System Events rows to the System Events queue, off the caller's thread, only while System
 * Events is on for the enrollment and its scope admits the row's time.
 */
object SystemEventRecorder {
    private const val TAG = "SystemEventRecorder"
    private val executor = Executors.newSingleThreadExecutor()
    private const val CLOCK_PREFS = "chronicle_system_event_clock"
    private const val KEY_WALL_MINUS_ELAPSED = "wall_minus_elapsed"

    /** Records the row for a broadcast [intent], reading Doze and the clock shift at receipt. */
    fun recordBroadcast(context: Context, intent: Intent) {
        val now = System.currentTimeMillis()
        val appContext = context.applicationContext
        val observation = when (intent.action) {
            PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> systemEventFor(intent.action, now,
                deviceIdle = appContext.getSystemService(PowerManager::class.java)?.isDeviceIdleMode)
            Intent.ACTION_TIME_CHANGED -> systemEventFor(intent.action, now, clockShiftMillis = readClockShift(appContext, now))
            else -> systemEventFor(intent.action, now)
        } ?: return
        executor.execute { record(appContext, observation) }
    }

    /**
     * Remembers wall clock minus elapsed realtime, so the next ACTION_TIME_CHANGED can say how far the clock moved.
     * Called when the receiver is registered, then after each time change.
     */
    fun rememberClock(context: Context) {
        context.getSharedPreferences(CLOCK_PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_WALL_MINUS_ELAPSED, System.currentTimeMillis() - SystemClock.elapsedRealtime()).apply()
    }

    private fun readClockShift(context: Context, now: Long): Long? {
        val prefs = context.getSharedPreferences(CLOCK_PREFS, Context.MODE_PRIVATE)
        val previous = if (prefs.contains(KEY_WALL_MINUS_ELAPSED)) prefs.getLong(KEY_WALL_MINUS_ELAPSED, 0) else null
        val elapsed = SystemClock.elapsedRealtime()
        prefs.edit().putLong(KEY_WALL_MINUS_ELAPSED, now - elapsed).apply()
        return clockShift(previous, now, elapsed)
    }

    /** Writes [observation] now, on the calling thread; returns whether the row was stored. */
    fun record(context: Context, observation: SystemEventObservation): Boolean = recoverLocalFailure({
        val source = AndroidCollectionSource.DEVICE_LIFECYCLE
        val scope = ResearchPersistenceGate.observationScope(context, source)
        if (scope == null || !scope.admits(observation.timestampMillis)) false
        else SystemEventSampleSink(ChronicleDb.getInstance(context).systemEventSampleDao(),
            ResearchPersistenceGate.guard(context, source)).write(listOf(observation.toSampleEntry())) is ModuleResult.Ok
    }) { error ->
        Log.w(TAG, "System Events row not stored: ${error.javaClass.simpleName}")
        false
    }
}
