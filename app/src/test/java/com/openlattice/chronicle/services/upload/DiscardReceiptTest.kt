package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.DiscardedRow
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.storage.QueueEntry
import com.squareup.moshi.JsonDataException
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscardReceiptTest : UsageUploadFixture() {
    @Test fun mixedReceiptDeletesOnlyProvedDiscardsAndReportsOneCumulativeTotal() {
        val queue = db.queueEntryData()
        queue.insertEntries((1L..4L).map { validEntry(it, activityClass = "Main") })
        val reasons = listOf(DiscardedRow(UUID(0, 2), "NOT_CONSENTED"), DiscardedRow(UUID(0, 3), "ERASED"),
            DiscardedRow(UUID(0, 4), "NEW_REASON"))
        assertEquals(0, executor {
            UploadReceipt(setOf(UUID(0, 1)), reasons.map { it.id }.toSet(), 1, reasons)
        }.run())
        assertEquals(0, queue.getSize())
        val hold = db.localDataQuarantineDao().forSource("dataQueue").single()
        assertEquals("$SERVER_DISCARDED_CAPTURE:NEW_REASON", hold.reason)
        assertTrue(hasOriginalHeldAuthorization(db, hold.id))
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.usageUploadSuccessCount)
        assertEquals(1, count("SELECT sum(usageEventsUploaded) FROM upload_stats"))
        val pending = checkNotNull(db.pendingReleases(server))
        val loss = pending.lossCounts.single()
        assertEquals("deleted", loss.reason)
        assertEquals("android_usage_events", loss.source)
        assertEquals(2L, loss.lossCount)
        assertEquals(2L, loss.counterSequence)
        assertTrue(pending.releaseSpans.isEmpty())
        val key = "deleted:${server.backupDestination}:${loss.day}:${loss.source}"
        for (reason in listOf("NOT_CONSENTED", "ERASED")) {
            assertEquals("1", db.lifecycleStateDao().get("$key:$reason")?.value)
        }
        assertEquals(0, executor().run())
        assertEquals(1, posts.size)
        queue.insertEntry(validEntry(5))
        assertEquals(0, executor {
            UploadReceipt(emptySet(), ids(it), 1, listOf(DiscardedRow(UUID(0, 5), "NOT_CONSENTED")))
        }.run())
        val current = db.uploadServerDao().getById(server.id)!!
        val mark = BackupResponse("17:2", "00000001/000000FF", null, false)
        val receipt = UploadReceipt(emptySet(), emptySet(), 0)
        db.confirmReleases(current, pending, receipt, mark)
        val newer = checkNotNull(db.pendingReleases(server))
        assertEquals(loss.copy(lossCount = 3, counterSequence = 3), newer.lossCounts.single())
        db.confirmReleases(current, newer, receipt, mark)
        assertEquals(null, db.pendingReleases(server))
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.usageUploadSuccessCount)
    }

    @Test fun versionMismatchDuplicateForeignOrPartialDetailsCannotSettleAnyRows() {
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        val first = DiscardedRow(UUID(0, 1), "NOT_CONSENTED")
        val second = DiscardedRow(UUID(0, 2), "ERASED")
        for ((version, details) in listOf(2 to listOf(first, second), 1 to listOf(first, first, second),
            1 to listOf(first.copy(id = UUID(0, 3)), second), 1 to listOf(first))) {
            assertEquals(1, executor { UploadReceipt(emptySet(), ids(it), version, details) }.run())
            assertEquals(2, db.queueEntryData().getSize())
            assertEquals(null, db.pendingReleases(server))
            assertTrue(db.localDataQuarantineDao().forSource("dataQueue").isEmpty())
        }
        // The legacy response has no attestation. Preserve the original bytes and evidence.
        assertEquals(0, executor { UploadReceipt(emptySet(), ids(it), 1) }.run())
        assertEquals(2, db.localDataQuarantineDao().forSource("dataQueue").size)
        assertEquals(null, db.pendingReleases(server))
    }

    @Test fun jsonDecoderRejectsDuplicateIdsBeforeSetConversionAndReadsLegacyReceipts() {
        val id = UUID(0, 1)
        val adapter = ChronicleJson.adapter<UploadReceipt>(UploadReceipt::class.java)
        fun parse(accepted: String, rejected: String) =
            adapter.fromJson("""{"acceptedIds":[$accepted],"discardedIds":[$rejected],"settingsVersion":1}""")
        val one = "\"$id\""
        val duplicate = "$one,$one"
        assertTrue(runCatching { parse(duplicate, "") }.exceptionOrNull() is JsonDataException)
        assertTrue(runCatching { parse("", duplicate) }.exceptionOrNull() is JsonDataException)
        assertEquals(UploadReceipt(emptySet(), setOf(id), 1), parse("", one))
        val modern = UploadReceipt(emptySet(), setOf(id), 1, listOf(DiscardedRow(id, "NOT_CONSENTED")))
        assertEquals(modern, adapter.fromJson(adapter.toJson(modern)))
    }

    @Test fun researchReceiptsRequireTheExactPositiveRevisionEvenForFullAcceptance() {
        val adapter = ChronicleJson.adapter<UploadReceipt>(UploadReceipt::class.java)
        for (suffix in listOf("", ""","settingsVersion":0""")) {
            val json = """{"acceptedIds":[],"discardedIds":[]$suffix}"""
            assertTrue(runCatching { adapter.fromJson(json) }.exceptionOrNull() is JsonDataException)
        }
        db.queueEntryData().insertEntry(validEntry(1))
        for (revision in listOf(0, 2)) {
            assertEquals(1, executor { UploadReceipt(ids(it), emptySet(), revision) }.run())
            assertEquals(1, db.queueEntryData().getSize())
        }
        assertEquals(0, executor().run())
        assertEquals(0, db.queueEntryData().getSize())
    }

    @Test fun duplicatePhysicalCopiesCountOnlyOneDeletedWireId() {
        val row = validEntry(1)
        db.queueEntryData().insertEntries(listOf(row, QueueEntry(1002L, 2L, row.data)))
        assertEquals(0, executor {
            UploadReceipt(emptySet(), ids(it), 1, listOf(DiscardedRow(UUID(0, 1), "NOT_CONSENTED")))
        }.run())
        assertEquals(listOf(1), usagePosts)
        assertEquals(0, db.queueEntryData().getSize())
        assertEquals(1L, checkNotNull(db.pendingReleases(server)).lossCounts.single().lossCount)
    }

    @Test fun failedDeletionCounterWriteRollsBackTheEntireReceipt() {
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        db.openHelper.writableDatabase.execSQL("""CREATE TEMP TRIGGER fail_counter BEFORE INSERT ON lifecycle_state
            WHEN NEW.key GLOB 'deleted:*' BEGIN SELECT RAISE(ABORT,'failed counter'); END""")
        assertEquals(1, executor {
            UploadReceipt(setOf(UUID(0, 1)), setOf(UUID(0, 2)), 1, listOf(DiscardedRow(UUID(0, 2), "ERASED")))
        }.run())
        assertEquals(2, db.queueEntryData().getSize())
        assertEquals(0, db.uploadServerDao().getById(server.id)!!.usageUploadSuccessCount)
        assertEquals(null, db.pendingReleases(server))
    }
}
