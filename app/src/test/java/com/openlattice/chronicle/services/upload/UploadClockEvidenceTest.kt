package com.openlattice.chronicle.services.upload

import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.queueKey
import com.openlattice.chronicle.time.ServerClock
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Owner ruling 2026-12-01: a capture whose time is uncertain is held only when its possible time overlaps a pause. */
class UploadClockEvidenceTest : UsageUploadFixture() {
    private val hour = 3_600_000L

    /** Queues a normal capture and one stamped a day ahead of the clock correction that followed it. */
    private fun queueCorrectedCapture(pause: CaptureWindow?): Triple<ExtractedUsageEvent, ExtractedUsageEvent, UploadQueueEvidence> {
        val now = System.currentTimeMillis()
        context.getSharedPreferences("server_clock", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val elapsed = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(now), elapsed, elapsed)
        if (pause != null) ResearchErasureFence(context).recordCaptureWindows(listOf(pause), null) {}
        val row = validEntry(1)
        val seed = JsonSerializer.deserializeQueueEntry(row.data).single() as ExtractedUsageEvent
        val normal = seed.copy(clientEventId = UUID.randomUUID(),
            timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli(now - 60_000), ZoneOffset.UTC))
        val corrected = normal.copy(clientEventId = UUID.randomUUID(), timestamp = normal.timestamp.plusDays(1))
        db.recordDecisionDelivery(server, 7, 12)
        val evidence = UploadQueueEvidence(UploadQueueTable.USAGE.name, row.queueKey, 7, 12, now)
        db.queueEntryData().insertEntry(QueueEntry(row.writeTimestamp, row.id, JsonSerializer.serializeQueueEntry(listOf(corrected, normal))))
        db.uploadQueueEvidenceDao().put(listOf(evidence))
        return Triple(corrected, normal, evidence)
    }

    @Test fun aNeverPausedParticipantUploadsACaptureWhoseClockWasCorrectedBackwardsAsRecorded() {
        val (corrected, normal) = queueCorrectedCapture(pause = null)

        assertEquals(0, executor().run())

        val sent = posts.flatten()
        assertEquals(listOf(corrected.clientEventId, normal.clientEventId), sent.map { it.clientEventId })
        assertEquals(listOf(corrected.timestamp, normal.timestamp), sent.map { it.timestamp })
        assertEquals(emptyList<ExtractedUsageEvent>(), queued())
        assertEquals(0, db.localDataQuarantineDao().count(UploadQueueTable.USAGE.tableName))
    }

    @Test fun aCorrectedCaptureWhosePossibleTimeOverlapsAPauseIsHeldAndTheRestUploads() {
        val now = System.currentTimeMillis()
        val pause = CaptureWindow(OffsetDateTime.ofInstant(Instant.ofEpochMilli(now - 3 * hour), ZoneOffset.UTC),
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(now - 2 * hour), ZoneOffset.UTC))
        val (corrected, normal, evidence) = queueCorrectedCapture(pause)

        assertEquals(0, executor().run())

        assertEquals(listOf(normal.clientEventId), posts.flatten().map { it.clientEventId })
        assertEquals(emptyList<ExtractedUsageEvent>(), queued())
        val held = db.localDataQuarantineDao().forSource(UploadQueueTable.USAGE.tableName).single()
        assertEquals(AMBIGUOUS_CAPTURE_CLOCK, held.reason)
        assertEquals(corrected, JsonSerializer.deserializeQueueEntry(held.rawData).single())
        assertEquals(listOf(evidence.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = held.id)),
            db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)))
    }
}
