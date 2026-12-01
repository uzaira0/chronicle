package com.openlattice.chronicle.collection.device

import com.openlattice.chronicle.collection.core.ObservationScope
import java.util.WeakHashMap

import com.openlattice.chronicle.storage.checkLocalStoreWrite
import com.openlattice.chronicle.utils.UsageAccess
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.collection.NetworkUsageType
import com.openlattice.chronicle.storage.ChronicleDb
import java.time.OffsetDateTime

private const val PREFS = "chronicle_app_network_usage"
private const val KEY_LAST_END = "last_end_millis"
private const val KEY_LAST_ELAPSED = "last_elapsed_millis"
private const val KEY_LAST_BOOT = "last_boot"
private const val KEY_PENDING_START = "pending_start_millis"
private const val KEY_PENDING_ELAPSED = "pending_elapsed_millis"
private const val KEY_PENDING_BOOT = "pending_boot"
private const val KEY_PENDING_END = "pending_end_millis"
private const val KEY_ENROLLMENT = "enrollment_epoch"
private const val KEY_RESET_AT = "reset_at_millis"

private fun SharedPreferences.Editor.clearPendingWindow(): SharedPreferences.Editor =
    remove(KEY_PENDING_END).remove(KEY_PENDING_START).remove(KEY_PENDING_BOOT).remove(KEY_PENDING_ELAPSED)

/**
 * One per-app, per-network usage bucket produced by an [AppNetworkUsageSource]. Carries no id or
 * sample timestamp — [AppNetworkUsageCollectionModule] adds those. Volume counts only.
 */
public data class AppNetworkUsageReading(
    public val packageName: String,
    public val networkType: NetworkUsageType,
    public val rxBytes: Long,
    public val txBytes: Long,
    public val bucketStartMillis: Long,
    public val bucketEndMillis: Long,
)

/** Dependency-inversion seam for reading per-app network usage. Production impl: [AndroidAppNetworkUsageSource]. */
public fun interface AppNetworkUsageSource {
    /** Reads per-app usage buckets accumulated since the last successful read; empty if none. */
    public fun read(): List<AppNetworkUsageReading>

    /** Called only after every returned bucket has been durably queued. */
    public fun acknowledgeRead() {}

    /** Called when mapping or persistence fails so the same window remains retryable. */
    public fun rejectRead() {}
}

/**
 * Production [AppNetworkUsageSource] over `NetworkStatsManager`. Queries the Wi-Fi and cellular
 * summary for the window since the last successful read (a SharedPreferences checkpoint), sums
 * bytes per app, and resolves each uid to a package name (or a `uid:N` form). Volume counts only —
 * never payloads, destinations, domains, or URLs. Reuses the Usage Access grant the app holds.
 */
public class AndroidAppNetworkUsageSource(
    context: Context,
    private val wallAgreesWithServer: (wall: Long, elapsed: Long) -> Boolean = { _, _ -> false },
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val consentEpoch: () -> ObservationScope? = { null },
) : AppNetworkUsageSource {

    public companion object {
        private val sources = WeakHashMap<AndroidAppNetworkUsageSource, Unit>()

        public fun clearCheckpoint(context: Context) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            synchronized(sources) {
                sources.keys.filter { it.prefs == prefs }.forEach { source -> synchronized(source) {
                    source.pendingEndMillis = null
                    source.pendingEnrollment = null
                } }
                checkLocalStoreWrite(prefs.edit().clear().putLong(KEY_RESET_AT, System.currentTimeMillis()).commit()) {
                    "app network checkpoint erasure failed"
                }
            }
        }
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var pendingEndMillis: Long? = null
    private var pendingEnrollment: String? = null

    init { synchronized(sources) { sources[this] = Unit } }

    private fun enrollment(): ObservationScope {
        val server = ChronicleDb.getInstance(appContext).uploadServerDao().getConfiguredServer()
            ?: error("app network enrollment unavailable")
        val start = OffsetDateTime.parse(server.createdAt).toInstant().toEpochMilli()
        val consent = consentEpoch()
        return ObservationScope(
            consent?.key ?: "${server.id}:${server.createdAt}:${server.studyId}:${server.participantId}:${server.sourceRandomDeviceId}",
            maxOf(start, consent?.floorMillis ?: 0),
            consent?.suspended.orEmpty(),
        )
    }

    @Suppress("DEPRECATION") // ConnectivityManager.TYPE_* are the args NetworkStatsManager.querySummary takes.
    @Synchronized
    override fun read(): List<AppNetworkUsageReading> {
        pendingEndMillis = null
        pendingEnrollment = null
        if (!UsageAccess.isGranted(appContext)) {
            // Without Usage Access the summary holds only this app's own traffic. Acknowledging it
            // would move the checkpoint past other apps' usage that Android still holds.
            return emptyList()
        }
        val enrollment = enrollment()
        val window = readWindow(enrollment) ?: return emptyList()
        val nsm = appContext.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
            ?: error("NetworkStatsManager unavailable")
        if (!window.resumed) {
            checkLocalStoreWrite(prefs.edit().putLong(KEY_PENDING_END, window.end).putLong(KEY_PENDING_START, window.start)
                .putLong(KEY_PENDING_ELAPSED, window.elapsed).putInt(KEY_PENDING_BOOT, window.boot).commit()) {
                "app network pending-window commit failed"
            }
        }

        val out = mutableListOf<AppNetworkUsageReading>()
        // Traffic inside a collection pause is not queried; the checkpoint still advances past it. Window edges
        // rely on Android's bucket interpolation: Android 11+ prorates a bucket that straddles a window edge, while
        // API 26-29 adds the active (open) bucket in full to every window it intersects. No API-level fix exists.
        for ((from, to) in enrollment.admittedWindows(window.start, window.end)) {
            out += querySummary(nsm, ConnectivityManager.TYPE_WIFI, NetworkUsageType.WIFI, from, to)
            out += querySummary(nsm, ConnectivityManager.TYPE_MOBILE, NetworkUsageType.CELLULAR, from, to)
        }

        if (!UsageAccess.isGranted(appContext)) return emptyList()

        // The module advances this only after every returned row is durably queued.
        pendingEndMillis = window.end
        pendingEnrollment = enrollment.key
        return out
    }

    /** The window a read covers; [resumed] when it is the persisted pending window of an unacknowledged read. */
    private class ReadWindow(val start: Long, val end: Long, val elapsed: Long, val boot: Int, val resumed: Boolean)

    /** Null when nothing may be read now: an erasure reset, a wall before the floor or rewound by a cold boot, or an empty window. */
    private fun readWindow(enrollment: ObservationScope): ReadWindow? {
        val floor = checkpointFloor(enrollment) ?: return null
        val previous = prefs.getLong(KEY_LAST_END, enrollment.floorMillis)
        val pending = prefs.getLong(KEY_PENDING_END, -1L)
        val elapsed = SystemClock.elapsedRealtime()
        val wall = wallMillis()
        val boot = Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val lastElapsed = prefs.getLong(KEY_LAST_ELAPSED, -1)
        val sameBoot = boot >= 0 && boot == prefs.getInt(KEY_LAST_BOOT, -1) && lastElapsed in 0..elapsed
        if (wall <= floor || wallRewound(previous, wall, sameBoot, elapsed)) return null

        val now = if (pending >= 0L) pending else wall
        val start = when {
            pending >= 0L -> maxOf(floor, prefs.getLong(KEY_PENDING_START, if (previous > pending) floor else previous))
            sameBoot -> maxOf(floor, minOf(previous, now - (elapsed - lastElapsed)))
            previous <= now -> maxOf(previous, floor)
            else -> floor
        }
        if (start >= now) {
            if (pending >= 0L) checkLocalStoreWrite(prefs.edit().clearPendingWindow().commit()) {
                "app network empty pending-window cleanup failed"
            }
            return null
        }
        return ReadWindow(start, now, elapsed, boot, pending >= 0L)
    }

    /** A cold boot can reset the wall while the committed network window is still correct. */
    private fun wallRewound(previous: Long, wall: Long, sameBoot: Boolean, elapsed: Long): Boolean =
        previous > wall && !sameBoot && !wallAgreesWithServer(wall, elapsed)

    /** Re-keys the checkpoint to [enrollment]; null when an erasure reset just restarted it at the current wall. */
    private fun checkpointFloor(enrollment: ObservationScope): Long? {
        val (scope, enrollmentStart) = enrollment
        if (prefs.getString(KEY_ENROLLMENT, null) != scope) {
            checkLocalStoreWrite(prefs.edit().remove(KEY_LAST_END).remove(KEY_LAST_ELAPSED).remove(KEY_LAST_BOOT)
                .clearPendingWindow().putString(KEY_ENROLLMENT, scope).commit()) {
                "app network enrollment checkpoint commit failed"
            }
        }
        val resetAt = prefs.getLong(KEY_RESET_AT, -1L)
        if (consentEpoch() == null && resetAt >= enrollmentStart && !prefs.contains(KEY_LAST_END)) {
            val baseline = maxOf(wallMillis(), enrollmentStart)
            checkLocalStoreWrite(prefs.edit().putLong(KEY_LAST_END, baseline).clearPendingWindow().commit())
            return null
        }
        return maxOf(enrollmentStart, resetAt)
    }

    @Synchronized
    override fun acknowledgeRead() {
        val end = pendingEndMillis ?: return
        if (pendingEnrollment != prefs.getString(KEY_ENROLLMENT, null) || pendingEnrollment != enrollment().key ||
            prefs.getLong(KEY_PENDING_END, -1) != end) {
            pendingEndMillis = null
            pendingEnrollment = null
            return
        }
        checkLocalStoreWrite(prefs.edit().putLong(KEY_LAST_END, end)
            .putLong(KEY_LAST_ELAPSED, prefs.getLong(KEY_PENDING_ELAPSED, -1)).putInt(KEY_LAST_BOOT, prefs.getInt(KEY_PENDING_BOOT, -1))
            .clearPendingWindow().commit()) {
            "app network checkpoint commit failed" }
        pendingEndMillis = null
        pendingEnrollment = null
    }

    @Synchronized
    override fun rejectRead() {
        // Keep the exact pending endpoint, including across process death, so a retry reads the
        // identical window and produces the same deterministic sample ids.
    }

    private fun querySummary(
        nsm: NetworkStatsManager,
        networkType: Int,
        usageType: NetworkUsageType,
        start: Long,
        end: Long,
    ): List<AppNetworkUsageReading> {
        val rxByUid = HashMap<Int, Long>()
        val txByUid = HashMap<Int, Long>()
        val stats: NetworkStats = nsm.querySummary(networkType, null, start, end)
            ?: error("querySummary($usageType) returned null")
        stats.use { s ->
            val bucket = NetworkStats.Bucket()
            while (s.hasNextBucket()) {
                s.getNextBucket(bucket)
                rxByUid[bucket.uid] = (rxByUid[bucket.uid] ?: 0L) + bucket.rxBytes
                txByUid[bucket.uid] = (txByUid[bucket.uid] ?: 0L) + bucket.txBytes
            }
        }

        return rxByUid.keys.groupBy(::packageForUid).map { (packageName, uids) ->
            AppNetworkUsageReading(
                packageName = packageName,
                networkType = usageType,
                rxBytes = uids.sumOf { uid -> rxByUid[uid] ?: 0L },
                txBytes = uids.sumOf { uid -> txByUid[uid] ?: 0L },
                bucketStartMillis = start,
                bucketEndMillis = end,
            )
        }
    }

    private fun packageForUid(uid: Int): String {
        val pkgs = runCatching { appContext.packageManager.getPackagesForUid(uid) }.getOrNull()
        return pkgs?.firstOrNull() ?: "uid:$uid"
    }
}
