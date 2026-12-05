package com.openlattice.chronicle.collection.device

import android.content.Context
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.sink.AppNetworkUsageSampleSink
import com.openlattice.chronicle.collection.sink.ConnectivityStateSampleSink
import com.openlattice.chronicle.collection.sink.DeviceSettingsSampleSink
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.gateBatchAccounting
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.time.ServerClock

/**
 * App-scoped holders for the three minimal platform-API pull modules
 * (android_connectivity, android_device_settings, android_app_network_usage). Each mirrors
 * `BatteryTelemetryModuleHolder`: it builds the module lazily from the application context, wiring
 * the sink, the production source, and the enrollment+consent gate, and then holds only the module
 * (never a `Context`).
 */
private fun enrolledAndConsented(appContext: Context, moduleId: AndroidCollectionSource): () -> Boolean = {
    EnrollmentSettings(appContext).getParticipationStatus() == ParticipationStatus.ENROLLED &&
        CollectionGate.collects(appContext, moduleId)
}

public object ConnectivityStateModuleHolder {
    @Volatile private var instance: ConnectivityStateCollectionModule? = null

    public fun get(context: Context): ConnectivityStateCollectionModule {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }
    }

    private fun build(appContext: Context): ConnectivityStateCollectionModule {
        val db = ChronicleDb.getInstance(appContext)
        return ConnectivityStateCollectionModule(
            sink = ConnectivityStateSampleSink(
                db.connectivityStateSampleDao(),
                persistenceGuard = ResearchPersistenceGate.guard(appContext, AndroidCollectionSource.CONNECTIVITY),
            ),
            source = AndroidConnectivityStateSource(appContext),
            enrolled = enrolledAndConsented(appContext, AndroidCollectionSource.CONNECTIVITY),
            accounting = gateBatchAccounting(appContext, LocalUploadModuleFamily.CONNECTIVITY),
        )
    }
}

public object DeviceSettingsModuleHolder {
    @Volatile private var instance: DeviceSettingsCollectionModule? = null

    public fun get(context: Context): DeviceSettingsCollectionModule {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }
    }

    private fun build(appContext: Context): DeviceSettingsCollectionModule {
        val db = ChronicleDb.getInstance(appContext)
        return DeviceSettingsCollectionModule(
            sink = DeviceSettingsSampleSink(
                db.deviceSettingsSampleDao(),
                persistenceGuard = ResearchPersistenceGate.guard(appContext, AndroidCollectionSource.DEVICE_SETTINGS),
            ),
            source = AndroidDeviceSettingsSource(appContext),
            enrolled = enrolledAndConsented(appContext, AndroidCollectionSource.DEVICE_SETTINGS),
            accounting = gateBatchAccounting(appContext, LocalUploadModuleFamily.DEVICE_SETTINGS),
        )
    }
}

public object AppNetworkUsageModuleHolder {
    @Volatile private var instance: AppNetworkUsageCollectionModule? = null

    public fun get(context: Context): AppNetworkUsageCollectionModule {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }
    }

    private fun build(appContext: Context): AppNetworkUsageCollectionModule {
        val db = ChronicleDb.getInstance(appContext)
        val clock = ServerClock.of(appContext)
        return AppNetworkUsageCollectionModule(
            // No gate-drop count: a refused window is re-read on the next run (rejectRead), not lost.
            sink = AppNetworkUsageSampleSink(
                db.appNetworkUsageSampleDao(),
                persistenceGuard = ResearchPersistenceGate.guard(appContext, AndroidCollectionSource.APP_NETWORK_USAGE),
            ),
            source = AndroidAppNetworkUsageSource(appContext, wallAgreesWithServer = { wall, elapsed ->
                clock.wallAgreesWithServer(wall, elapsed)
            }) {
                ResearchPersistenceGate.observationScope(appContext, AndroidCollectionSource.APP_NETWORK_USAGE)
            },
            enrolled = enrolledAndConsented(appContext, AndroidCollectionSource.APP_NETWORK_USAGE),
            sampleLease = { sample -> ResearchPersistenceGate.withReadLease(sample) },
        )
    }
}
