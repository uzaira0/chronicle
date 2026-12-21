package com.openlattice.chronicle.services.upload

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.lifecycle.SystemEventRecorder
import com.openlattice.chronicle.services.lifecycle.androidUpdatedEvent
import com.openlattice.chronicle.storage.DiagnosticDetail
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

private const val RECORDS_TAG = "ChronicleDiagnostics"
internal const val DIAGNOSTIC_STATE_PREFS = "chronicle_diagnostic_state"
private const val KEY_APP_VERSION = "app_version"
private const val KEY_ANDROID_VERSION = "android_version"
private const val KEY_ANDROID_RELEASE = "android_release"
private const val KEY_STANDBY_BUCKET = "standby_bucket"
private const val KEY_BACKGROUND_RESTRICTED = "background_restricted"

/**
 * Records one Chronicle Diagnostics occurrence for the enrollment that observed it, only while Upload Diagnostics is
 * accepted and [occurredAtMillis] lies inside its admitted time. [idSeed] names the occurrence; with the owner scope
 * it becomes the row's stable id, so a retry after a process death records it once. Returns whether it was recorded.
 */
internal fun recordChronicleDiagnostic(
    context: Context,
    issue: LocalOperationalIssue,
    detail: DiagnosticDetail,
    occurredAtMillis: Long,
    idSeed: String,
    family: LocalUploadModuleFamily = LocalUploadModuleFamily.APP_RUNTIME,
): Boolean = recoverLocalFailure({
    val gate = ResearchPersistenceGate
    val owner = gate.captureOwner(context)
    owner != null && gate.runIfExpectedOwner(context, owner) {
        val scope = gate.observationScope(context, AndroidCollectionSource.UPLOAD_DIAGNOSTICS)
        if (scope == null || !scope.admits(occurredAtMillis)) return@runIfExpectedOwner false
        // nosemgrep: chronicle-uuid-from-string -- the owner scope and the occurrence name identify one diagnostic across retries.
        val id = UUID.nameUUIDFromBytes("${issue.name}:$idSeed:${scope.key}".toByteArray(Charsets.UTF_8)).toString()
        LocalUploadDiagnosticsStore.of(context).recordOperationalOnce(id, family, issue,
            Instant.ofEpochMilli(occurredAtMillis).atOffset(ZoneOffset.UTC), detail = detail)
        true
    } == true
}) { e ->
    Log.w(RECORDS_TAG, "Could not record ${issue.name}: ${e.javaClass.simpleName}")
    false
}

/** A remembered value that changed: what it was (null on the first reading) and what it is now. */
internal data class StateChange<T>(val before: T?, val after: T)

/**
 * Compares [now] with the value remembered under [key] and returns the change, or null when it is the same. The new
 * value is remembered only by [commit], after the change has been recorded, so a failed record is retried next time.
 */
internal class RememberedState(private val prefs: android.content.SharedPreferences) {
    fun changed(key: String, now: String): StateChange<String>? {
        val before = prefs.getString(key, null)
        return if (before == now) null else StateChange(before, now)
    }

    fun commit(key: String, now: String) {
        prefs.edit().putString(key, now).apply()
    }
}

/** Chronicle's own version as the participant sees it in Settings, with its build number. */
internal fun chronicleVersion(): String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

/** Android's release, API level, security patch and incremental build; a change in any of them is an update. */
internal fun androidVersion(): String = buildString {
    append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}")
    Build.VERSION.SECURITY_PATCH?.takeIf { it.isNotBlank() }?.let { append(", patch $it") }
    append(", build ${Build.VERSION.INCREMENTAL})")
}

/**
 * Records a Chronicle update (CHRONICLE_UPDATED, Chronicle Diagnostics) and an Android update (ANDROID_UPDATED, a
 * System Events row) when the version differs from the one remembered at the last check. The first check after
 * install remembers the versions without a row, because there is no earlier version to compare with. Called at the
 * start of each sync, beside the process exits.
 */
fun recordVersionChanges(context: Context, nowMillis: Long = System.currentTimeMillis()) {
    val prefs = context.getSharedPreferences(DIAGNOSTIC_STATE_PREFS, Context.MODE_PRIVATE)
    val state = RememberedState(prefs)
    state.changed(KEY_APP_VERSION, chronicleVersion())?.let { change ->
        val recorded = change.before == null || recordChronicleDiagnostic(context, LocalOperationalIssue.CHRONICLE_UPDATED,
            DiagnosticDetail(appVersionBefore = change.before, appVersionAfter = change.after), nowMillis,
            "${change.before}->${change.after}")
        if (recorded) state.commit(KEY_APP_VERSION, change.after)
    }
    state.changed(KEY_ANDROID_VERSION, androidVersion())?.let { change ->
        val recorded = change.before == null || SystemEventRecorder.record(context,
            androidUpdatedEvent(prefs.getString(KEY_ANDROID_RELEASE, null), nowMillis))
        if (recorded) {
            state.commit(KEY_ANDROID_VERSION, change.after)
            state.commit(KEY_ANDROID_RELEASE, Build.VERSION.RELEASE)
        }
    }
}

/**
 * Chronicle's own standby bucket (`UsageStatsManager.getAppStandbyBucket`, API 28, no permission) and background
 * restriction (`ActivityManager.isBackgroundRestricted`, API 28, no permission), recorded when either changes. Both
 * explain gaps: a RESTRICTED or RARE bucket defers Chronicle's jobs, and a restriction set by the participant stops
 * them. Sampled at the start of each sync, off the main thread.
 */
fun recordChronicleStandbyState(context: Context, nowMillis: Long = System.currentTimeMillis()) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
    val state = RememberedState(context.getSharedPreferences(DIAGNOSTIC_STATE_PREFS, Context.MODE_PRIVATE))
    context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket?.let { bucket ->
        state.changed(KEY_STANDBY_BUCKET, bucket.toString())?.let { change ->
            if (recordChronicleDiagnostic(context, LocalOperationalIssue.CHRONICLE_STANDBY_BUCKET,
                    DiagnosticDetail(standbyBucket = bucket), nowMillis, "$nowMillis:$bucket")) {
                state.commit(KEY_STANDBY_BUCKET, change.after)
            }
        }
    }
    context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted?.let { restricted ->
        state.changed(KEY_BACKGROUND_RESTRICTED, restricted.toString())?.let { change ->
            if (recordChronicleDiagnostic(context, LocalOperationalIssue.CHRONICLE_BACKGROUND_RESTRICTION,
                    DiagnosticDetail(backgroundRestricted = restricted), nowMillis, "$nowMillis:$restricted")) {
                state.commit(KEY_BACKGROUND_RESTRICTED, change.after)
            }
        }
    }
}

/**
 * One read of the usage log: the window asked for and how many rows Android returned. [windowStartMillis] and
 * [windowEndMillis] identify the read, so a poll retried over the same window records it once.
 */
fun recordUsageLogRead(context: Context, windowStartMillis: Long, windowEndMillis: Long, rowsReturned: Int,
                       nowMillis: Long = System.currentTimeMillis()) {
    recordChronicleDiagnostic(context, LocalOperationalIssue.USAGE_LOG_READ, DiagnosticDetail(
        readWindowStart = Instant.ofEpochMilli(windowStartMillis).atOffset(ZoneOffset.UTC).toString(),
        readWindowEnd = Instant.ofEpochMilli(windowEndMillis).atOffset(ZoneOffset.UTC).toString(),
        rowsReturned = rowsReturned,
    ), nowMillis, "$windowStartMillis-$windowEndMillis", LocalUploadModuleFamily.USAGE_LIFECYCLE)
}
