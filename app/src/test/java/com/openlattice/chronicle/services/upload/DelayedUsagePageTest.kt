package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.dropQueuedCapturesInside
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.BatterySampleEntry
import com.openlattice.chronicle.storage.ConnectivityStateSampleEntry
import com.openlattice.chronicle.storage.UploadQueueTable
import java.time.Duration
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.shadows.ShadowSystemClock
import retrofit2.HttpException
import retrofit2.Response

class DelayedUsagePageTest : UsageUploadFixture() {
    @Test fun delayedAcceptanceAlsoSettlesEligibleCopiesFromOtherRows() {
        val queue = db.queueEntryData()
        queue.insertEntries(listOf(validEntry(1), QueueEntry(1002L, 2L, validEntry(1).data)))
        assertEquals(1, executor { retryAfter() }.run())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        assertEquals(0, executor().run())
        assertEquals(listOf(1, 1), usagePosts)
        assertEquals(posts[0], posts[1])
        assertEquals(1, count("SELECT sum(usageEventsUploaded) FROM upload_stats"))
        assertEquals(0, count("SELECT count(*) FROM lifecycle_state WHERE key GLOB 'size:wait:*'"))
        assertEquals(0, queue.getSize())
    }

    @Test fun unreadableDelayedUsageCannotRollBackBatteryErasure() {
        val row = validEntry(1)
        val queue = db.queueEntryData()
        queue.insertEntry(row)
        assertEquals(1, executor { retryAfter() }.run())
        val key = "size:wait:${server.backupDestination}:USAGE"
        val wait = checkNotNull(db.lifecycleStateDao().get(key))
        queue.updateBoundedData(row.writeTimestamp, row.id, "[".toByteArray())
        val time = "2026-09-24T10:00:00.000Z"
        db.batterySampleDao().insertAll(listOf(BatterySampleEntry("a", time, "UTC", 37, "DISCHARGING",
            "UNPLUGGED", 291, 3812, "GOOD")))
        val ms = java.time.Instant.parse(time).toEpochMilli()
        dropQueuedCapturesInside(db, QueueCaptureWindows(listOf(ms..ms), Long.MIN_VALUE, 0, emptyList()))
        assertEquals(0, count("SELECT count(*) FROM battery_samples"))
        assertEquals(1, queue.getSize())
        assertEquals(wait, db.lifecycleStateDao().get(key))
    }

    @Test fun timelineChangeCannotDisplaceAPreviouslyDelayedBackupCopy() {
        val mark = BackupResponse("17:2", "00000001/000000FF", null, false)
        val holds = BackupHolds(db, server)
        db.runInTransaction {
            holds.observe(mark, true)
            for (i in 0L..10L) {
                holds.save(BackupRow("USAGE:${java.util.UUID(0, i)}", "USAGE:${1000L + i}:$i", 0,
                    listOf(AndroidCollectionSource.USAGE_EVENTS)), "2026-09-24T10:00:00Z", validEntry(i).data, 1, 1, mark)
            }
            val next = mark.copy(lineage = "17:3")
            holds.observe(next.copy(accepted = null), false)
            holds.reaccepted("USAGE:${java.util.UUID(0, 0)}", next)
        }
        assertEquals(1, executor { retryAfter() }.run())
        db.runInTransaction { holds.observe(mark.copy(lineage = "17:4", accepted = null), false) }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        assertEquals(1, executor { throw java.io.IOException("stop after first retry") }.run())
        assertEquals(listOf(10, 10), usagePosts)
        assertEquals(posts[0], posts[1])
    }

    @Test fun olderProxyRetryCannotDisplaceTheLastUsageEventFromTheDelayedRequest() {
        val queue = db.queueEntryData()
        queue.insertEntry(validEntry(0))
        assertEquals(0, executor { httpError(413) }.run())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(86_370))
        queue.insertEntries((1L..10L).map { validEntry(it) })
        assertEquals(1, executor {
            retryAfter()
        }.run())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        assertEquals(0, executor().run())
        assertEquals(listOf(1, 10, 10, 1), usagePosts)
        assertEquals(posts[1], posts[2])
        assertEquals(posts[0], posts[3])
        assertEquals(0, queue.getSize())
    }

    private fun retryAfter(): Nothing {
        val response = okhttp3.Response.Builder().request(okhttp3.Request.Builder().url("https://example.invalid").build())
            .protocol(okhttp3.Protocol.HTTP_1_1).message("wait").code(413).header("Retry-After", "60").build()
        throw HttpException(Response.error<Any>("wait".toResponseBody(), response))
    }

    @Test fun retryOfSplitUsageRequestLeavesUnsentSiblingsForAnotherPost() {
        val events = (1L..4L).flatMap { JsonSerializer.deserializeQueueEntry(validEntry(it).data) }
        db.queueEntryData().insertEntry(QueueEntry(1111L, 1L, JsonSerializer.serializeQueueEntry(events)))
        assertEquals(1, executor {
            if (it.size == 4) httpError(413)
            retryAfter()
        }.run())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        assertEquals(0, executor().run())
        assertEquals(listOf(4, 2, 2, 2), usagePosts)
        assertEquals(posts[1], posts[2])
        assertEquals(posts[0].drop(2), posts[3])
        assertEquals(0, db.queueEntryData().getSize())
    }

    @Test fun batteryAndDedicatedRetriesKeepSavedOrderAndRequireCurrentAuthorization() {
        val batteries = db.batterySampleDao()
        val network = db.connectivityStateSampleDao()
        val time = "2026-09-24T10:00:00.000Z"
        val ids = listOf("a", "b", "c", "d")
        batteries.insertAll(ids.map { BatterySampleEntry(it, time, "UTC", 37, "DISCHARGING",
            "UNPLUGGED", 291, 3812, "GOOD") })
        network.insertAll(ids.map { ConnectivityStateSampleEntry(it, time, "UTC", "SNAPSHOT", "WIFI", true, false, true) })
        db.openHelper.writableDatabase.execSQL("UPDATE upload_queue_evidence SET decisionSeq=2 WHERE rowId='b'")
        val saved = listOf("c", "b", "missing", "a")
        val batteryPage = db.retryRows(UploadQueueTable.BATTERY, saved, batteries::getByIds, BatterySampleEntry::id)
        val networkPage = db.retryRows(UploadQueueTable.CONNECTIVITY_STATE, saved, network::getByIds, ConnectivityStateSampleEntry::id)
        assertEquals(listOf("c", "a"), batteryPage.map { it.id })
        assertEquals(listOf("c", "a"), networkPage.map { it.id })
    }
}
