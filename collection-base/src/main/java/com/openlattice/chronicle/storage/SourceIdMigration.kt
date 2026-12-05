package com.openlattice.chronicle.storage

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSourceOption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private const val TAG = "SourceIdMigration"

/**
 * The wire ids builds through Android 95 stored (CollectionModuleId) and the [AndroidCollectionSource] each became,
 * from section 9 of docs/design/per-platform-collection-sources.md. Used only to carry this phone's own stored state
 * over: the Room migration [SOURCE_ID_MIGRATION] and the app's preferences migration. `time_use_diary` and
 * `gaze_tracking` were dropped and `communication_log` was split in two; all three were reserved and never stored, so
 * they have no entry and anything stored under them is dropped.
 */
object RetiredModuleIds {
    val SOURCES: Map<String, AndroidCollectionSource> = linkedMapOf(
        "usage_events" to AndroidCollectionSource.USAGE_EVENTS,
        "in_app_activity_class" to AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
        "device_lifecycle" to AndroidCollectionSource.DEVICE_LIFECYCLE,
        "user_identification" to AndroidCollectionSource.USER_IDENTIFICATION,
        "upload_telemetry" to AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
        "sensor_availability" to AndroidCollectionSource.SENSOR_AVAILABILITY,
        "questionnaire" to AndroidCollectionSource.QUESTIONNAIRE,
        "battery_telemetry" to AndroidCollectionSource.BATTERY,
        "sensor_accelerometer" to AndroidCollectionSource.SENSOR_ACCELEROMETER,
        "sensor_gyroscope" to AndroidCollectionSource.SENSOR_GYROSCOPE,
        "sensor_magnetometer" to AndroidCollectionSource.SENSOR_MAGNETOMETER,
        "sensor_gravity" to AndroidCollectionSource.SENSOR_GRAVITY,
        "sensor_linear_acceleration" to AndroidCollectionSource.SENSOR_LINEAR_ACCELERATION,
        "sensor_rotation_vector" to AndroidCollectionSource.SENSOR_ROTATION_VECTOR,
        "sensor_step_counter" to AndroidCollectionSource.SENSOR_STEP_COUNTER,
        "sensor_light" to AndroidCollectionSource.SENSOR_LIGHT,
        "sensor_proximity" to AndroidCollectionSource.SENSOR_PROXIMITY,
        "sensor_significant_motion" to AndroidCollectionSource.SENSOR_SIGNIFICANT_MOTION,
        "sensor_tilt_detector" to AndroidCollectionSource.SENSOR_TILT_DETECTOR,
        "sensor_screen_orientation" to AndroidCollectionSource.SENSOR_SCREEN_ORIENTATION,
        "interaction_events" to AndroidCollectionSource.ACCESSIBILITY_INTERACTION,
        "audio_activity" to AndroidCollectionSource.AUDIO_ACTIVITY,
        "audio_content" to AndroidCollectionSource.AUDIO_CONTENT,
        "notification_activity" to AndroidCollectionSource.NOTIFICATION_ACTIVITY,
        "sleep" to AndroidCollectionSource.SLEEP_SEGMENTS,
        "activity_recognition" to AndroidCollectionSource.ACTIVITY_RECOGNITION,
        "health_connect" to AndroidCollectionSource.HEALTH_CONNECT,
        "connectivity_state" to AndroidCollectionSource.CONNECTIVITY,
        "app_network_usage" to AndroidCollectionSource.APP_NETWORK_USAGE,
        "device_settings" to AndroidCollectionSource.DEVICE_SETTINGS,
        "app_inventory" to AndroidCollectionSource.APP_INVENTORY,
        "interaction_content" to AndroidCollectionSource.ACCESSIBILITY_CONTENT,
        "location" to AndroidCollectionSource.LOCATION,
    )

    /** The source a stored id names: a current id as itself, a retired one by [SOURCES]; null for a dropped id. */
    fun current(id: String): AndroidCollectionSource? = AndroidCollectionSource.fromIdOrNull(id) ?: SOURCES[id]

    /** [ids] under their current names, sorted, each once; dropped ids are left out. */
    fun currentIds(ids: Iterable<String>): List<String> = ids.mapNotNull { current(it)?.id }.distinct().sorted()
}

/**
 * Version 8: every stored module id becomes its per-platform source id ([RetiredModuleIds]), so module decisions,
 * pending acknowledgments and an interrupted enrollment's evidence carry over to the new contract. The accepted
 * enrollment manifest becomes schema 2 (its collectionSettings the android projection, version 3), the shape this
 * build reads; its server digest is kept, since it names what the participant reviewed. No table changes shape.
 */
internal val SOURCE_ID_MIGRATION = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        migrateModuleStates(db)
        migrateUploadServers(db)
        migratePendingAcks(db)
        migrateEnrollmentAckReceipts(db)
    }
}

private fun migrateModuleStates(db: SupportSQLiteDatabase) {
    val stored = db.query("SELECT moduleId FROM collection_module_state").use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }
    val present = stored.toMutableSet()
    stored.filter { RetiredModuleIds.current(it)?.id != it }.forEach { id ->
        val target = RetiredModuleIds.current(id)?.id
        if (target == null || target in present) {
            db.execSQL("DELETE FROM collection_module_state WHERE moduleId = ?", arrayOf(id))
        } else {
            db.execSQL("UPDATE collection_module_state SET moduleId = ? WHERE moduleId = ?", arrayOf(target, id))
            present += target
        }
        present -= id
    }
}

private fun migrateUploadServers(db: SupportSQLiteDatabase) {
    data class Row(val id: Long, val accepted: String?, val declined: String?, val unavailable: String?, val manifest: String?)
    val rows = db.query("SELECT id, pendingAcceptedModuleIds, pendingDeclinedModuleIds, pendingUnavailableModuleIds, " +
        "studyDisclosureJson FROM upload_servers").use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(Row(cursor.getLong(0), cursor.stringOrNull(1), cursor.stringOrNull(2), cursor.stringOrNull(3),
                    cursor.stringOrNull(4)))
            }
        }
    }
    rows.forEach { row ->
        db.execSQL("UPDATE upload_servers SET pendingAcceptedModuleIds = ?, pendingDeclinedModuleIds = ?, " +
            "pendingUnavailableModuleIds = ?, studyDisclosureJson = ? WHERE id = ?",
            arrayOf<Any?>(migrateIdLines(row.accepted), migrateIdLines(row.declined), migrateIdLines(row.unavailable),
                row.manifest?.let { migrateManifestJson(it) ?: it }, row.id))
    }
}

/** The newline-delimited ids of an interrupted enrollment, renamed and re-sorted as the app encodes them. */
private fun migrateIdLines(encoded: String?): String? =
    if (encoded.isNullOrEmpty()) encoded else RetiredModuleIds.currentIds(encoded.lineSequence().asIterable()).joinToString("\n")

private fun migratePendingAcks(db: SupportSQLiteDatabase) {
    val rows = db.query("SELECT sequence, record FROM pending_collection_acks ORDER BY sequence").use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) }
    }
    val keys = HashSet<String>()
    rows.forEach { (sequence, raw) ->
        val record = migrateAckRecord(raw) ?: return@forEach
        val key = record.stableKey()
        // Two records that differed only in a dropped id are one acknowledgment now: keep the first.
        if (!keys.add(key)) {
            db.execSQL("DELETE FROM pending_collection_acks WHERE sequence = ?", arrayOf(sequence))
        } else {
            db.execSQL("UPDATE pending_collection_acks SET stableKey = ?, record = ? WHERE sequence = ?",
                arrayOf<Any>(key, record.toString(), sequence))
        }
    }
}

/** The enrollment acknowledgment kept for setup recovery (`enrollment_ack:<enrollment>`); its delivery marker holds a key. */
private fun migrateEnrollmentAckReceipts(db: SupportSQLiteDatabase) {
    val rows = db.query("SELECT `key`, value FROM lifecycle_state WHERE `key` LIKE 'enrollment_ack:%'").use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1)) }
    }
    rows.forEach { (key, raw) ->
        val record = migrateAckRecord(raw) ?: return@forEach
        db.execSQL("UPDATE lifecycle_state SET value = ? WHERE `key` = ?", arrayOf(record.toString(), key))
    }
}

private val ACK_ID_FIELDS = listOf(
    "acceptedModuleIds" to "acceptedSourceIds",
    "declinedModuleIds" to "declinedSourceIds",
    "unavailableModuleIds" to "unavailableSourceIds",
)

/** A stored acknowledgment record with its id lists renamed; null when [raw] is not such a record. */
private fun migrateAckRecord(raw: String): JSONObject? {
    val record = try {
        JSONObject(raw)
    } catch (_: JSONException) {
        return null
    }
    if (ACK_ID_FIELDS.none { (old, _) -> record.has(old) }) return null
    ACK_ID_FIELDS.forEach { (old, new) ->
        if (!record.has(old)) return@forEach
        val ids = record.optJSONArray(old)
        record.remove(old)
        if (ids == null) {
            record.put(new, JSONObject.NULL)
        } else {
            record.put(new, JSONArray(RetiredModuleIds.currentIds((0 until ids.length()).map(ids::getString))))
        }
    }
    return record
}

private fun JSONObject.stableKey(): String = PendingCollectionAckKey(
    serverId = getLong("serverId"),
    studyId = stringOrNull("studyId"),
    participantId = stringOrNull("participantId"),
    sourceRandomDeviceId = stringOrNull("sourceRandomDeviceId"),
    acceptedSourceIds = ids("acceptedSourceIds"),
    declinedSourceIds = ids("declinedSourceIds"),
    unavailableSourceIds = ids("unavailableSourceIds"),
    trigger = getString("trigger"),
    acknowledgedAt = getString("acknowledgedAt"),
    settingsVersion = if (isNull("settingsVersion")) null else getInt("settingsVersion"),
    disclosureVersion = stringOrNull("disclosureVersion"),
    manifestDigest = stringOrNull("manifestDigest"),
    decisionSeq = if (isNull("decisionSeq")) null else getLong("decisionSeq"),
).stableKey

private fun JSONObject.ids(field: String): List<String> =
    optJSONArray(field)?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()

private fun JSONObject.stringOrNull(field: String): String? = if (isNull(field)) null else getString(field)

private fun android.database.Cursor.stringOrNull(column: Int): String? = if (isNull(column)) null else getString(column)

/** The option fields a source setting may carry; a field its source does not accept is dropped. */
private val OPTION_FIELDS: Map<String, CollectionSourceOption> =
    CollectionSourceOption.entries.filter { it.platform == CollectionPlatform.android }.associateBy { it.field }

/** Schema 1 `modules` as schema 2 `sources`: each active source keeps its decision fields and accepted options. */
private fun sourceSettings(modules: JSONObject): JSONObject {
    val sources = JSONObject()
    modules.keys().forEach { id ->
        val source = RetiredModuleIds.current(id)?.takeIf { it.active } ?: return@forEach
        val module = modules.getJSONObject(id)
        val setting = JSONObject()
        listOf("enabled", "required", "consentEpoch").filter(module::has).forEach { setting.put(it, module.get(it)) }
        OPTION_FIELDS.filter { (field, option) -> option in source.options && module.has(field) && !module.isNull(field) }
            .forEach { (field, _) -> setting.put(field, module.get(field)) }
        sources.put(source.id, setting)
    }
    return sources
}

/**
 * The accepted manifest in the schema 2 shape: `collectionSettings` `{modules, version 2, settingsVersion}` becomes the
 * android projection `{platform, version 3, settingsVersion, sources}` keyed by source id. A module setting keeps
 * enabled, required and consentEpoch and the options its source accepts. Null when [raw] is not a schema 1 manifest
 * (already migrated, or not a manifest this build wrote), which is left as stored.
 */
internal fun migrateManifestJson(raw: String): String? = try {
    val manifest = JSONObject(raw)
    if (manifest.optInt("schemaVersion") != 1) {
        null
    } else {
        val settings = manifest.getJSONObject("collectionSettings")
        val sources = sourceSettings(settings.optJSONObject("modules") ?: JSONObject())
        manifest.put("schemaVersion", 2)
        manifest.put("collectionSettings", JSONObject()
            .put("platform", CollectionPlatform.android.name)
            .put("version", CollectionSettings.CURRENT_VERSION)
            .put("settingsVersion", settings.getInt("settingsVersion"))
            .put("sources", sources))
        manifest.toString()
    }
} catch (_: JSONException) {
    // The exception text quotes the stored JSON (study and participant ids), so it is not logged.
    Log.w(TAG, "A stored enrollment manifest is not a manifest this build wrote; left as stored")
    null
}
