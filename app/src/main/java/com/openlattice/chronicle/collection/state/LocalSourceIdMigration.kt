package com.openlattice.chronicle.collection.state

import android.content.Context
import android.content.SharedPreferences
import com.openlattice.chronicle.collection.DistributionRestrictedRuntime
import com.openlattice.chronicle.collection.activity.ACTIVITY_REGISTRATION_PREFS
import com.openlattice.chronicle.storage.RetiredModuleIds
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import org.json.JSONException
import org.json.JSONObject

/**
 * The preferences half of the Room migration to version 8: every preference this app keys or fills with a module id
 * moves to the per-platform source id ([RetiredModuleIds]), so consent floors and generations, pending erasures,
 * stopped intervals, pull schedules and capture status carry over. Without it a consent floor stored under `usage_events`
 * would read as 0 under `android_usage_events` and admit data captured before consent.
 *
 * Every store that reads these preferences calls [ensure] first. A value already stored under the new key wins; the old
 * key is always removed. Ids that were dropped (never stored) are removed. A marker makes it run once per install.
 */
internal object LocalSourceIdMigration {
    private const val MARKER_PREFS = "local_source_id_migration"
    private const val MIGRATED = "per_platform_source_ids"

    internal const val ERASURE_FENCE_PREFS = "research_erasure_fence"
    internal const val PULL_SCHEDULE_PREFS = "expansion_pull_schedule"
    internal const val CAPTURE_STATUS_PREFS = "capture_registration_status"
    internal const val CAPTURE_EPISODE_PREFS_PREFIX = "capture_registration_episode_"
    internal const val APPLIED_OPERATIONAL_PREFS = "applied_operational_modules"

    private val FENCE_KEY_PREFIXES = listOf(
        "generation:", "floor:", "consent_server:", "consent_elapsed:", "consent_boot:", "pending_owner:",
        "pending_state:", "stopped_at:", "stopped_elapsed:", "stops:", "accepted_generation:",
    )
    private val FENCE_ID_SETS = listOf("pending", "collecting")
    private val PULL_SCHEDULE_KEY_PREFIXES = listOf("interval_", "lastrun_", "claim_")

    /** The ids that had a capture-status episode file before the per-platform source ids. */
    private val CAPTURE_EPISODE_IDS = listOf("sleep", "activity_recognition")

    @Volatile
    private var migrated = false

    fun ensure(context: Context) {
        if (migrated) return
        synchronized(this) {
            if (migrated) return
            val app = context.applicationContext
            val marker = app.getSharedPreferences(MARKER_PREFS, Context.MODE_PRIVATE)
            if (!marker.getBoolean(MIGRATED, false)) {
                migrate(app)
                checkLocalStoreWrite(marker.edit().putBoolean(MIGRATED, true).commit()) {
                    "Unable to record the source id migration"
                }
            }
            migrated = true
        }
    }

    /** Test seam: forget the in-process flag so the next [ensure] reads the marker again. */
    internal fun resetForTest() = synchronized(this) { migrated = false }

    private fun migrate(context: Context) {
        val fence = context.getSharedPreferences(ERASURE_FENCE_PREFS, Context.MODE_PRIVATE)
        migrateKeySuffixes(fence, FENCE_KEY_PREFIXES) { key, value ->
            if (key.startsWith("pending_state:") && value is String) migrateModuleStateJson(value) else value
        }
        migrateIdSets(fence, FENCE_ID_SETS)
        migrateKeySuffixes(context.getSharedPreferences(PULL_SCHEDULE_PREFS, Context.MODE_PRIVATE), PULL_SCHEDULE_KEY_PREFIXES)
        migrateKeySuffixes(context.getSharedPreferences(CAPTURE_STATUS_PREFS, Context.MODE_PRIVATE), listOf(""))
        CAPTURE_EPISODE_IDS.forEach { oldId -> migrateEpisodeFile(context, oldId) }
        val applied = context.getSharedPreferences(APPLIED_OPERATIONAL_PREFS, Context.MODE_PRIVATE)
        migrateIdSets(applied, applied.all.filterValues { it is Set<*> }.keys)
        val registrations = context.getSharedPreferences(ACTIVITY_REGISTRATION_PREFS, Context.MODE_PRIVATE)
        registrations.all.keys.filter { RetiredModuleIds.SOURCES.containsKey(it) }.forEach { storedId ->
            DistributionRestrictedRuntime.retireStoredActivityRegistration(context, storedId,
                RetiredModuleIds.SOURCES.getValue(storedId))
        }
    }

    /**
     * Moves every key `<prefix><retired id>` to `<prefix><source id>`, and an open stop's `<prefix><retired id>:frame`
     * ([STOP_FRAME]) with it; [transform] rewrites the value on the way. A key whose suffix is a current source id, or
     * not a module id at all, is left alone.
     */
    private fun migrateKeySuffixes(prefs: SharedPreferences, prefixes: List<String>,
                                   transform: (String, Any?) -> Any? = { _, value -> value }) {
        val all = prefs.all
        val editor = prefs.edit()
        var changed = false
        all.forEach { (key, value) ->
            val prefix = prefixes.firstOrNull { key.startsWith(it) } ?: return@forEach
            val suffix = if (key.endsWith(STOP_FRAME)) STOP_FRAME else ""
            val storedId = key.removePrefix(prefix).removeSuffix(suffix)
            if (!RetiredModuleIds.SOURCES.containsKey(storedId) && storedId !in DROPPED_IDS) return@forEach
            val current = RetiredModuleIds.current(storedId)
            editor.remove(key)
            changed = true
            if (current == null) return@forEach
            val newKey = prefix + current.id + suffix
            if (!all.containsKey(newKey)) editor.putAny(newKey, transform(key, value))
        }
        if (changed) checkLocalStoreWrite(editor.commit()) { "Unable to migrate stored source ids" }
    }

    /** Rewrites each string-set value of [keys] (sets of module ids) under the current source ids. */
    private fun migrateIdSets(prefs: SharedPreferences, keys: Collection<String>) {
        val editor = prefs.edit()
        var changed = false
        keys.forEach { key ->
            val stored = prefs.getStringSet(key, null) ?: return@forEach
            val migrated = RetiredModuleIds.currentIds(stored).toSet()
            if (migrated != stored) {
                editor.putStringSet(key, migrated)
                changed = true
            }
        }
        if (changed) checkLocalStoreWrite(editor.commit()) { "Unable to migrate stored source id sets" }
    }

    /** Copies the episode file named for [oldId] into the one named for its source id, then clears the old one. */
    private fun migrateEpisodeFile(context: Context, oldId: String) {
        val old = context.getSharedPreferences(CAPTURE_EPISODE_PREFS_PREFIX + oldId, Context.MODE_PRIVATE)
        val entries = old.all
        if (entries.isEmpty()) return
        val current = RetiredModuleIds.current(oldId)
        if (current != null) {
            val target = context.getSharedPreferences(CAPTURE_EPISODE_PREFS_PREFIX + current.id, Context.MODE_PRIVATE)
            if (target.all.isEmpty()) {
                val editor = target.edit()
                entries.forEach { (key, value) -> editor.putAny(key, value) }
                checkLocalStoreWrite(editor.commit()) { "Unable to migrate capture status episodes" }
            }
        }
        checkLocalStoreWrite(old.edit().clear().commit()) { "Unable to clear retired capture status episodes" }
    }

    /**
     * A pending erasure's saved [CollectionModuleState] names its module in `moduleId`; the rewritten JSON names the
     * source id. Unreadable JSON is kept as it was (the fence's own reader then fails on it as before); nothing is
     * logged, since the exception text would quote the stored state.
     */
    private fun migrateModuleStateJson(raw: String): String = try {
        val state = JSONObject(raw)
        val stored = state.optString("moduleId", "")
        RetiredModuleIds.current(stored)?.let { state.put("moduleId", it.id) }
        state.toString()
    } catch (_: JSONException) {
        raw
    }

    /** Reserved ids the pre-source enum had and no source replaced one to one; anything stored under them is removed. */
    private val DROPPED_IDS = setOf("time_use_diary", "gaze_tracking", "communication_log")

    private fun SharedPreferences.Editor.putAny(key: String, value: Any?) {
        when (value) {
            is Long -> putLong(key, value)
            is Int -> putInt(key, value)
            is Boolean -> putBoolean(key, value)
            is Float -> putFloat(key, value)
            is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            null -> remove(key)
        }
    }
}
