package com.openlattice.chronicle.collection.state

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.publishSystemStickyBroadcast
import com.openlattice.chronicle.collection.battery.BatteryTelemetryModuleHolder
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.device.ConnectivityStateModuleHolder
import com.openlattice.chronicle.collection.device.DeviceSettingsModuleHolder
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.receivers.lifecycle.DeviceLifecycleReceiver
import com.openlattice.chronicle.services.lifecycle.DeviceLifecycleEventRecorder
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.time.ServerClock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class LiveWriteCaptureWindowTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: ChronicleDb
    private var stop = 0L

    @Before fun installEarlierStop() {
        db = EnrollmentTestStores.install(context, enrolled = true)
        onPersistenceWorker {
            UPLOAD_EVIDENCE_CALLBACK.onOpen(db.openHelper.writableDatabase)
            ResearchPersistenceGate.initialize(context)
            Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
            val earlierBootWall = System.currentTimeMillis() + 120_000L
            val clock = ServerClock(context.getSharedPreferences("server_clock", Context.MODE_PRIVATE),
                { earlierBootWall }, SystemClock::elapsedRealtime, { 8 })
            val elapsed = SystemClock.elapsedRealtime()
            clock.measure(Instant.ofEpochMilli(earlierBootWall), elapsed, elapsed)
            stop = earlierBootWall - 60_000L
            val owner = checkNotNull(db.uploadServerDao().getConfiguredServer())
            assertTrue(ResearchPersistenceGate.applyCaptureWindows(context, owner,
                ResearchErasureFence(context).settingsGeneration(), emptyList(),
                HardStop(1, Instant.ofEpochMilli(stop).atOffset(ZoneOffset.UTC))))
        }
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 9)
        assertTrue(System.currentTimeMillis() < stop)
    }

    @After fun close() {
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        db.close()
    }

    /** A plug change is a Battery row (contract section 3); written live after an offline restart it stays local. */
    @Test fun powerBroadcastAfterOfflineRestartKeepsTheObservationLocal() {
        publishSystemStickyBroadcast(context, Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, 50).putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 200).putExtra(BatteryManager.EXTRA_VOLTAGE, 4000))
        DeviceLifecycleReceiver().onReceive(context, Intent(Intent.ACTION_POWER_CONNECTED))
        awaitLifecycleWrite()

        assertEquals(0, db.batterySampleDao().count())
        val heldRows = db.localDataQuarantineDao().forSource(UploadQueueTable.BATTERY.tableName)
        assertEquals("An admitted live callback must retain the disputed capture", 1, heldRows.size)
        val held = heldRows.single()
        assertEquals(AMBIGUOUS_CAPTURE_CLOCK, held.reason)
        val row = org.json.JSONObject(held.rawData.toString(Charsets.UTF_8))
        assertEquals("POWER_CONNECTED", row.getString("trigger"))
        assertTrue(OffsetDateTime.parse(row.getString("timestamp")).toInstant().toEpochMilli() < stop)
        assertTrue(db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)).isNotEmpty())

        measureCurrentBoot()
        DeviceLifecycleReceiver().onReceive(context, Intent(Intent.ACTION_POWER_DISCONNECTED))
        awaitLifecycleWrite()
        assertEquals(1, db.batterySampleDao().count())
        assertEquals(1, db.localDataQuarantineDao().forSource(UploadQueueTable.BATTERY.tableName).size)
    }

    @Test fun freshDeviceStateSnapshotsAfterOfflineRestartStayLocal() {
        publishSystemStickyBroadcast(context, Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, 50).putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 200).putExtra(BatteryManager.EXTRA_VOLTAGE, 4000))
        collectSnapshots()

        assertEquals(0, db.batterySampleDao().count())
        assertEquals(0, db.connectivityStateSampleDao().count())
        assertEquals(0, db.deviceSettingsSampleDao().count())
        listOf(UploadQueueTable.BATTERY, UploadQueueTable.CONNECTIVITY_STATE, UploadQueueTable.DEVICE_SETTINGS).forEach { table ->
            val heldRows = db.localDataQuarantineDao().forSource(table.tableName)
            assertEquals("An admitted ${table.tableName} snapshot must retain the disputed capture", 1, heldRows.size)
            val held = heldRows.single()
            assertEquals(AMBIGUOUS_CAPTURE_CLOCK, held.reason)
            assertTrue(db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)).isNotEmpty())
        }

        measureCurrentBoot()
        collectSnapshots()
        onPersistenceWorker { dropQueuedCapturesInside(db, ResearchErasureFence(context).queuedCaptureWindows()) }
        assertEquals(1, db.batterySampleDao().count())
        assertEquals(1, db.connectivityStateSampleDao().count())
        assertEquals(1, db.deviceSettingsSampleDao().count())
    }

    private fun collectSnapshots() = onPersistenceWorker {
        assertTrue(BatteryTelemetryModuleHolder.get(context).sample() is ModuleResult.Ok)
        assertTrue(ConnectivityStateModuleHolder.get(context).sample() is ModuleResult.Ok)
        assertTrue(DeviceSettingsModuleHolder.get(context).sample() is ModuleResult.Ok)
    }

    private fun measureCurrentBoot() {
        val elapsed = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(stop + 120_000L), elapsed, elapsed)
    }

    private fun awaitLifecycleWrite() {
        val drained = CountDownLatch(1)
        DeviceLifecycleEventRecorder.recordObserved(context) { drained.countDown(); emptyList() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
    }
}
