package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.preferences.CURRENT_USER
import android.database.sqlite.SQLiteException
import org.junit.Assert
import org.junit.Rule

import com.openlattice.chronicle.android.fromInteractionType

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_LOW
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.InAppSectionSampleEntry
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.serializeMalformedRow
import java.time.OffsetDateTime
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ModuleQuarantineErasureTest {
    @get:Rule val backgroundPersistence = BackgroundPersistenceRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ChronicleDb

    @Before fun setUp() {
        AuditStores.install(context, enrolled = true)
        db = ChronicleDb.getInstance(context)
        ResearchPersistenceGate.initialize(context)
        listOf(restrictedQueueTable(ModuleQueue.AUDIO_CONTENT_SAMPLES), restrictedQueueTable(ModuleQueue.APP_NETWORK_USAGE_SAMPLES),
            "battery_samples", "direct_boot_diagnostic").forEach { source ->
            db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
                id = source, sourceTable = source, sourceId = "row-1",
                studyId = "study", participantId = "participant", randomDeviceId = "device",
                rawData = "malformed".toByteArray(), reason = LocalOperationalIssue.SAMPLE_QUARANTINED.name,
                createdAt = "2026-09-28T00:00:00Z",
            ))
        }
    }

    @After fun tearDown() {
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        StorageAdmission.clear(context)
        EnrollmentTestStores.prefs = null
        EnrollmentTestStores.db = null
        db.close()
    }

    private fun usage(activity: String? = "MainActivity") = ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"),
        appPackageName = "example.app", interactionType = "Activity Resumed",
        timestamp = OffsetDateTime.parse("2026-09-28T10:00:00Z"), timezone = "UTC",
        user = "participant", applicationLabel = "Example", activityClass = activity,
    )

    private fun quarantine(id: String, raw: ByteArray) = LocalDataQuarantineEntity(
        id = id, sourceTable = "dataQueue", sourceId = id,
        studyId = "study", participantId = "participant", randomDeviceId = "device",
        rawData = raw, reason = LocalOperationalIssue.SAMPLE_QUARANTINED.name, createdAt = "2026-09-28T00:00:00Z",
    ).also { db.localDataQuarantineDao().insert(it) }

    private fun discard(moduleId: AndroidCollectionSource) {
        ResearchPersistenceGate.stop {
            ResearchErasureFence(context).erase(setOf(moduleId), ownerKey =
                ResearchErasureFence.enrollmentKey(db.uploadServerDao().getConfiguredServer()!!))
            CollectionLoopCoordinator(context).replayPendingErasures()
        }
    }

    /** An App Usage row as the separation stores it: no answer, no section name ([asAppUsageRow]). */
    private fun stored() = usage().asAppUsageRow()

    @Test fun identificationDiscardClearsTheAnswerAndLeavesAppUsageRowsAlone() {
        EncryptedPrefsHelper.getEncryptedPrefs(context).edit().putString(CURRENT_USER, "identified-user").commit()
        val raw = JsonSerializer.serializeQueueEntry(listOf(stored()))
        quarantine("identified", raw)
        db.queueEntryData().insertEntry(QueueEntry(1_000, 1, raw))
        discard(AndroidCollectionSource.USER_IDENTIFICATION)
        Assert.assertFalse(EncryptedPrefsHelper.getEncryptedPrefs(context).contains(CURRENT_USER))
        assertArrayEquals(raw, db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).single().data)
        assertArrayEquals(raw, db.localDataQuarantineDao().get("dataQueue", "identified")!!.rawData)
    }

    @Test fun activityDiscardClearsItsSectionsAndLeavesAppUsageRowsAlone() {
        val raw = JsonSerializer.serializeQueueEntry(listOf(stored()))
        quarantine("usage", raw)
        db.queueEntryData().insertEntry(QueueEntry(1_000, 1, raw))
        db.inAppSectionSampleDao().insertAll(listOf(InAppSectionSampleEntry("section-1", "example.app", 1,
            "2026-09-28T10:00:00Z", "UTC", "MainActivity")))
        assertEquals(1, sectionRows())

        discard(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS)

        assertEquals(0, sectionRows())
        assertArrayEquals(raw, db.localDataQuarantineDao().get("dataQueue", "usage")!!.rawData)
        assertArrayEquals(raw, db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).single().data)
    }

    private fun sectionRows(): Int = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM in_app_section_samples")
        .use { it.moveToFirst(); it.getInt(0) }

    @Test fun lifecycleDiscardKeepsQuarantinedUsageOnlyRowUnchanged() {
        val raw = JsonSerializer.serializeQueueEntry(listOf(usage(null)))
        quarantine("usage", raw)

        discard(AndroidCollectionSource.DEVICE_LIFECYCLE)

        assertArrayEquals(raw, db.localDataQuarantineDao().get("dataQueue", "usage")!!.rawData)
    }

    @Test fun sharedDiscardDeletesUnparseableQuarantineIncludingRowsQuarantinedByLiveEraser() {
        quarantine("broken", "not json".toByteArray())
        db.queueEntryData().insertEntry(QueueEntry(1_000, 1, "not json".toByteArray()))

        // A row it cannot read may hold an answer, so an identification discard deletes it.
        discard(AndroidCollectionSource.USER_IDENTIFICATION)

        assertEquals(0, db.localDataQuarantineDao().count("dataQueue"))
        assertEquals(0, db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).size)
        assertNotNull(db.localDataQuarantineDao().get("battery_samples", "row-1"))
    }

    @Test fun snapshotDiscardErasesOnlyTheOwnersLiveAndQuarantinedRows() {
        val samples = listOf(0x10001, 0x10002, 0x10003, 0x10004, 0x10010, 0x10011, 0x10020, 0x10021, 0x10030)
            .map { usage(null).copy(appPackageName = ANDROID_SYSTEM_PACKAGE, eventType = it, user = "") }
        val raw = JsonSerializer.serializeQueueEntry(samples)
        quarantine("mixed", raw)
        db.queueEntryData().insertEntry(QueueEntry(1_000, 1, raw))
        var kept = samples
        for (source in listOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.DEVICE_SETTINGS,
                AndroidCollectionSource.CONNECTIVITY)) {
            discard(source)
            kept = kept.filterNot { it.snapshotSource == source }
            val live = db.queueEntryData().getNextEntries(10).single()
            val held = db.localDataQuarantineDao().get("dataQueue", "mixed")!!
            assertEquals(kept, JsonSerializer.deserializeQueueEntry(live.data).toList())
            assertEquals(kept, JsonSerializer.deserializeQueueEntry(held.rawData).toList())
        }
        assertEquals(listOf(0x10030), kept.map { it.eventType })
    }

    @Test fun usageDiscardKeepsLifecycleInMixedQuarantineAndDeletesUsageOnlyRow() {
        val lifecycle = usage(null).copy(appPackageName = ANDROID_SYSTEM_PACKAGE, interactionType = INTERACTION_BATTERY_LOW,
            eventType = fromInteractionType(INTERACTION_BATTERY_LOW))
        quarantine("mixed", JsonSerializer.serializeQueueEntry(listOf(usage(), lifecycle)))
        quarantine("usage", JsonSerializer.serializeQueueEntry(listOf(usage())))

        discard(AndroidCollectionSource.USAGE_EVENTS)

        assertEquals(listOf(lifecycle), JsonSerializer.deserializeQueueEntry(
            db.localDataQuarantineDao().get("dataQueue", "mixed")!!.rawData).toList())
        assertNull(db.localDataQuarantineDao().get("dataQueue", "usage"))
    }

    @Test fun quarantineFailureRollsBackSharedLiveQueueErasure() {
        val setting = usage(null).copy(appPackageName = ANDROID_SYSTEM_PACKAGE, user = "",
            eventType = listOf(0x10001, 0x10002, 0x10003, 0x10004, 0x10010, 0x10011, 0x10020, 0x10021, 0x10030)
                .first { usage(null).copy(appPackageName = ANDROID_SYSTEM_PACKAGE, eventType = it).snapshotSource ==
                    AndroidCollectionSource.DEVICE_SETTINGS })
        val raw = JsonSerializer.serializeQueueEntry(listOf(stored(), setting))
        quarantine("usage", raw)
        db.queueEntryData().insertEntry(QueueEntry(1_000, 1, raw))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_quarantine BEFORE UPDATE ON local_data_quarantine BEGIN SELECT RAISE(ABORT, 'quarantine down'); END",
        )

        assertThrows(SQLiteException::class.java) {
            discard(AndroidCollectionSource.DEVICE_SETTINGS)
        }

        assertArrayEquals(raw, db.localDataQuarantineDao().get("dataQueue", "usage")!!.rawData)
        assertArrayEquals(raw, db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).single().data)
    }

    @Test fun sensorDiscardErasesThatSensorsQuarantinedRowsAndKeepsOtherSensors() {
        listOf("gyroscope", "light").forEach { type ->
            val row = SensorSampleEntry("$type-row", type, "2026-09-28T00:00:00Z", "UTC", 1f, 2f, 3f, null, 1)
            db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
                id = "sensor_samples:${row.id}", sourceTable = "sensor_samples", sourceId = row.id,
                studyId = "study", participantId = "participant", randomDeviceId = "device",
                rawData = serializeMalformedRow(row), reason = LocalOperationalIssue.SAMPLE_QUARANTINED.name,
                createdAt = "2026-09-28T00:00:00Z",
            ))
        }

        discard(AndroidCollectionSource.SENSOR_GYROSCOPE)

        assertNull(db.localDataQuarantineDao().get("sensor_samples", "gyroscope-row"))
        assertNotNull(db.localDataQuarantineDao().get("sensor_samples", "light-row"))
    }

    @Test fun moduleDiscardErasesOnlyItsQuarantineSourceInTheTableTransaction() {
        assertThrows(IllegalStateException::class.java) {
            db.runInTransaction {
                eraseRestrictedQueueAndQuarantineInTransaction(db, ModuleQueue.AUDIO_CONTENT_SAMPLES)
                error("rollback")
            }
        }
        assertEquals(1, db.localDataQuarantineDao().count(restrictedQueueTable(ModuleQueue.AUDIO_CONTENT_SAMPLES)))

        db.runInTransaction {
            eraseRestrictedQueueAndQuarantineInTransaction(db, ModuleQueue.AUDIO_CONTENT_SAMPLES)
        }
        assertNull(db.localDataQuarantineDao().get(restrictedQueueTable(ModuleQueue.AUDIO_CONTENT_SAMPLES), "row-1"))
        assertNotNull(db.localDataQuarantineDao().get(restrictedQueueTable(ModuleQueue.APP_NETWORK_USAGE_SAMPLES), "row-1"))
        assertNotNull(db.localDataQuarantineDao().get("battery_samples", "row-1"))
    }
}
