package com.openlattice.chronicle.services.lifecycle

import com.openlattice.chronicle.android.ChronicleUsageEventType
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.storage.ChronicleDb
import java.time.OffsetDateTime

/**
 * Chronicle's change rows read back from their types' tables (contract section 3) as events named the way the
 * receiver and the sampler named them, in time order: Battery ("battery:<trigger>"), Connection Status
 * ("network:<transport>", "airplane:<state>"), Settings History Battery Saver rows ("power-save:on|off") and System
 * Events (low memory as [LOW_MEMORY_SAMPLE] or "memory:trim-level:N").
 */
internal fun storedLifecycleEvents(db: ChronicleDb): List<ExtractedUsageEvent> {
    fun event(type: ChronicleUsageEventType, at: String, state: String?) = ExtractedUsageEvent(
        appPackageName = ANDROID_SYSTEM_PACKAGE, interactionType = usageInteractionType(type.value), eventType = type.value,
        timestamp = OffsetDateTime.parse(at), timezone = "UTC", user = "", applicationLabel = "", activityClass = state)
    val battery = db.batterySampleDao().getOldest(Int.MAX_VALUE).map {
        val type = when (it.trigger) {
            "BATTERY_LOW" -> ChronicleUsageEventType.BATTERY_LOW
            "BATTERY_OKAY" -> ChronicleUsageEventType.BATTERY_OKAY
            "POWER_CONNECTED" -> ChronicleUsageEventType.BATTERY_CHARGING
            else -> ChronicleUsageEventType.BATTERY_DISCHARGING
        }
        event(type, it.timestamp, "battery:${it.trigger}")
    }
    val connectivity = db.connectivityStateSampleDao().getOldest(Int.MAX_VALUE).map {
        when (it.eventType) {
            "AIRPLANE_MODE_CHANGED" -> event(if (it.airplaneMode == true) ChronicleUsageEventType.AIRPLANE_MODE_ON
                else ChronicleUsageEventType.AIRPLANE_MODE_OFF, it.timestamp, "airplane:${it.airplaneMode}")
            "LOST" -> event(ChronicleUsageEventType.NETWORK_DISCONNECTED, it.timestamp, "network:${it.transport}")
            else -> event(ChronicleUsageEventType.NETWORK_CONNECTED, it.timestamp, "network:${it.transport}")
        }
    }
    val settings = db.deviceSettingsSampleDao().getOldest(Int.MAX_VALUE).mapNotNull {
        when (it.trigger) {
            "BATTERY_SAVER_ON" -> event(ChronicleUsageEventType.POWER_SAVE_MODE_ON, it.timestamp, "power-save:on")
            "BATTERY_SAVER_OFF" -> event(ChronicleUsageEventType.POWER_SAVE_MODE_OFF, it.timestamp, "power-save:off")
            else -> null
        }
    }
    val system = db.openHelper.readableDatabase.query(
        "SELECT appPackageName, interactionType, eventType, timestamp, timezone, memoryTrimLevel FROM system_event_samples",
    ).use { c ->
        generateSequence {
            if (!c.moveToNext()) return@generateSequence null
            val type = c.getInt(2)
            val state = if (type == ChronicleUsageEventType.LOW_MEMORY.value) {
                if (c.isNull(5)) LOW_MEMORY_SAMPLE else "memory:trim-level:${c.getInt(5)}"
            } else null
            ExtractedUsageEvent(appPackageName = c.getString(0), interactionType = c.getString(1), eventType = type,
                timestamp = OffsetDateTime.parse(c.getString(3)), timezone = c.getString(4), user = "", applicationLabel = "",
                activityClass = state)
        }.toList()
    }
    return (battery + connectivity + settings + system).sortedBy { it.timestamp.toInstant() }
}
