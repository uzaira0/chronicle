package com.openlattice.chronicle.services.lifecycle

import android.content.Context
import com.openlattice.chronicle.android.ChronicleUsageEventType
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.collection.BatteryTrigger
import com.openlattice.chronicle.collection.ConnectivityEventType
import com.openlattice.chronicle.collection.SettingsTrigger
import com.openlattice.chronicle.collection.battery.AndroidBatterySampleSource
import com.openlattice.chronicle.collection.battery.BatteryReading
import com.openlattice.chronicle.collection.battery.BatterySampleSource
import com.openlattice.chronicle.collection.battery.toSampleEntry
import com.openlattice.chronicle.collection.device.AndroidConnectivityStateSource
import com.openlattice.chronicle.collection.device.AndroidDeviceSettingsSource
import com.openlattice.chronicle.collection.device.ConnectivityStateReading
import com.openlattice.chronicle.collection.device.ConnectivityStateSource
import com.openlattice.chronicle.collection.device.DeviceSettingsReading
import com.openlattice.chronicle.collection.device.DeviceSettingsSource
import com.openlattice.chronicle.collection.device.toSampleEntry
import com.openlattice.chronicle.collection.lifecycle.LifecycleDedupeStore
import com.openlattice.chronicle.storage.BatterySampleEntry
import com.openlattice.chronicle.storage.ConnectivityStateSampleEntry
import com.openlattice.chronicle.storage.DeviceSettingsSampleEntry
import com.openlattice.chronicle.storage.SystemEventSampleEntry
import com.openlattice.chronicle.collection.state.currentAppVersion
import java.util.UUID
import com.openlattice.chronicle.collection.lifecycle.LIFECYCLE_DEDUPE_KEY_PREFIX
import com.openlattice.chronicle.collection.lifecycle.lifecycleDedupeKey
import com.openlattice.chronicle.collection.lifecycle.isDuplicateLifecycleEvent
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.usageSnapshotSource
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.QueueEntry

internal class RoomLifecycleDedupeStore(private val db: ChronicleDb) : LifecycleDedupeStore {
    override fun shouldPersist(event: ExtractedUsageEvent, now: Long): Boolean {
        val state = sampledState(event)
        if (state != null && db.lifecycleStateDao().get(state.first)?.value == state.second) return false
        return !isDuplicateLifecycleEvent(db.lifecycleStateDao().get(lifecycleDedupeKey(event))?.observedAt,
            event.timestamp.toInstant().toEpochMilli())
    }
}

private const val BATTERY_STATE_KEY = "battery_state"
internal const val LOW_MEMORY_STATE_KEY = "low_memory_state"

/** The activity class of a sampled low-memory row; trim-level rows ("memory:trim-level:N") stay one row per callback. */
internal const val LOW_MEMORY_SAMPLE = "low-memory:on"

private val SAMPLED_STATE_KEYS = mapOf(
    "network" to "network_state",
    "airplane" to "airplane_state",
    "power-save" to "power_save_state",
    "low-memory" to LOW_MEMORY_STATE_KEY,
)

/**
 * The (key, value) of the sampled state [event] reports, or null. Charging state has one owner: plug broadcasts
 * and the battery sampler both report it as the Charging/Discharging type, so a sample that agrees with the last plug
 * row, or only crosses a level bucket, records nothing.
 */
internal fun sampledState(event: ExtractedUsageEvent): Pair<String, String>? = when (event.interactionType) {
    INTERACTION_BATTERY_CHARGING, INTERACTION_BATTERY_DISCHARGING -> BATTERY_STATE_KEY to event.interactionType
    else -> SAMPLED_STATE_KEYS[event.activityClass?.substringBefore(':')]?.let { it to event.activityClass.orEmpty() }
}

/** Low memory ended: the next sampled episode is a new row. */
internal fun forgetLowMemory(db: ChronicleDb) = db.lifecycleStateDao().delete(LOW_MEMORY_STATE_KEY)

private val snapshotInteractions = listOf(
    INTERACTION_BATTERY_LOW, INTERACTION_BATTERY_OKAY, INTERACTION_BATTERY_CHARGING, INTERACTION_BATTERY_DISCHARGING,
    INTERACTION_NETWORK_CONNECTED, INTERACTION_NETWORK_DISCONNECTED, INTERACTION_POWER_SAVE_MODE_ON,
    INTERACTION_POWER_SAVE_MODE_OFF, INTERACTION_LOW_MEMORY, INTERACTION_AIRPLANE_MODE_ON, INTERACTION_AIRPLANE_MODE_OFF,
).groupBy { checkNotNull(usageSnapshotSource(ANDROID_SYSTEM_PACKAGE, fromInteractionType(it))) }

internal val snapshotSources = snapshotInteractions.keys

internal fun eraseLifecycleObservations(db: ChronicleDb, source: AndroidCollectionSource) {
    val key = when (source) {
        AndroidCollectionSource.BATTERY -> BATTERY_STATE_KEY
        AndroidCollectionSource.CONNECTIVITY -> "network_state".also { db.lifecycleStateDao().delete("airplane_state") }
        AndroidCollectionSource.DEVICE_SETTINGS -> "power_save_state"
        AndroidCollectionSource.DEVICE_LIFECYCLE -> LOW_MEMORY_STATE_KEY
        else -> return
    }
    val dao = db.lifecycleStateDao()
    dao.delete(key)
    for (interaction in snapshotInteractions.getValue(source)) {
        dao.clearObservations("$LIFECYCLE_DEDUPE_KEY_PREFIX$interaction:", emptyList())
    }
}

/** Readings taken when a change row is recorded; each is read at most once per batch. */
internal class LifecycleReadings(
    battery: BatterySampleSource,
    connectivity: ConnectivityStateSource,
    settings: DeviceSettingsSource,
) {
    constructor(context: Context) : this(AndroidBatterySampleSource(context.applicationContext),
        AndroidConnectivityStateSource(context.applicationContext), AndroidDeviceSettingsSource(context.applicationContext))

    val battery: BatteryReading? by lazy { runCatching { battery.read() }.getOrNull() }
    val connectivity: ConnectivityStateReading? by lazy { runCatching { connectivity.read() }.getOrNull() }
    val settings: DeviceSettingsReading? by lazy { runCatching { settings.read() }.getOrNull() }
}

/** Typed rows for Chronicle's own change rows, one queue per data type. */
internal data class LifecycleRows(
    val battery: List<BatterySampleEntry> = emptyList(),
    val connectivity: List<ConnectivityStateSampleEntry> = emptyList(),
    val settings: List<DeviceSettingsSampleEntry> = emptyList(),
    val systemEvents: List<SystemEventSampleEntry> = emptyList(),
)

/**
 * Chronicle's own change rows as their data types' rows (contract section 3), each with a reading taken at the change:
 * - Battery: low, okay, power connected, power disconnected ([BatteryTrigger]) with the battery reading;
 * - Connection Status: network connected (AVAILABLE), disconnected (LOST), airplane mode on/off
 *   (AIRPLANE_MODE_CHANGED with airplaneMode) with the connection reading;
 * - Settings History: Battery Saver on/off (BATTERY_SAVER_ON/OFF) with the settings reading;
 * - System Events: low memory with its trim level.
 * A row whose reading Android does not give is not stored (Battery needs its level), except Battery Saver, which
 * keeps its on/off state.
 */
internal fun lifecycleRows(events: List<ExtractedUsageEvent>, readings: LifecycleReadings): LifecycleRows {
    val battery = mutableListOf<BatterySampleEntry>()
    val connectivity = mutableListOf<ConnectivityStateSampleEntry>()
    val settings = mutableListOf<DeviceSettingsSampleEntry>()
    val system = mutableListOf<SystemEventSampleEntry>()
    for (event in events) {
        val at = event.timestamp.toInstant().toEpochMilli()
        val id = event.clientEventId?.toString() ?: UUID.randomUUID().toString()
        when (event.eventType) {
            ChronicleUsageEventType.BATTERY_LOW.value, ChronicleUsageEventType.BATTERY_OKAY.value,
            ChronicleUsageEventType.BATTERY_CHARGING.value, ChronicleUsageEventType.BATTERY_DISCHARGING.value -> {
                val trigger = when (event.eventType) {
                    ChronicleUsageEventType.BATTERY_LOW.value -> BatteryTrigger.BATTERY_LOW
                    ChronicleUsageEventType.BATTERY_OKAY.value -> BatteryTrigger.BATTERY_OKAY
                    ChronicleUsageEventType.BATTERY_CHARGING.value -> BatteryTrigger.POWER_CONNECTED
                    else -> BatteryTrigger.POWER_DISCONNECTED
                }
                readings.battery?.let { battery += it.toSampleEntry(id, at, trigger, currentAppVersion()) }
            }
            ChronicleUsageEventType.NETWORK_CONNECTED.value, ChronicleUsageEventType.NETWORK_DISCONNECTED.value ->
                readings.connectivity?.let {
                    connectivity += it.toSampleEntry(id, at,
                        if (event.eventType == ChronicleUsageEventType.NETWORK_CONNECTED.value) ConnectivityEventType.AVAILABLE
                        else ConnectivityEventType.LOST)
                }
            ChronicleUsageEventType.AIRPLANE_MODE_ON.value, ChronicleUsageEventType.AIRPLANE_MODE_OFF.value -> {
                val on = event.eventType == ChronicleUsageEventType.AIRPLANE_MODE_ON.value
                readings.connectivity?.let {
                    connectivity += it.copy(airplaneMode = on)
                        .toSampleEntry(id, at, ConnectivityEventType.AIRPLANE_MODE_CHANGED)
                }
            }
            ChronicleUsageEventType.POWER_SAVE_MODE_ON.value, ChronicleUsageEventType.POWER_SAVE_MODE_OFF.value -> {
                val on = event.eventType == ChronicleUsageEventType.POWER_SAVE_MODE_ON.value
                val trigger = if (on) SettingsTrigger.BATTERY_SAVER_ON else SettingsTrigger.BATTERY_SAVER_OFF
                settings += (readings.settings ?: EMPTY_SETTINGS).copy(batterySaver = on).toSampleEntry(id, at, trigger)
            }
            ChronicleUsageEventType.LOW_MEMORY.value -> system += SystemEventSampleEntry(
                id = id, timestamp = event.timestamp.toString(), timezone = event.timezone,
                eventType = event.eventType, interactionType = usageInteractionType(event.eventType),
                appPackageName = ANDROID_SYSTEM_PACKAGE,
                memoryTrimLevel = event.activityClass?.takeIf { it.startsWith(TRIM_LEVEL_PREFIX) }
                    ?.removePrefix(TRIM_LEVEL_PREFIX)?.toIntOrNull(),
            )
        }
    }
    return LifecycleRows(battery, connectivity, settings, system)
}

/** A settings reading Android did not give: a Battery Saver change still keeps its on/off state. */
private val EMPTY_SETTINGS = DeviceSettingsReading(null, null, null, null, null, null, null, null, null, null, null, null,
    null, null, null, null, null, null, null, null, null)

/** The activity class LifecycleEventMapper gives an onTrimMemory row. */
private const val TRIM_LEVEL_PREFIX = "memory:trim-level:"

/**
 * Writes Chronicle's change rows to their own queues ([lifecycleRows]) and remembers each for dedupe, in one
 * transaction. The readings are taken before it opens.
 */
internal fun persistLifecycleEntries(db: ChronicleDb, entries: List<QueueEntry>, readings: LifecycleReadings) {
    val events = entries.flatMap { JsonSerializer.deserializeQueueEntry(it.data) }.filterIsInstance<ExtractedUsageEvent>()
    val rows = lifecycleRows(events, readings)
    db.runInTransaction {
        if (rows.battery.isNotEmpty()) db.batterySampleDao().insertAll(rows.battery)
        if (rows.connectivity.isNotEmpty()) db.connectivityStateSampleDao().insertAll(rows.connectivity)
        if (rows.settings.isNotEmpty()) db.deviceSettingsSampleDao().insertAll(rows.settings)
        if (rows.systemEvents.isNotEmpty()) db.systemEventSampleDao().insertAll(rows.systemEvents)
        for (event in events) {
            val observedAt = event.timestamp.toInstant().toEpochMilli()
            db.lifecycleStateDao().upsert(LifecycleStateEntity(lifecycleDedupeKey(event), "", observedAt))
            sampledState(event)?.let { (key, value) -> db.lifecycleStateDao().upsert(LifecycleStateEntity(key, value, observedAt)) }
        }
    }
}
