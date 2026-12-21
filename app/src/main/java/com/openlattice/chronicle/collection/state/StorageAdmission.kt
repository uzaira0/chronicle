package com.openlattice.chronicle.collection.state

import android.content.Context
import android.content.SharedPreferences
import com.openlattice.chronicle.utils.recoverLocalFailure
import com.openlattice.chronicle.services.upload.releasePage
import com.openlattice.chronicle.storage.ChronicleDb
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.openlattice.chronicle.collection.DistributionRestrictedRuntime
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.PARTICIPANT_ID
import com.openlattice.chronicle.preferences.STUDY_ID
import com.openlattice.chronicle.services.upload.LOCAL_STORAGE_RESERVE_BYTES
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Persistent pause episode state; unaccepted rows are never evicted. */
internal object StorageAdmission {
    // Sensor callbacks consult this per sample; free space moves slowly, so decide at most this often.
    private const val RECHECK_MS = 30_000L

    private val refreshExecutor = Executors.newSingleThreadExecutor()
    private val refreshPending = AtomicBoolean(false)
    @Volatile private var lastAllowed = false
    @Volatile private var lastCheckedAt = Long.MIN_VALUE
    private var decisionGeneration = 0L

    fun clear(context: Context) = synchronized(this) {
        checkLocalStoreWrite(EncryptedPrefsHelper.getEncryptedPrefs(context).edit()
            .remove(PAUSED).remove(SCOPE).remove(EPISODE_ID).remove(EPISODE_AT)
            .remove(EPISODE_NOTIFIED).remove(EPISODE_RECORDED).commit())
        decisionGeneration++
        lastAllowed = false
        lastCheckedAt = Long.MIN_VALUE
    }

    fun isPaused(context: Context): Boolean {
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        val scope = "${prefs.getString(STUDY_ID, "")}:${prefs.getString(PARTICIPANT_ID, "")}"
        return prefs.getString(SCOPE, null) == scope && prefs.getBoolean(PAUSED, false)
    }

    fun shouldPause(usableBytes: Long, capacity: Long = Long.MAX_VALUE): Boolean =
        usableBytes < minOf(LOCAL_STORAGE_RESERVE_BYTES, capacity / 20)
    fun beginsPauseEpisode(wasPaused: Boolean, usableBytes: Long): Boolean =
        !wasPaused && shouldPause(usableBytes)

    private fun safeDecision(decide: () -> Boolean): Boolean = recoverLocalFailure(decide) { error ->
        runCatching { Log.e("StorageAdmission", "Storage admission unavailable; refusing sensor sample", error) }
        false
    }

    fun allowed(context: Context): Boolean = safeDecision {
        val now = SystemClock.elapsedRealtime()
        if (lastCheckedAt != Long.MIN_VALUE && now - lastCheckedAt < RECHECK_MS) return@safeDecision lastAllowed
        refresh(context.applicationContext)
    }

    /** Sensor callbacks never touch storage or acquire the research persistence gate. */
    fun cachedAllowed(context: Context): Boolean = safeDecision {
        val now = SystemClock.elapsedRealtime()
        if (lastCheckedAt != Long.MIN_VALUE && now - lastCheckedAt < RECHECK_MS) return@safeDecision lastAllowed

        // An expired decision stands while a worker refreshes space, preferences and diagnostics;
        // only a decision that was never made (or was cleared) fails closed.
        if (refreshPending.compareAndSet(false, true)) {
            refreshExecutor.execute {
                try {
                    safeDecision { refresh(context.applicationContext) }
                } finally {
                    refreshPending.set(false)
                }
            }
        }
        lastAllowed
    }

    private fun refresh(context: Context): Boolean {
        val volume = context.filesDir
        val capacity = volume.totalSpace.takeIf { it > 0 } ?: Long.MAX_VALUE
        if (shouldPause(volume.usableSpace, capacity)) {
            freeSpace(ChronicleDb.getInstance(context), volume, capacity)
        }
        return allowed(context, volume.usableSpace, capacity)
    }

    fun allowed(context: Context, usableBytes: Long, capacity: Long = Long.MAX_VALUE): Boolean = safeDecision {
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        val paused = shouldPause(usableBytes, capacity)
        val scope: String
        val generation: Long
        val pending: Pair<String, String>?
        synchronized(this) {
            generation = ++decisionGeneration
            scope = "${prefs.getString(STUDY_ID, "")}:${prefs.getString(PARTICIPANT_ID, "")}"
            pending = pauseEpisode(prefs, scope, paused)
        }
        // Diagnostics take the persistence lease, so never record while holding this monitor.
        pending?.let { (episodeId, occurredAt) -> recordPause(context, prefs, scope, episodeId, occurredAt) }
        if (paused && isPaused(context) && !prefs.getBoolean(EPISODE_NOTIFIED, false)) {
            runCatching {
                if (notifyStoragePause(context)) checkLocalStoreWrite(prefs.edit().putBoolean(EPISODE_NOTIFIED, true).commit())
            }.onFailure { Log.w("StorageAdmission", "Storage pause notice unavailable", it) }
        }
        val resumed = synchronized(this) {
            decisionGeneration == generation && !paused && resumeRecordedEpisode(prefs, scope)
        }
        if (resumed) {
            NotificationManagerCompat.from(context).cancel(STORAGE_PAUSE_NOTIFICATION_ID)
            runCatching { DistributionRestrictedRuntime.drainDirectBootSamples(context) }
                .onFailure { Log.e("StorageAdmission", "Unable to enqueue resumed direct-boot drain", it) }
        }
        synchronized(this) {
            if (decisionGeneration == generation) {
                lastAllowed = !paused
                lastCheckedAt = SystemClock.elapsedRealtime()
            }
        }
        !paused
    }

    private fun recordPause(context: Context, prefs: SharedPreferences, scope: String, episodeId: String, occurredAt: String) {
        runCatching {
            LocalUploadDiagnosticsStore.of(context).recordOperationalOnce(
                episodeId, LocalUploadModuleFamily.LOCAL_STORE,
                LocalOperationalIssue.COLLECTION_PAUSED_STORAGE, OffsetDateTime.parse(occurredAt),
                // A replacement enrollment may own the store by now; never charge it this episode.
                ownerScope = scope,
            )
            synchronized(this) {
                if (prefs.getString(SCOPE, null) == scope && prefs.getString(EPISODE_ID, null) == episodeId &&
                    !prefs.getBoolean(EPISODE_RECORDED, false)) {
                    checkLocalStoreWrite(prefs.edit().putBoolean(EPISODE_RECORDED, true).commit())
                }
            }
        }.onFailure { Log.e("StorageAdmission", "Unable to record storage pause", it) }
    }
}

private const val PAUSED = "collection_storage_paused"
private const val SCOPE = "collection_storage_enrollment_scope"
private const val EPISODE_ID = "collection_storage_pause_episode_id"
private const val EPISODE_AT = "collection_storage_pause_episode_at"
private const val EPISODE_NOTIFIED = "collection_storage_pause_notified"
private const val EPISODE_RECORDED = "collection_storage_pause_episode_recorded"

private fun freeSpace(db: ChronicleDb, volume: java.io.File, capacity: Long) {
    val sql = db.openHelper.writableDatabase
    while (StorageAdmission.shouldPause(volume.usableSpace, capacity)) {
        var released = 0
        db.runInTransaction { released = db.releasePage(pressure = true) }
        if (released == 0) break
        // SQLite performs one vacuum step per returned row.
        sql.query("PRAGMA incremental_vacuum(512)").use { it.moveToLast() }
    }
}

private fun pauseEpisode(prefs: SharedPreferences, scope: String, paused: Boolean): Pair<String, String>? {
    val wasPaused = prefs.getString(SCOPE, null) == scope && prefs.getBoolean(PAUSED, false)
    if (paused) {
        val episodeId = prefs.getString(EPISODE_ID, null)
            .takeIf { wasPaused && !it.isNullOrBlank() }
            ?: UUID.randomUUID().toString()
        if (!wasPaused || prefs.getString(EPISODE_ID, null) != episodeId) {
            checkLocalStoreWrite(prefs.edit().putString(SCOPE, scope).putBoolean(PAUSED, true)
                .putString(EPISODE_ID, episodeId).putString(EPISODE_AT, OffsetDateTime.now().toString())
                .putBoolean(EPISODE_RECORDED, false).putBoolean(EPISODE_NOTIFIED, false).commit())
        }
    }
    // Keep the episode pending across recovery until its stable-ID diagnostic is acknowledged.
    if ((!paused && !wasPaused) || prefs.getBoolean(EPISODE_RECORDED, false)) return null
    return runCatching {
        val episodeId = requireNotNull(prefs.getString(EPISODE_ID, null))
        val occurredAt = prefs.getString(EPISODE_AT, null) ?: OffsetDateTime.now().toString().also {
            checkLocalStoreWrite(prefs.edit().putString(EPISODE_AT, it).commit())
        }
        episodeId to occurredAt
    }.onFailure { Log.e("StorageAdmission", "Unable to record storage pause", it) }.getOrNull()
}

private fun resumeRecordedEpisode(prefs: SharedPreferences, scope: String): Boolean {
    if (prefs.getString(SCOPE, null) != scope || !prefs.getBoolean(PAUSED, false)
        || !prefs.getBoolean(EPISODE_RECORDED, false)) return false
    checkLocalStoreWrite(prefs.edit().putString(SCOPE, scope).putBoolean(PAUSED, false)
        .remove(EPISODE_ID).remove(EPISODE_AT).remove(EPISODE_RECORDED).remove(EPISODE_NOTIFIED).commit())
    return true
}
