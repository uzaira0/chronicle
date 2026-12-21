package com.openlattice.chronicle.services.upload

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidCollectionSource.BATTERY
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_GRAVITY
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_GYROSCOPE
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_LIGHT
import com.openlattice.chronicle.collection.AndroidCollectionSource.UPLOAD_DIAGNOSTICS
import com.openlattice.chronicle.collection.AndroidCollectionSource.USAGE_EVENTS
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.DiagnosticDeliveryState
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.UNKNOWN_DECISION_PREFIX
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.services.usage.UsageWriteRetry
import com.openlattice.chronicle.models.ExtractedUsageEvent
import java.time.OffsetDateTime
import okhttp3.Headers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackupHoldsTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ChronicleDb::class.java)
        .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
    private val sql = db.openHelper.writableDatabase
    private val server = UploadServerEntity(id = 1, name = "one", url = "https://localhost", studyId = "s",
        participantId = "p", sourceRandomDeviceId = "device")
    private val second = server.copy(id = 2)
    private val mark = BackupResponse("12:3", "00000000/000000FF", null, false)

    init { policy(UPLOAD_DIAGNOSTICS, false) }

    @Test fun pressureStillReleasesCopiesWithoutReportingWhenDiagnosticsAreDeclined() = db.runInTransaction {
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(UPLOAD_DIAGNOSTICS.id, true, "DECLINED", null, false, 1))
        save("private", USAGE_EVENTS)
        assertEquals(1, db.releasePage(true))
        assertEquals(0, count("release_span"))
        assertEquals(0, count("release_count"))
    }

    @After fun close() = db.close()

    private fun scalar(statement: String) = sql.query(statement).use { check(it.moveToFirst()); it.getString(0) }
    private fun count(table: String) = scalar("SELECT count(*) FROM $table").toInt()
    private fun policy(source: AndroidCollectionSource, required: Boolean, version: Int = 1) =
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(source.id, true, "ACCEPTED", null, required, version))

    private fun save(id: String, source: AndroidCollectionSource, owner: UploadServerEntity = server, time: Int = 10, version: Int = 1) {
        sql.execSQL("INSERT OR IGNORE INTO capture_order(queueKey) VALUES(?)", arrayOf(id))
        val holds = BackupHolds(db, owner)
        holds.observe(mark, true)
        holds.save(BackupRow(id, id, 0, listOf(source)), "2026-01-01T00:00:${time}Z", byteArrayOf(1), version, 2, mark)
        holds.settle()
    }

    private fun release() = db.runInTransaction { db.releasePage(true, 1) }

    @Test fun partialUsageRecoverySurvivesCrashAndEmptyRead() {
        val retry = UsageWriteRetry(db, "scope", UsageClockFrame(1, 0))
        val event = ExtractedUsageEvent("org.example", "Activity Resumed", 1,
            OffsetDateTime.parse("2026-01-01T00:00:00Z"), "UTC", "", "Example")
        val pair = listOf(event, event)
        db.runInTransaction { retry.reserve(pair, 1) }
        val pending = "lifecycle_state WHERE value='pending_retry'"
        assertEquals(2, count(pending))
        assertThrows(IllegalStateException::class.java) {
            db.runInTransaction {
                retry.recovered(pair)
                error("killed before commit")
            }
        }
        db.runInTransaction {
            assertFalse(retry.recovered(emptyList()))
            assertEquals(2, count(pending))
            assertFalse(retry.recovered(listOf(event)))
            assertEquals(1, count(pending))
            retry.reserve(pair, 1)
            assertEquals(1, retry.unsaved(pair).size)
            assertTrue(retry.recovered(pair))
            assertEquals(0, count(pending))
        }
    }

    @Test fun releaseIdentityCarriesTheReleaseTimeAcrossRetries() {
        db.runInTransaction { save("b", BATTERY) }
        val start = System.currentTimeMillis()
        release()
        val id = java.util.UUID.fromString(scalar("SELECT id FROM release_span"))
        assertEquals(7, id.version())
        assertTrue((id.mostSignificantBits ushr 16) in start..System.currentTimeMillis())
    }

    @Test fun headersAndFloor() {
        val parsed = BackupResponse.parse(Headers.headersOf("X-Chronicle-System-ID", "12", "X-Chronicle-Timeline", "3",
            "X-Chronicle-Accepted-LSN", "0/ff", "X-Chronicle-Phone-Hold", "covered"))
        assertEquals(mark, parsed)
        assertTrue(StorageAdmission.shouldPause(49, 1000))
        assertFalse(StorageAdmission.shouldPause(50, 1000))
        assertFalse(StorageAdmission.shouldPause(500L * 1024 * 1024))
    }

    @Test fun zeroWalPositionIsOnlyACoverageFloor() = db.runInTransaction {
        val holds = BackupHolds(db, server)
        for (zero in listOf("0/0", "0/00000000", "00000000/00000000")) {
            val parsed = checkNotNull(BackupResponse.parse(Headers.headersOf(
                "X-Chronicle-System-ID", "12", "X-Chronicle-Timeline", "3",
                "X-Chronicle-Accepted-LSN", zero, "X-Chronicle-Backed-Up-Through", zero)))
            assertNull(parsed.accepted)
            assertEquals("00000000/00000000", parsed.boundary)
            assertThrows(IllegalStateException::class.java) { holds.observe(parsed, true) }
            assertTrue(holds.observe(parsed, false))
        }
    }

    @Test fun releaseAtZeroCoverageStillProducesADeliverableReport() = db.runInTransaction {
        save("BATTERY:early", BATTERY)
        BackupHolds(db, server).observe(mark.copy(boundary = "00000000/00000000"), false)
        assertEquals(1, db.releasePage(true))
        val report = checkNotNull(db.pendingReleases(server))
        assertEquals("0/FF", report.releaseSpans.single().acceptMark)
        assertNull(report.releaseSpans.single().coveredThroughAtRelease)
        assertEquals("00000000/00000000", scalar("SELECT boundary FROM backup_status"))
        assertEquals("00000000/00000000", scalar("SELECT boundary FROM release_span"))
        assertEquals(1L, report.lossCounts.single().lossCount)
    }

    @Test fun strictCoverageScopedByDestinationAndTimeline() = db.runInTransaction {
        val first = BackupHolds(db, server)
        assertFalse(first.observe(null, true))
        save("a", USAGE_EVENTS)
        save("a", USAGE_EVENTS, second)
        assertThrows(IllegalStateException::class.java) { first.observe(null, true) }
        first.observe(mark.copy(boundary = mark.accepted), false)
        first.settle()
        val covered = mark.copy(boundary = "00000000/00000100")
        assertEquals(2, count("backup_copy"))
        first.observe(covered, false)
        first.settle()
        assertEquals(1, count("backup_copy"))
        assertEquals(1, count("backup_payload"))
        BackupHolds(db, second).apply { observe(covered, false); settle() }
        assertEquals(0, count("backup_payload"))
        assertEquals(0, count("release_count"))
    }

    @Test fun incompleteStatusDoesNotAllowUnmarkedUploadsOrAdvertiseBursts() = db.runInTransaction {
        val holds = BackupHolds(db, server)
        val partial = BackupResponse.parse(Headers.headersOf("X-Chronicle-Sensor-Upload", "protobuf",
            "X-Chronicle-Phone-Hold", "accepted"))
        assertFalse(holds.observe(partial, false))
        assertThrows(IllegalStateException::class.java) { holds.observe(null, true) }
        assertEquals(1, count("backup_status WHERE lineage IS NULL AND release=0 AND protobuf=0"))
    }

    @Test fun olderCoverageCannotReapplyAStalePolicyForTheSameDatabase() = db.runInTransaction {
        save("a", USAGE_EVENTS)
        val holds = BackupHolds(db, server)
        holds.observe(mark.copy(boundary = mark.accepted), false)
        val late = mark.copy(boundary = "00000000/000000FE", release = true, protobuf = true)
        assertFalse(holds.observe(late, false))
        assertTrue(holds.observe(late, true))
        holds.settle()
        assertEquals(1, count("backup_status WHERE boundary='00000000/000000FF' AND release=0 AND protobuf=0"))
        assertEquals(1, count("backup_copy"))
    }

    @Test fun newTimelineWithoutCoverageRetiresOldMarksAndDelayedResponses() = db.runInTransaction {
        save("a", USAGE_EVENTS)
        val first = BackupHolds(db, server)
        first.observe(mark.copy(boundary = mark.accepted, protobuf = true), false)
        first.observe(BackupResponse("12:4", null, null, null), false)
        assertEquals(1, count("backup_status WHERE lineage='12:4' AND boundary IS NULL AND protobuf=0 AND release=0"))
        val late = mark.copy(boundary = "00000000/00000100", release = true, protobuf = true)
        val reopened = BackupHolds(db, server)
        assertFalse(reopened.observe(late, false))
        assertThrows(IllegalStateException::class.java) { reopened.observe(late, true) }
        reopened.settle()
        assertEquals(0, db.releasePage(pressure = true))
        assertEquals(1, count("backup_payload"))
        assertEquals(0, count("release_count"))
    }

    @Test fun newClusterPolicyAndOtherDestinationCannotReleaseAStaleCopy() = db.runInTransaction {
        save("a", USAGE_EVENTS)
        save("a", USAGE_EVENTS, second)
        val changed = mark.copy(lineage = "13:1", release = true)
        BackupHolds(db, server).apply { observe(changed, true); settle() }
        BackupHolds(db, second).apply { observe(mark.copy(release = true), false); settle() }
        assertEquals(2, count("backup_copy"))
        assertEquals(0, db.releasePage(pressure = true))
        val first = BackupHolds(db, server)
        first.observe(changed.copy(boundary = "00000000/00000100", release = false), false)
        first.settle()
        assertEquals(2, count("backup_copy"))
        assertEquals(0, count("release_span"))
        assertEquals("01", scalar("SELECT hex(payload) FROM backup_payload"))
        val fresh = changed.copy(accepted = "00000000/00000101", release = false)
        first.observe(fresh, true)
        first.save(BackupRow("a", "a", 0, listOf(USAGE_EVENTS)), "2026-01-01T00:00:10Z", byteArrayOf(1), 1, 2, fresh)
        first.settle()
        assertEquals(1, count("backup_copy WHERE lineage='13:1' AND accepted='00000000/00000101'"))
        first.observe(fresh.copy(boundary = "00000000/00000102"), false)
        first.settle()
        assertEquals(1, count("backup_copy WHERE lineage='12:3'"))
        assertEquals(0, count("release_count"))
    }

    @Test fun olderStatusWithoutAPairDoesNotForgetAcceptedCopiesOnRestore() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        save("a", USAGE_EVENTS)
        sql.execSQL("UPDATE backup_status SET lineage=NULL,protobuf=1")
        val first = BackupHolds(db, server)
        first.observe(BackupResponse("13:1", null, null, true), false)
        assertFalse(first.observe(mark.copy(boundary = "00000000/00000100"), false))
        first.settle()
        assertEquals(1, count("backup_payload"))
        assertEquals(1, count("lifecycle_state WHERE value='retired'"))
        db.uploadServerDao().delete(server.id)
        assertEquals(0, count("lifecycle_state WHERE value='retired'"))
    }

    @Test fun missingDecisionBlocksReplayCoverageAndPressureUntilEnrollmentEnds() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2)
        save("BATTERY:x", BATTERY)
        db.holdUnknownDecision(server, 1, 2)
        val holds = BackupHolds(db, server)
        holds.observe(mark.copy(boundary = "00000000/00000100", release = true), false)
        holds.settle()
        assertEquals(0, db.releasePage(true))
        assertEquals(1, count("backup_copy"))
        holds.observe(mark.copy(lineage = "13:4"), false)
        val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
        assertTrue(db.replayPage(server, UploadQueueTable.BATTERY, windows, 10).isEmpty())
        assertEquals(1, count("backup_payload"))
        assertEquals(0, count("release_span"))
        db.uploadServerDao().delete(server.id)
        assertEquals(0, count("backup_payload"))
        assertFalse(db.decisionHeld(server, 1, 2))
    }

    @Test fun restoredDecisionNeedsFreshAcceptanceBeforeCoverageOrPressure() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2, "original")
        save("BATTERY:x", BATTERY)
        save("BATTERY:y", BATTERY, second)
        val holds = BackupHolds(db, server)
        holds.retryDecision(2)
        assertEquals(1, count("backup_copy WHERE lineage='12:3' AND item='BATTERY:y'"))
        holds.observe(mark.copy(boundary = "00000000/00000100"), false)
        holds.settle()
        assertEquals(1, count("backup_copy WHERE item='BATTERY:x'"))
        val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
        assertEquals("BATTERY:x", db.replayPage(server, UploadQueueTable.BATTERY, windows, 10).single().item)
        assertEquals(1, db.releasePage(true))
        assertEquals(1, count("backup_copy WHERE item='BATTERY:x'"))
        holds.reaccepted("BATTERY:x", mark.copy(accepted = "00000000/00000101"))
        holds.settle()
        assertEquals(1, count("backup_copy WHERE item='BATTERY:x'"))
        holds.observe(mark.copy(boundary = "00000000/00000102"), false)
        holds.settle()
        assertEquals(0, count("backup_copy WHERE item='BATTERY:x'"))
    }

    @Test fun aPeerReturningCannotReleaseAnotherPeersPreRestoreAcceptance() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2, "original")
        save("BATTERY:x", BATTERY)
        sql.execSQL("INSERT INTO backup_copy(item,destination,required) VALUES('BATTERY:x',?,1)",
            arrayOf(second.backupDestination))
        // A later refusal for the same decision holds every earlier copy on that destination.
        db.holdUnknownDecision(server, 1, 2)
        val covered = mark.copy(boundary = "00000000/00000100")
        val first = BackupHolds(db, server)
        first.observe(covered, false)
        first.settle()
        assertEquals(2, count("backup_copy"))
        first.retryDecision(2)
        db.lifecycleStateDao().delete("$UNKNOWN_DECISION_PREFIX${server.backupDestination}:2")
        save("BATTERY:x", BATTERY, second)
        BackupHolds(db, second).apply { observe(covered, false); settle() }
        first.settle()
        assertEquals(1, count("backup_copy"))
        assertEquals(0, db.releasePage(true))
        assertEquals(1, count("backup_payload"))
        first.reaccepted("BATTERY:x", mark.copy(accepted = "00000000/00000101"))
        first.settle()
        assertEquals(1, count("backup_payload"))
        first.observe(mark.copy(boundary = "00000000/00000102"), false)
        first.settle()
        assertEquals(0, count("backup_payload"))
    }

    @Test fun pendingPreventsBothPressureAndSwitchRelease() {
        db.runInTransaction {
            save("a", USAGE_EVENTS)
            sql.execSQL("INSERT INTO backup_copy(item,destination,required) VALUES('a','other',1)")
            BackupHolds(db, server).apply { observe(mark.copy(release = true), false); settle() }
        }
        release()
        assertEquals(1, count("backup_payload"))
        db.runInTransaction {
            save("a", USAGE_EVENTS, second)
            BackupHolds(db, second).apply { observe(mark.copy(release = true), false); settle() }
            BackupHolds(db, server).apply { observe(mark.copy(release = true), false); settle() }
            assertEquals(1, count("backup_payload"))
            sql.execSQL("DELETE FROM backup_copy WHERE destination='other'")
            BackupHolds(db, server).settle()
        }
        assertEquals(0, count("backup_payload"))
        assertEquals(2, count("release_span"))
        assertEquals(2, count("release_count"))
    }

    private fun assertPendingDiagnostic(pending: UploadDiagnosticEntity) {
        val outstanding = db.uploadDiagnosticDao().pending(server.studyId, server.participantId,
            server.sourceRandomDeviceId, server.backupDestination).single()
        assertEquals(pending.id, outstanding.id)
        assertEquals(pending.count, outstanding.count)
        assertEquals(2, count("backup_copy WHERE item='ACK:pending'"))
        assertEquals("synthetic-receipt", db.decisionReceipt(server, 1, 2))
        assertTrue(db.decisionDelivered(server, 1, 2))
    }

    @Test fun releaseOlderAcknowledgmentsAfterDiagnosticsWithoutTouchingPendingCopiesOrReceipts() {
        val pending = UploadDiagnosticEntity("pending", server.studyId, server.participantId, server.sourceRandomDeviceId,
            server.backupDestination, "2026-01-01", "BATTERY", "issue", 7, "2026-01-01T00:00:10Z",
            "2026-01-01T00:00:10Z", null, null)
        db.runInTransaction {
            db.uploadServerDao().insert(server)
            db.recordDecisionDelivery(server, 1, 2, "synthetic-receipt")
            db.uploadDiagnosticDao().upsert(pending)
            db.recordDeletions(server, mapOf((BATTERY.id to "STOP") to 2, (BATTERY.id to "NOT_CONSENTED") to 3))
            db.recordDeletions(second, mapOf((BATTERY.id to "STOP") to 11))
            // An earlier pressure release contributes to this day's cumulative diagnostics total.
            save("DIAGNOSTICS:prior", UPLOAD_DIAGNOSTICS)
            assertEquals(1, db.releasePage(true))
            save("ACK:old", UPLOAD_DIAGNOSTICS)
            save("ACK:new", UPLOAD_DIAGNOSTICS)
            save("DIAGNOSTICS:old", UPLOAD_DIAGNOSTICS)
            save("DIAGNOSTICS:new", UPLOAD_DIAGNOSTICS)
            save("ACK:pending", UPLOAD_DIAGNOSTICS)
            save("ACK:pending", UPLOAD_DIAGNOSTICS, second)
            sql.execSQL("UPDATE backup_copy SET accepted=NULL WHERE item='ACK:pending' AND destination=?",
                arrayOf(second.backupDestination))
            assertEquals(5, count("backup_payload WHERE rank=29"))
            save("usage", USAGE_EVENTS)
        }
        val before = checkNotNull(db.pendingReleases(server))
        val peer = checkNotNull(db.pendingReleases(second))
        assertEquals(11L, peer.lossCounts.single().lossCount)
        assertTrue(peer.releaseSpans.isEmpty())
        val prior = before.lossCounts.single { it.reason == "released_unconfirmed" }
        assertEquals(UPLOAD_DIAGNOSTICS.id, prior.source)
        assertEquals(1L, prior.lossCount)
        val deleted = before.lossCounts.single { it.reason == "deleted" }
        assertEquals(BATTERY.id, deleted.source)
        assertEquals(5L, deleted.lossCount)
        for (item in listOf("usage", "DIAGNOSTICS:old", "DIAGNOSTICS:new", "ACK:old", "ACK:new")) {
            assertEquals(1, count("backup_payload WHERE item='$item'"))
            release()
            assertEquals(0, count("backup_payload WHERE item='$item'"))
        }
        release()
        assertEquals(2, count("backup_copy WHERE item='ACK:pending'"))
        assertEquals(1, count("backup_payload"))
        val after = checkNotNull(db.pendingReleases(server))
        assertEquals(3, after.lossCounts.size)
        assertTrue(deleted in after.lossCounts)
        assertTrue(prior.copy(lossCount = 5, counterSequence = 5) in after.lossCounts)
        assertTrue(prior.copy(source = USAGE_EVENTS.id) in after.lossCounts)
        assertEquals(6, after.releaseSpans.size)
        assertTrue(after.releaseSpans.containsAll(before.releaseSpans))
        assertEquals(peer, db.pendingReleases(second))
        db.confirmReleases(server, after, UploadReceipt(after.releaseSpans.map { it.id }.toSet(), emptySet(), 0), mark)
        assertNull(db.pendingReleases(server))
        assertEquals(peer, db.pendingReleases(second))
        assertPendingDiagnostic(pending)
    }

    @Test fun rankBeforeAgeAndConservativePolicyAcrossBothChanges() {
        db.runInTransaction {
            policy(USAGE_EVENTS, false)
            policy(BATTERY, false)
            policy(SENSOR_GRAVITY, true)
            policy(SENSOR_LIGHT, false)
            save("usage", USAGE_EVENTS)
            save("old", BATTERY, time = 55)
            save("new", BATTERY, time = 11)
            save("gravity", SENSOR_GRAVITY)
            save("light", SENSOR_LIGHT)
            save("unknown", SENSOR_GYROSCOPE)
            save("ops", UPLOAD_DIAGNOSTICS)
            policy(SENSOR_GRAVITY, false, 2)
            policy(SENSOR_LIGHT, true, 2)
        }
        for (item in listOf("old", "new", "usage", "gravity", "unknown", "light", "ops")) {
            assertEquals(1, count("backup_payload WHERE item='$item'"))
            release()
            assertEquals(0, count("backup_payload WHERE item='$item'"))
        }
        assertEquals("2", scalar("SELECT releasedUnconfirmed FROM release_count WHERE source='android_battery'"))
    }

    @Test fun crashAtEveryWriteRollsBackAndRetryCountsOnce() {
        db.runInTransaction { save("a", BATTERY) }
        for (step in listOf("INSERT ON release_span", "UPDATE ON release_count", "DELETE ON backup_copy", "DELETE ON backup_payload")) {
            sql.execSQL("CREATE TRIGGER fail BEFORE $step BEGIN SELECT RAISE(ABORT,'crash'); END")
            assertThrows(Exception::class.java) { release() }
            sql.execSQL("DROP TRIGGER fail")
            assertEquals(1, count("backup_payload"))
            assertEquals(1, count("backup_copy"))
            assertEquals(0, count("release_span"))
            assertEquals(0, count("release_count"))
        }
        release()
        release()
        assertEquals("1", scalar("SELECT releasedUnconfirmed FROM release_count"))
    }

    @Test fun replacementUsesOnlyTheAffectedDestinationAndProtectsOutstandingCopies() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
        db.recordDecisionDelivery(server, 1, 2)
        fun page(owner: UploadServerEntity) = db.replayPage(owner,
            UploadQueueTable.BATTERY, windows, 10)
        save("BATTERY:x", BATTERY)
        save("BATTERY:x", BATTERY, second)
        val changed = mark.copy(lineage = "13:4")
        val holds = BackupHolds(db, server)
        holds.observe(changed, false)
        assertEquals("x", page(server).single().evidence.rowId)
        assertTrue(page(server.copy(createdAt = "other")).isEmpty())
        assertTrue(page(server.copy(participantId = "other")).isEmpty())
        assertEquals(0, db.releasePage(true))
        holds.reaccepted("BATTERY:x", changed)
        assertEquals(1, count("backup_copy WHERE lineage='12:3'"))
        holds.observe(changed.copy(boundary = "00000000/00000100"), false)
        holds.settle()
        assertEquals(1, count("backup_payload"))
        assertEquals(1, count("backup_copy WHERE lineage='12:3'"))
        holds.reaccepted("BATTERY:x", changed)
        assertEquals(1, count("backup_copy"))
        assertEquals(1, db.releasePage(true))
        assertEquals(second.backupDestination, scalar("SELECT destination FROM release_span"))
    }

    @Test fun pausedPageCannotHideAnEligibleReplayBehindIt() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2)
        save("BATTERY:blocked", BATTERY, time = 11)
        save("BATTERY:allowed", BATTERY, time = 22)
        BackupHolds(db, server).observe(mark.copy(lineage = "13:4"), false)
        val start = OffsetDateTime.parse("2026-01-01T00:00:10Z").toInstant().toEpochMilli()
        val windows = QueueCaptureWindows(listOf(start..start + 2000), Long.MIN_VALUE, 0, emptyList())
        assertEquals("allowed", db.replayPage(server, UploadQueueTable.BATTERY, windows, 1).single().evidence.rowId)
        assertEquals(0, db.releasePage(true))
        assertEquals(2, count("backup_payload"))
    }

    @Test fun policyHeldCaptureCannotChooseTheReplayRevisionOrHideTheNextPage() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2)
        save("SENSOR:held", SENSOR_LIGHT, version = 1)
        db.recordDecisionDelivery(server, 2, 2)
        save("SENSOR:ready", SENSOR_GRAVITY, version = 2)
        BackupHolds(db, server).observe(mark.copy(lineage = "13:4"), false)
        val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
        // Simulate a distribution that supports gravity but holds light.
        for (limit in listOf(1, 2)) {
            val page = db.replayPage(server, UploadQueueTable.SENSOR, windows, limit) {
                it.evidence.rowId != "held"
            }
            assertEquals("ready", page.single().evidence.rowId)
            assertEquals(2, page.single().evidence.settingsVersion)
        }
        assertEquals(2, count("backup_payload"))
    }

    @Test fun replayCarriesOneWholeBurstAcrossPagesAndSkipsAPartiallyHeldBurst() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2)
        repeat(501) { save("SENSOR:$it", SENSOR_GRAVITY) }
        sql.execSQL("UPDATE capture_order SET burstSeq=1,burstSize=501")
        save("SENSOR:next", SENSOR_LIGHT)
        sql.execSQL("UPDATE capture_order SET burstSeq=502,burstSize=1 WHERE queueKey='SENSOR:next'")
        BackupHolds(db, server).observe(mark.copy(lineage = "13:4", protobuf = true), false)
        val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
        val page = db.replayPage(server, UploadQueueTable.SENSOR, windows, 500)
        assertEquals((0..500).map { it.toString() }, page.map { it.evidence.rowId })
        assertTrue(page.all { it.burst == 1L })
        val allowed = db.replayPage(server, UploadQueueTable.SENSOR, windows, 500) { it.evidence.rowId != "500" }
        assertEquals("next", allowed.single().evidence.rowId)
        assertEquals(502, count("backup_payload"))
        assertEquals(0, db.releasePage(true))
    }

    @Test fun replaySkipsAnImpossibleBurstSizeBeforeDecodingWithoutRemovingIt() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 1, 2)
        save("SENSOR:invalid", SENSOR_GRAVITY)
        save("SENSOR:next", SENSOR_LIGHT)
        sql.execSQL("UPDATE capture_order SET burstSeq=seq,burstSize=CASE queueKey WHEN 'SENSOR:invalid' THEN 32001 ELSE 1 END")
        BackupHolds(db, server).observe(mark.copy(lineage = "13:4", protobuf = true), false)
        val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
        val replay = db.replayPage(server, UploadQueueTable.SENSOR, windows, 1) {
            assertEquals("next", it.evidence.rowId)
            true
        }
        assertEquals("next", replay.single().evidence.rowId)
        assertEquals(2, count("backup_payload"))
    }

    @Test fun pressureKeepsBurstReplayIdentityIntactAcrossAPageBoundary() = db.runInTransaction {
        save("SENSOR:a", SENSOR_GRAVITY)
        save("SENSOR:b", SENSOR_GRAVITY)
        sql.execSQL("UPDATE capture_order SET burstSeq=1,burstSize=2")
        sql.execSQL("INSERT INTO backup_copy(item,destination,required) VALUES('SENSOR:b','other',1)")
        assertEquals(0, db.releasePage(true, 1))
        assertEquals(2, count("backup_payload"))
        sql.execSQL("DELETE FROM backup_copy WHERE destination='other'")
        assertEquals(2, db.releasePage(true, 1))
        assertEquals(0, count("backup_payload"))
        assertEquals("2", scalar("SELECT releasedUnconfirmed FROM release_count"))
    }

    @Test fun replacementRequeuesOnlyThisOwnersDecisionsAndDeliveredDiagnosticsOnce() = db.runInTransaction {
        db.uploadServerDao().insert(server)
        val holds = BackupHolds(db, server)
        holds.observe(mark, true)
        db.recordDecisionDelivery(server, 3, 4)
        holds.save(BackupRow("ACK:key", "ACK:key", 0, listOf(UPLOAD_DIAGNOSTICS)), "2026-01-01T00:00:10Z",
            "original decision".toByteArray(), 3, 4, mark)
        val row = UploadDiagnosticEntity("event", server.studyId, server.participantId, server.sourceRandomDeviceId,
            server.backupDestination, "2026-01-01", "BATTERY", "issue", 1, "2026-01-01T00:00:10Z",
            "2026-01-01T00:00:10Z", null, null, DiagnosticDeliveryState.DELIVERED)
        db.uploadDiagnosticDao().upsert(row)
        db.uploadDiagnosticDao().upsert(row.copy(id = "other", enrollmentEpoch = second.backupDestination))
        save("DIAGNOSTICS:event", UPLOAD_DIAGNOSTICS)
        save("DIAGNOSTICS:other", UPLOAD_DIAGNOSTICS, second)
        repeat(2) { holds.observe(mark.copy(lineage = "13:1"), false) }
        assertFalse(db.decisionDelivered(server, 3, 4))
        assertEquals("original decision", db.pendingCollectionAckDao().getAll().single().record)
        assertEquals("event", scalar("SELECT id FROM upload_diagnostics WHERE deliveryState='PENDING'"))
        assertEquals(1, count("upload_diagnostics WHERE deliveryState='DELIVERED'"))
        assertEquals(1, db.releasePage(true))
        assertEquals(2, count("backup_payload"))
    }

    @Test fun delayedAcceptancePreservesInterveningRequiredRevision() {
        db.runInTransaction {
            policy(SENSOR_GRAVITY, false)
            sql.execSQL("INSERT INTO capture_order(queueKey) VALUES('delayed')")
            policy(SENSOR_GRAVITY, true, 2)
            policy(SENSOR_GRAVITY, false, 3)
            save("current", SENSOR_GRAVITY, version = 3)
            save("delayed", SENSOR_GRAVITY)
        }
        release()
        assertEquals("delayed", scalar("SELECT item FROM backup_copy"))
        assertEquals(1, count("backup_copy WHERE required=1"))
        assertEquals(1, count("release_span"))
    }
}
