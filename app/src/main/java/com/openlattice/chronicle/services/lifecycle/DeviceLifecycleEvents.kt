package com.openlattice.chronicle.services.lifecycle

import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_LABEL as CONTRACT_ANDROID_SYSTEM_LABEL
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE as CONTRACT_ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_CHARGING as CONTRACT_INTERACTION_BATTERY_CHARGING
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_DISCHARGING as CONTRACT_INTERACTION_BATTERY_DISCHARGING
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_LOW as CONTRACT_INTERACTION_BATTERY_LOW
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_OKAY as CONTRACT_INTERACTION_BATTERY_OKAY
import com.openlattice.chronicle.constants.INTERACTION_LOW_MEMORY as CONTRACT_INTERACTION_LOW_MEMORY

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.openlattice.chronicle.utils.recoverLocalFailure
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.lifecycle.DeviceLifecycleModuleHolder
import com.openlattice.chronicle.collection.state.snapshotSource
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.lifecycle.LifecycleEventMapper
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import com.openlattice.chronicle.collection.state.CollectionPersistenceResult
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordForExpectedOwner
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// ANDROID_SYSTEM_* / INTERACTION_BATTERY_* / INTERACTION_LOW_MEMORY are owned by
// :collection-base CollectionConstants (referenced by :collection-lifecycle) and
// re-exported here so existing :app import sites stay unchanged.
const val ANDROID_SYSTEM_PACKAGE = CONTRACT_ANDROID_SYSTEM_PACKAGE
const val ANDROID_SYSTEM_LABEL = CONTRACT_ANDROID_SYSTEM_LABEL

const val INTERACTION_BATTERY_LOW = CONTRACT_INTERACTION_BATTERY_LOW
const val INTERACTION_BATTERY_OKAY = CONTRACT_INTERACTION_BATTERY_OKAY
const val INTERACTION_BATTERY_CHARGING = CONTRACT_INTERACTION_BATTERY_CHARGING
const val INTERACTION_BATTERY_DISCHARGING = CONTRACT_INTERACTION_BATTERY_DISCHARGING
const val INTERACTION_POWER_SAVE_MODE_ON = "Power Save Mode On"
const val INTERACTION_POWER_SAVE_MODE_OFF = "Power Save Mode Off"
const val INTERACTION_NETWORK_CONNECTED = "Network Connected"
const val INTERACTION_NETWORK_DISCONNECTED = "Network Disconnected"
const val INTERACTION_AIRPLANE_MODE_ON = "Airplane Mode On"
const val INTERACTION_AIRPLANE_MODE_OFF = "Airplane Mode Off"
const val INTERACTION_LOW_MEMORY = CONTRACT_INTERACTION_LOW_MEMORY
const val ACTION_CONNECTIVITY_CHANGE = "android.net.conn.CONNECTIVITY_CHANGE"

private object LifecycleQueue {
    private val lifecycleExecutor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue())

    private class Pending(val source: AndroidCollectionSource, private val work: () -> Unit) : Runnable {
        override fun run() = work()
    }

    // Keep the observers alive while the executor can own samples. A refusal only cancels its own source.
    private val observers = snapshotSources.associateWith { source ->
        object : ResearchErasureFence.Companion.Observer {
            override fun eraseResearchObservations() {
                lifecycleExecutor.queue.removeIf { it is Pending && it.source == source }
            }
        }.also { ResearchErasureFence.registerObserver(it, setOf(source)) }
    }

    fun submit(source: AndroidCollectionSource, work: () -> Unit) {
        check(source in observers)
        lifecycleExecutor.execute(Pending(source, work))
    }
}

/** Broadcast adapters and asynchronous persistence through the lifecycle module. */
object DeviceLifecycleEventRecorder {
    fun recordObserved(
        context: Context,
        source: AndroidCollectionSource = AndroidCollectionSource.DEVICE_LIFECYCLE,
        observations: () -> List<ExtractedUsageEvent>,
    ) {
        val origin = ResearchPersistenceGate.captureObservation(context, source)
        if (!origin.isCurrent()) return
        val appContext = context.applicationContext
        val owner = ResearchPersistenceGate.captureOwner(appContext)
        LifecycleQueue.submit(source) {
            var observedCount = 0
            recoverLocalFailure<Unit>({
                val result = origin.persistResult {
                    val events = observations()
                    observedCount = events.size
                    enqueue(appContext, source, events, origin)
                }
                if (result == CollectionPersistenceResult.STORAGE_UNAVAILABLE) {
                    // Low storage refused before the observations were taken; take them now only to
                    // count the loss (broadcast mappings are pure; the state sampler self-gates).
                    recordForExpectedOwner(appContext, owner, LocalUploadModuleFamily.USAGE_LIFECYCLE,
                        LocalOperationalIssue.COLLECTION_GATE_DROPPED, observations().size)
                }
            }) { error ->
                Log.e(TAG, "Lifecycle observation could not be persisted: ${error.javaClass.simpleName}")
                recordForExpectedOwner(appContext, owner, LocalUploadModuleFamily.USAGE_LIFECYCLE,
                    LocalOperationalIssue.LOCAL_WRITE_FAILED, observedCount.coerceAtLeast(1))
            }
        }
    }

    private val TAG = DeviceLifecycleEventRecorder::class.java.simpleName

    fun eventForBroadcast(intent: Intent): ExtractedUsageEvent? {
        return eventForBroadcastAction(intent.action, System.currentTimeMillis())
    }

    internal fun eventForBroadcastAction(action: String?, timestamp: Long): ExtractedUsageEvent? {
        return LifecycleEventMapper.eventForBroadcastAction(action, timestamp)
    }

    fun lowMemoryEvent(level: Int, timestampMillis: Long = System.currentTimeMillis()): ExtractedUsageEvent? {
        return LifecycleEventMapper.lowMemoryEvent(level, timestampMillis)
    }

    fun recordBroadcast(context: Context, source: AndroidCollectionSource, observe: () -> ExtractedUsageEvent?) {
        val origin = ResearchPersistenceGate.captureObservation(context, source)
        if (origin.isCurrent()) enqueue(context, source, listOfNotNull(observe()), origin)
    }

    fun recordAsync(context: Context, event: ExtractedUsageEvent?) {
        event?.let { recordAsync(context, listOf(it)) }
    }

    fun recordAsync(context: Context, events: List<ExtractedUsageEvent>) {
        for ((source, batch) in events.groupBy { it.snapshotSource }) {
            if (source != null) enqueue(context, source, batch, ResearchPersistenceGate.captureObservation(context, source))
        }
    }

    private fun enqueue(context: Context, source: AndroidCollectionSource, events: List<ExtractedUsageEvent>,
                        origin: CollectionPersistenceGuard) {
        if (events.isEmpty() || !origin.isCurrent()) return
        val appContext = context.applicationContext
        val owner = ResearchPersistenceGate.captureOwner(appContext)
        LifecycleQueue.submit(source) {
            var admittedEvents = events
            recoverLocalFailure<Unit>({
                val scope = ResearchPersistenceGate.observationScope(appContext, source, live = true)
                admittedEvents = events.filter { it.admittedSnapshot(source, scope) }
                if (admittedEvents.isEmpty()) return@submit
                val storageUnavailable = DeviceLifecycleModuleHolder.get(appContext, source).persist(admittedEvents, origin) is
                    ModuleResult.Retry
                if (storageUnavailable) {
                    // Low storage refused these captured events and nothing retries them: count
                    // the loss for the enrollment that observed them (battery-sink parity).
                    recordForExpectedOwner(appContext, owner, LocalUploadModuleFamily.USAGE_LIFECYCLE,
                        LocalOperationalIssue.COLLECTION_GATE_DROPPED, admittedEvents.size)
                }
            }) { e ->
                Log.e(TAG, "Failed to persist lifecycle batch: ${e.javaClass.simpleName}")
                recordForExpectedOwner(appContext, owner, LocalUploadModuleFamily.USAGE_LIFECYCLE,
                    LocalOperationalIssue.LOCAL_WRITE_FAILED, admittedEvents.size)
                // Surface an unexpected background-executor failure in module diagnostics
                // too, so it is visible regardless of which path raised it.
                runCatching { DeviceLifecycleModuleHolder.get(appContext, source).recordAsyncFailure(e) }
            }
        }
    }

    /** An airplane mode change (Connection Status), from the broadcast's `state` extra. */
    fun airplaneModeEvent(on: Boolean, timestampMillis: Long = System.currentTimeMillis()): ExtractedUsageEvent =
        buildEvent("airplane:${if (on) "on" else "off"}",
            if (on) INTERACTION_AIRPLANE_MODE_ON else INTERACTION_AIRPLANE_MODE_OFF, timestampMillis)

    fun buildEvent(activityClass: String, interactionType: String, timestampMillis: Long): ExtractedUsageEvent {
        return LifecycleEventMapper.buildEvent(activityClass, interactionType, timestampMillis)
    }
}

internal fun ExtractedUsageEvent.admittedSnapshot(source: AndroidCollectionSource, scope: ObservationScope?): Boolean =
    snapshotSource == source && scope?.admits(timestamp.toInstant().toEpochMilli()) == true

fun deviceLifecycleIntentFilter(): IntentFilter {
    return IntentFilter().apply {
        addAction(Intent.ACTION_POWER_CONNECTED)
        addAction(Intent.ACTION_POWER_DISCONNECTED)
        addAction(Intent.ACTION_BATTERY_LOW)
        addAction(Intent.ACTION_BATTERY_OKAY)
        addAction(ACTION_CONNECTIVITY_CHANGE)
        addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
        addAction(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        systemEventActions().forEach(::addAction)
    }
}
