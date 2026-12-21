package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.services.enrollment.StatusPoll
import com.openlattice.chronicle.services.enrollment.pollParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.PARTICIPATION_STATUS
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.BackupHolds
import com.openlattice.chronicle.services.upload.BackupRow
import com.openlattice.chronicle.services.upload.BackupResponse
import com.openlattice.chronicle.services.upload.backupDestination
import com.openlattice.chronicle.services.upload.holdUnknownDecision
import com.openlattice.chronicle.services.upload.pendingReleases
import com.openlattice.chronicle.services.upload.recordDeletions
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadServerEntity
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumableStopCountTest : ResearchErasureTestFixture() {
    private val sql get() = db.openHelper.writableDatabase
    private val usage = AndroidCollectionSource.USAGE_EVENTS.id
    private val acceleration = AndroidCollectionSource.SENSOR_ACCELEROMETER.id

    private fun count(table: String) = sql.query("SELECT count(*) FROM $table").use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private fun totals(): Map<String, Int> = sql.query(
        "SELECT key,value FROM lifecycle_state WHERE key GLOB ?", arrayOf("deleted:${owner.backupDestination}:*:STOP")
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                val source = rows.getString(0).removeSuffix(":STOP").substringAfterLast(':')
                put(source, (get(source) ?: 0) + rows.getInt(1))
            }
        }
    }

    private fun status(status: ParticipationStatus, publishedStop: Boolean = false) {
        val at = utc(System.currentTimeMillis() + 10_000L)
        assertTrue(onPersistenceWorker {
            ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(), status,
                if (publishedStop) listOf(CaptureWindow(at, null)) else emptyList(),
                if (publishedStop) HardStop(1, at) else null)
        })
    }

    private fun usageRows(n: Int) {
        val events = List(n) { event(System.currentTimeMillis() - 60_000) }
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(events)))
    }

    private fun sensor() = SensorSampleEntry(UUID.randomUUID().toString(), "accelerometer",
        utc(System.currentTimeMillis() - 60_000).toString(), "UTC", 1f, 2f, 3f, null, 0)

    @Test fun publishedWindowsCannotConsumeTheTenCopiesBeforeCountingAndResumeReportsOnce() {
        usageRows(10)
        status(ParticipationStatus.NOT_ENROLLED, publishedStop = true)
        assertEquals(0, db.queueEntryData().getSize())
        assertEquals(mapOf(usage to 10), totals())
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        status(ParticipationStatus.NOT_ENROLLED, publishedStop = true)
        status(ParticipationStatus.ENROLLED)
        val deletion = checkNotNull(db.pendingReleases(owner)).lossCounts.single()
        assertEquals("deleted", deletion.reason)
        assertEquals(usage, deletion.source)
        assertEquals(10L, deletion.lossCount)
        assertEquals(10L, deletion.counterSequence)
    }

    @Test fun disablingTheConfiguredServerDoesNotTurnAResumableStopIntoATerminalWipe() {
        usageRows(2)
        val held = sensor()
        db.sensorSampleDao().insertAll(listOf(held))
        db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("SENSOR", held.id, 1, 9)))
        db.holdUnknownDecision(owner, 1, 9)
        status(ParticipationStatus.NOT_ENROLLED)
        stopOnPersistenceWorker { db.uploadServerDao().update(owner.copy(enabled = false)) }
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        assertEquals(mapOf(usage to 2), totals())
        assertEquals(listOf(held), db.sensorSampleDao().getByIds(listOf(held.id)))
        assertEquals(1, count("upload_queue_evidence WHERE decisionSeq=9"))
        assertEquals(1, count("lifecycle_state WHERE key GLOB 'unknown-decision:*:9'"))
    }

    @Test fun interruptedStopRetriesAfterRollbackAndPreservesExistingCounters() {
        usageRows(2)
        db.runInTransaction { db.recordDeletions(owner, mapOf((usage to "ERASED") to 3)) }
        check(prefs.edit().putString(PARTICIPATION_STATUS, ParticipationStatus.NOT_ENROLLED.name).commit())
        sql.execSQL("CREATE TRIGGER fail_clear BEFORE DELETE ON dataQueue BEGIN SELECT RAISE(ABORT,'stop'); END")
        runCatching { onPersistenceWorker { ResearchPersistenceGate.initialize(context) } }
        assertEquals(1, db.queueEntryData().getSize())
        assertTrue(totals().isEmpty())
        sql.execSQL("DROP TRIGGER fail_clear")
        repeat(2) { onPersistenceWorker { ResearchPersistenceGate.initialize(context) } }
        assertEquals(mapOf(usage to 2), totals())
        assertEquals(5L, checkNotNull(db.pendingReleases(owner)).lossCounts.sumOf { it.lossCount })
    }

    @Test fun unavailableCounterStorageCannotPreventThePrivacyClear() {
        usageRows(2)
        sql.execSQL("""CREATE TRIGGER refuse_count BEFORE INSERT ON lifecycle_state
            WHEN NEW.key GLOB 'deleted:*:STOP' BEGIN SELECT RAISE(ABORT,'full'); END""")
        status(ParticipationStatus.NOT_ENROLLED)
        assertEquals(0, db.queueEntryData().getSize())
        assertTrue(totals().isEmpty())
        assertTrue(CollectionHardStop.applies(context))
    }

    @Test fun requiredDeclineCountsBeforeTheIndividualModuleEraseAndSparesMissingDecisionRows() {
        stopOnPersistenceWorker {
            db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(
                usage, true, ParticipantDecision.ACCEPTED.name, 0, true, 1))
        }
        usageRows(2)
        val held = QueueEntry(2, 2, row().data)
        db.queueEntryData().insertEntry(held)
        db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("USAGE", "2:2", 1, 7)))
        db.holdUnknownDecision(owner, 1, 7)
        db.sensorSampleDao().insertAll(listOf(sensor()))
        decide(AndroidCollectionSource.USAGE_EVENTS, false)
        assertEquals(mapOf(usage to 2, acceleration to 1), totals())
        assertEquals(listOf(held), db.queueEntryData().getNextEntries(10))
        decide(AndroidCollectionSource.USAGE_EVENTS, true)
        assertEquals(listOf(held), db.queueEntryData().getNextEntries(10))
        assertTrue(db.queueEntryData().getUploadEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).isEmpty())
    }

    @Test fun resumedSameOwnerCountsOnlyTheClosedStopAndKeepsLaterCaptures() {
        val now = System.currentTimeMillis()
        val start = utc(now - 50_000)
        val stop = CaptureWindow(start, utc(now - 40_000))
        val pause = CaptureWindow(utc(now - 30_000), utc(now - 20_000))
        val after = event(now - 10_000)
        val events = List(10) { event(now - 60_000) } + event(now - 25_000) + after
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(events)))
        db.sensorSampleDao().insertAll(listOf(sensor().copy(timestamp = utc(now - 45_000).toString())))
        repeat(2) {
            assertTrue(onPersistenceWorker {
                ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(),
                    ParticipationStatus.ENROLLED, listOf(stop, pause), HardStop(1, start))
            })
        }
        assertEquals(mapOf(usage to 10, acceleration to 1), totals())
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(listOf(after), JsonSerializer.deserializeQueueEntry(db.queueEntryData().getNextEntries(10).single().data))
    }

    @Test fun pauseFlushCountsTheEarlierClosedStopButNotTheCurrentPause() {
        val now = System.currentTimeMillis()
        val start = utc(now - 50_000)
        val windows = listOf(CaptureWindow(start, utc(now - 40_000)), CaptureWindow(utc(now - 10_000), null))
        val after = event(now - 30_000)
        val events = List(10) { event(now - 60_000) } + after + event(now - 5_000)
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(events)))
        withStudyApi { method ->
            check(method == "getDeviceParticipationStatus")
            MobileParticipationStatus(ParticipationStatus.PAUSED, utc(now), windows, HardStop(1, start))
        }.use {
            assertEquals(StatusPoll.APPLIED, onPersistenceWorker { pollParticipationStatus(context) })
        }
        assertEquals(mapOf(usage to 10), totals())
        assertEquals(listOf(after), JsonSerializer.deserializeQueueEntry(db.queueEntryData().getNextEntries(10).single().data))
    }

    @Test fun closedPauseWithoutAStopDoesNotIncrementStopCounts() {
        val now = System.currentTimeMillis()
        usageRows(3)
        assertTrue(onPersistenceWorker {
            ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(),
                ParticipationStatus.ENROLLED, listOf(CaptureWindow(utc(now - 70_000), utc(now - 50_000))))
        })
        assertEquals(0, db.queueEntryData().getSize())
        assertTrue(totals().isEmpty())
    }

    @Test fun missingCredentialDefersRequiredDeclineWithoutErasingUnknownDecisions() {
        val original = owner
        val module = AndroidCollectionSource.SENSOR_ACCELEROMETER
        val held = sensor()
        db.sensorSampleDao().insertAll(listOf(held))
        db.holdUnknownDecision(owner, 1, 1)
        val mark = BackupResponse("12:3", "00000000/000000FF", null, false)
        db.runInTransaction {
            val holds = BackupHolds(db, owner)
            holds.observe(mark, true)
            holds.save(BackupRow("SENSOR:${held.id}", "SENSOR:${held.id}", 0, listOf(module)),
                held.timestamp, byteArrayOf(1), 1, 1, mark)
        }
        stopOnPersistenceWorker {
            db.uploadServerDao().update(original.copy(apiKey = null))
            db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(
                acceleration, true, ParticipantDecision.DECLINED.name, 0, true, 1))
            fence.erase(setOf(module))
            coordinator.replayPendingErasures()
        }
        assertTrue(module in fence.pending())
        assertEquals(1, db.sensorSampleDao().count())
        assertEquals(1, count("backup_copy"))
        stopOnPersistenceWorker {
            db.uploadServerDao().update(original)
            coordinator.replayPendingErasures()
        }
        assertTrue(fence.pending().isEmpty())
        assertEquals(1, db.sensorSampleDao().count())
        assertEquals(1, count("backup_copy"))
        assertTrue(totals().isEmpty())
    }

    @Test fun historicalStopDoesNotInventAReasonOrEraseUnresolvedDecisionEvidence() {
        usageRows(1)
        val row = sensor()
        db.sensorSampleDao().insertAll(listOf(row))
        db.holdUnknownDecision(owner, 1, 1)
        status(ParticipationStatus.ENROLLED, publishedStop = true)
        assertTrue(totals().isEmpty())
        assertEquals(1, db.queueEntryData().getSize())
        assertEquals(listOf(row), db.sensorSampleDao().getByIds(listOf(row.id)))
        status(ParticipationStatus.NOT_ENROLLED, publishedStop = true)
        assertTrue(totals().isEmpty())
        assertEquals(1, db.queueEntryData().getSize())
        assertEquals(1, db.sensorSampleDao().count())
        assertEquals(2, count("upload_queue_evidence WHERE decisionSeq=1"))
        val terminal = db.runInTransaction<Map<String, Int>> { db.stopCounts(owner, terminal = true) }
        assertEquals(mapOf(usage to 1, acceleration to 1), terminal)
    }

    @Test fun currentAcceptanceAndOtherDestinationProtectPayloadWhilePendingCopiesAreCountedOnce() {
        val mark = BackupResponse("12:3", "00000000/000000FF", null, false)
        val other = owner.copy(id = owner.id + 1)
        fun save(server: UploadServerEntity, id: String) {
            val holds = BackupHolds(db, server)
            holds.observe(mark, true)
            holds.save(BackupRow("SENSOR:$id", "SENSOR:$id", 0, listOf(AndroidCollectionSource.SENSOR_ACCELEROMETER)),
                "2026-01-01T12:00:00Z", byteArrayOf(1), 1, 1, mark)
        }
        val pending = sensor()
        db.sensorSampleDao().insertAll(listOf(pending))
        db.runInTransaction {
            save(owner, "accepted")
            save(owner, pending.id)
            save(other, pending.id)
            sql.execSQL("UPDATE backup_copy SET accepted=NULL WHERE item=? AND destination=?",
                arrayOf("SENSOR:${pending.id}", owner.backupDestination))
            assertEquals(mapOf(acceleration to 2), db.stopCounts(owner, terminal = true))
        }
        status(ParticipationStatus.NOT_ENROLLED)
        assertEquals(mapOf(acceleration to 1), totals())
        assertEquals(2, count("backup_payload"))
        assertEquals(2, count("backup_copy"))
        assertEquals(0, count("backup_copy WHERE accepted IS NULL"))
        assertEquals(1, count("backup_copy WHERE destination='${other.backupDestination}'"))
    }
}
