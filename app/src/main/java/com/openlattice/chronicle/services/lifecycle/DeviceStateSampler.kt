package com.openlattice.chronicle.services.lifecycle

import android.app.ActivityManager
import android.content.Context
import com.openlattice.chronicle.utils.registerSystemBroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.lifecycle.LifecycleEventMapper
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate

/**
 * Device state (battery and charging, Battery Saver, network, low memory) as a sample of the current values; only a
 * value that changed since the last recorded one becomes a row. [record] is the one entry point: boot (`StartOnBoot`),
 * opening Chronicle (`MainActivity`) and each periodic sync (`ChronicleSyncWorker`) call it, so the state is kept
 * without a running foreground service.
 */
class DeviceStateSampler(private val context: Context) {

    companion object {
        /** Samples now and records what changed, off the caller's thread, under each owner's gate. */
        fun record(context: Context) {
            val sampler = DeviceStateSampler(context.applicationContext)
            for (source in snapshotSources) {
                DeviceLifecycleEventRecorder.recordObserved(context, source) { sampler.poll(source) }
            }
        }
    }

    fun recordAtReceipt() {
        for (source in snapshotSources) {
            DeviceLifecycleEventRecorder.recordBroadcast(context, source) { observe(source) }
        }
    }

    private fun observe(source: AndroidCollectionSource, timestampMillis: Long = System.currentTimeMillis()): ExtractedUsageEvent? = when (source) {
        AndroidCollectionSource.BATTERY -> batteryEvent(timestampMillis)
        AndroidCollectionSource.CONNECTIVITY -> networkState().let {
            DeviceLifecycleEventRecorder.buildEvent(it.activityClass, it.interactionType, timestampMillis)
        }
        AndroidCollectionSource.DEVICE_SETTINGS -> powerSaveEvent(timestampMillis)
        AndroidCollectionSource.DEVICE_LIFECYCLE -> lowMemoryEvent(timestampMillis)
        else -> error("Not a snapshot source")
    }

    internal fun poll(source: AndroidCollectionSource, timestampMillis: Long = System.currentTimeMillis()): List<ExtractedUsageEvent> {
        val origin = ResearchPersistenceGate.captureObservation(context, source)
        var events = emptyList<ExtractedUsageEvent>()
        origin.persist {
            val observed = observe(source, timestampMillis)
            val db = ChronicleDb.getInstance(context)
            if (source == AndroidCollectionSource.DEVICE_LIFECYCLE && observed == null) forgetLowMemory(db)
            if (observed != null && RoomLifecycleDedupeStore(db).shouldPersist(observed, timestampMillis)) {
                events = listOf(observed)
            }
        }
        return events
    }

    private fun lowMemoryEvent(timestampMillis: Long): ExtractedUsageEvent? {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        if (!info.lowMemory) return null
        return DeviceLifecycleEventRecorder.buildEvent(LOW_MEMORY_SAMPLE, INTERACTION_LOW_MEMORY, timestampMillis)
    }

    /** Battery Saver as a sampled state, shared with PowerSaveModeReceiver so one dedupe marker covers both. */
    internal fun powerSaveEvent(timestampMillis: Long = System.currentTimeMillis()): ExtractedUsageEvent =
        powerSaveState().let { DeviceLifecycleEventRecorder.buildEvent(it.activityClass, it.interactionType, timestampMillis) }

    private fun batteryEvent(timestampMillis: Long): ExtractedUsageEvent? {
        val intent = registerSystemBroadcastReceiver(context, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        return LifecycleEventMapper.batteryStateEvent(
            plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1),
            level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
            timestampMillis = timestampMillis,
        )
    }

    private fun networkState(): LifecycleState {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork
        val capabilities = network?.let { manager.getNetworkCapabilities(it) }
        val transport = when {
            capabilities == null -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val connected = transport != "none"
        return LifecycleState(
            interactionType = if (connected) INTERACTION_NETWORK_CONNECTED else INTERACTION_NETWORK_DISCONNECTED,
            activityClass = "network:$transport",
        )
    }

    private fun powerSaveState(): LifecycleState {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val enabled = powerManager.isPowerSaveMode
        return LifecycleState(
            interactionType = if (enabled) INTERACTION_POWER_SAVE_MODE_ON else INTERACTION_POWER_SAVE_MODE_OFF,
            activityClass = "power-save:${if (enabled) "on" else "off"}",
        )
    }

}

private data class LifecycleState(
    val interactionType: String,
    val activityClass: String,
)
