package com.openlattice.chronicle.services.upload

import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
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

class UploadClockEvidenceTest : UsageUploadFixture() {
    @Test fun aClockExcursionThatEndsBetweenPollsHoldsOnlyTheDisputedCapture() {
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences("server_clock", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val elapsed = SystemClock.elapsedRealtime()
        val clock = ServerClock.of(context)
        clock.measure(Instant.ofEpochMilli(now), elapsed, elapsed)
        val row = validEntry(1)
        val seed = JsonSerializer.deserializeQueueEntry(row.data).single() as ExtractedUsageEvent
        val normal = seed.copy(clientEventId = UUID.randomUUID(),
            timestamp = OffsetDateTime.ofInstant(Instant.ofEpochMilli(now - 60_000), ZoneOffset.UTC))
        val disputed = normal.copy(clientEventId = UUID.randomUUID(), timestamp = normal.timestamp.plusDays(1))
        val evidence = UploadQueueEvidence(UploadQueueTable.USAGE.name, row.queueKey, 7, 12, now)
        db.queueEntryData().insertEntry(QueueEntry(row.writeTimestamp, row.id, JsonSerializer.serializeQueueEntry(listOf(disputed, normal))))
        db.uploadQueueEvidenceDao().put(listOf(evidence))

        assertEquals(0, executor().run())

        assertEquals(listOf(normal.clientEventId), posts.flatten().map { it.clientEventId })
        assertEquals(emptyList<ExtractedUsageEvent>(), queued())
        val held = db.localDataQuarantineDao().forSource(UploadQueueTable.USAGE.tableName).single()
        assertEquals(AMBIGUOUS_CAPTURE_CLOCK, held.reason)
        assertEquals(disputed, JsonSerializer.deserializeQueueEntry(held.rawData).single())
        assertEquals(listOf(evidence.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = held.id)),
            db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)))
    }
}
