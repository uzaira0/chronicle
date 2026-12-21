package com.openlattice.chronicle.collection.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.lifecycle.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.services.lifecycle.DeviceLifecycleEventRecorder
import com.openlattice.chronicle.services.lifecycle.DeviceStateSampler
import com.openlattice.chronicle.services.lifecycle.INTERACTION_BATTERY_LOW
import com.openlattice.chronicle.services.lifecycle.LifecycleReadings
import com.openlattice.chronicle.services.lifecycle.persistLifecycleEntries
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.QUEUE_CAPTURE_VERSION_KEY
import com.openlattice.chronicle.storage.QueueEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Captured lifecycle events refused by low storage are counted, not silently dropped. */
@RunWith(RobolectricTestRunner::class)
class LifecycleStorageRefusalLossTest {
    @get:org.junit.Rule val backgroundPersistence = BackgroundPersistenceRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        AuditStores.install(context, enrolled = true)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        ResearchPersistenceGate.initialize(context)
    }

    @After fun tearDown() = StorageAdmission.clear(context)

    /** Rows Chronicle's change rows can land in: the usage queue and each device-state type's own table. */
    private fun storedRows(db: ChronicleDb = ChronicleDb.getInstance(context)): Int = listOf("dataQueue", "battery_samples",
        "connectivity_state_samples", "device_settings_samples", "system_event_samples").sumOf { table ->
        db.openHelper.readableDatabase.query("SELECT count(*) FROM $table").use { it.moveToFirst(); it.getInt(0) }
    }

    private fun lifecycleLoss(issue: String = "COLLECTION_GATE_DROPPED"): Int = ChronicleDb.getInstance(context).openHelper.readableDatabase
        .query("SELECT coalesce(sum(count), 0) FROM upload_diagnostics WHERE moduleFamily = 'USAGE_LIFECYCLE' " +
            "AND issueCode = ?", arrayOf(issue))
        .use { it.moveToFirst(); it.getInt(0) }

    @Test fun storageRefusedBatteryBroadcastsAreCounted() {
        org.junit.Assert.assertFalse(StorageAdmission.allowed(context, 0))
        val now = System.currentTimeMillis()
        DeviceLifecycleEventRecorder.recordAsync(context, listOf(
            DeviceLifecycleEventRecorder.buildEvent(ANDROID_SYSTEM_PACKAGE, INTERACTION_BATTERY_LOW, now),
            DeviceLifecycleEventRecorder.buildEvent(ANDROID_SYSTEM_PACKAGE, INTERACTION_BATTERY_LOW, now + 1),
        ))
        val deadline = System.currentTimeMillis() + 5_000
        while (lifecycleLoss() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(25)

        assertEquals(2, lifecycleLoss())
        assertEquals(0, storedRows())
    }

    @Test fun storageRefusedObservedLifecycleEventsAreCounted() {
        org.junit.Assert.assertFalse(StorageAdmission.allowed(context, 0))
        DeviceLifecycleEventRecorder.recordObserved(context) {
            listOfNotNull(DeviceLifecycleEventRecorder.lowMemoryEvent(10))
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (lifecycleLoss() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(25)

        assertEquals(1, lifecycleLoss())
        assertEquals(0, storedRows())
    }

    @Test fun observationExceptionIsCountedAndLoggedWithoutItsMessage() {
        org.junit.Assert.assertTrue(StorageAdmission.allowed(context, Long.MAX_VALUE))
        org.robolectric.shadows.ShadowLog.clear()
        DeviceLifecycleEventRecorder.recordObserved(context) { error("private-observation-sentinel") }
        val deadline = System.currentTimeMillis() + 5_000
        while (lifecycleLoss("LOCAL_WRITE_FAILED") == 0 && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertEquals(1, lifecycleLoss("LOCAL_WRITE_FAILED"))
        val logs = org.robolectric.shadows.ShadowLog.getLogs()
        org.junit.Assert.assertTrue(logs.any { it.type == android.util.Log.ERROR && it.msg.contains("Lifecycle observation") })
        org.junit.Assert.assertFalse(logs.any { it.msg.contains("private-observation-sentinel") })
    }

    @Test fun failedLifecycleTransactionLeavesUnchangedStateEligibleForTheNextPoll() {
        org.junit.Assert.assertTrue(StorageAdmission.allowed(context, Long.MAX_VALUE))
        val db = ChronicleDb.getInstance(context)
        val sampler = DeviceStateSampler(context)
        val events = sampler.poll(AndroidCollectionSource.CONNECTIVITY)
        org.junit.Assert.assertTrue(events.isNotEmpty())
        val entries = listOf(QueueEntry(System.currentTimeMillis(), 1,
            JsonSerializer.serializeQueueEntry(events)))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER refuse_state BEFORE INSERT ON lifecycle_state " +
                "WHEN NEW.key <> '$QUEUE_CAPTURE_VERSION_KEY' " +
                "BEGIN SELECT RAISE(ABORT, 'synthetic'); END",
        )
        org.junit.Assert.assertThrows(Exception::class.java) {
            persistLifecycleEntries(db, entries, LifecycleReadings(context))
        }
        assertEquals(0, storedRows(db))
        val polled = sampler.poll(AndroidCollectionSource.CONNECTIVITY)
        assertEquals(events.map { it.activityClass }, polled.map { it.activityClass })
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER refuse_state")
        persistLifecycleEntries(db, entries, LifecycleReadings(context))
        assertEquals(1, storedRows(db))
        org.junit.Assert.assertTrue(sampler.poll(AndroidCollectionSource.CONNECTIVITY).isEmpty())
    }
}
