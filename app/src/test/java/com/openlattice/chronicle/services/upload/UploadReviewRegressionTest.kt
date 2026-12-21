package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.eraseSharedQueueModuleQuarantine
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.MAX_PERSISTED_QUEUE_PAYLOAD_BYTES
import com.openlattice.chronicle.storage.forEachArchive
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UploadQueueTable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class UploadReviewRegressionTest : UsageUploadFixture() {
    /** The App Usage row as the separation stores it: no Shared Device Use answer, no section name. */
    private fun stored(id: Long) = (JsonSerializer.deserializeQueueEntry(validEntry(id).data).single() as ExtractedUsageEvent)
        .copy(user = "", activityClass = null)

    @Test fun currentIndivisibleUsageArchiveIsReadAndKeptBeyondTheCursorWindow() {
        val sample = stored(1).copy(applicationLabel = "é".repeat(MAX_PERSISTED_QUEUE_PAYLOAD_BYTES))
        db.queueEntryData().insertEntry(QueueEntry(1001, 1, JsonSerializer.serializeQueueEntry(listOf(sample))))
        assertEquals(0, db.queueEntryData().getSize())
        var retained: ExtractedUsageEvent? = null
        db.runInTransaction {
            eraseSharedQueueModuleQuarantine(db, AndroidCollectionSource.USER_IDENTIFICATION)
            db.forEachArchive(UploadQueueTable.USAGE) {
                retained = JsonSerializer.deserializeQueueEntry(it.rawData).single() as ExtractedUsageEvent
            }
        }
        assertEquals(sample, retained)
    }

    @Test fun oversizedArchiveKeepsItsUsageRowWhenIdentificationIsErased() {
        db.queueEntryData().insertEntry(QueueEntry(1001, 1, JsonSerializer.serializeQueueEntry(listOf(stored(1)))))
        executor { httpError(java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE) }.run()
        val before = db.localDataQuarantineDao().forSource(UploadQueueTable.USAGE.tableName).single()
        db.runInTransaction { eraseSharedQueueModuleQuarantine(db, AndroidCollectionSource.USER_IDENTIFICATION) }
        val archive = db.localDataQuarantineDao().forSource(UploadQueueTable.USAGE.tableName).single()
        assertArrayEquals(before.rawData, archive.rawData)
        assertEquals("a.b.c", (JsonSerializer.deserializeQueueEntry(archive.rawData).single() as ExtractedUsageEvent).appPackageName)
    }

    @Test fun redactingAnArchiveKeepsItsRejectionStatusAndAppVersion() {
        db.queueEntryData().insertEntry(validEntry(1))
        executor { httpError(java.net.HttpURLConnection.HTTP_BAD_REQUEST, rowRejectedBody) }.run()
        val quarantine = db.localDataQuarantineDao()
        val before = quarantine.forSource(UploadQueueTable.USAGE.tableName).single()
        assertEquals(java.net.HttpURLConnection.HTTP_BAD_REQUEST, before.httpStatus)

        db.runInTransaction { eraseSharedQueueModuleQuarantine(db, AndroidCollectionSource.USER_IDENTIFICATION) }

        val after = quarantine.forSource(UploadQueueTable.USAGE.tableName).single()
        assertEquals(java.net.HttpURLConnection.HTTP_BAD_REQUEST, after.httpStatus)
        assertEquals(before.appVersion, after.appVersion)
        assertNotNull(after.appVersion)
    }
}
