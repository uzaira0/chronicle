package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.sink.SensorSampleSink
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.MalformedSampleQuarantine
import com.openlattice.chronicle.services.upload.UploadWorkerDelegate
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.services.upload.quarantineMalformedSample
import com.openlattice.chronicle.storage.BatterySampleEntry
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.queueKey
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.time.ServerClock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.shadows.ShadowSystemClock

/**
 * Owner ruling 2026-12-01, "hold only near a pause": a capture whose time is uncertain stays on the device only while
 * the times its clock evidence admits overlap a pause, stop or withdrawal window the device knows. Every other capture
 * uploads as recorded, and a check-in releases a held capture once its possible time lies outside every window.
 */
class HoldOnlyNearPauseTest : ResearchErasureTestFixture() {
    private val minute = TimeUnit.MINUTES.toMillis(1)
    private val hour = TimeUnit.HOURS.toMillis(1)
    private val now = System.currentTimeMillis()
    private val pause = CaptureWindow(utc(now - 3 * hour), utc(now - 2 * hour))

    private fun boot(count: Int) = Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, count)

    /** A status poll in the current boot: the device clock agrees with the server's. */
    private fun measure() {
        val elapsed = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(System.currentTimeMillis()), elapsed, elapsed)
    }

    private fun checkIn(windows: List<CaptureWindow> = listOf(pause)) {
        measure()
        assertTrue(onPersistenceWorker {
            ResearchPersistenceGate.applyCaptureWindows(context, owner, fence.settingsGeneration(), windows, null)
        })
    }

    private fun sensor(id: String, at: Long, observed: LongRange? = null, epoch: String? = null) = SensorSampleEntry(id,
        AndroidSensorType.accelerometer.name, utc(at).toString(), "UTC", 1f, 2f, 3f, null, 0,
        serverCaptureStartMillis = observed?.first, serverCaptureEndMillis = observed?.last, captureClockEpoch = epoch)

    private fun battery(id: String, at: Long) = BatterySampleEntry(id, utc(at).toString(), "UTC", 50, "CHARGING", "USB", 200, 4000, "GOOD")

    private fun queuedSensors() = db.sensorSampleDao().getOldest(100).map { it.id }.toSet()
    private fun queuedUsage() = db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 100)
        .flatMap { JsonSerializer.deserializeQueueEntry(it.data) }.filterIsInstance<ExtractedUsageEvent>()
    private fun held(table: UploadQueueTable) = db.localDataQuarantineDao().forSource(table.tableName)
        .onEach { assertEquals(AMBIGUOUS_CAPTURE_CLOCK, it.reason) }

    @Test fun evidenceCursorsTrackInsertionsRatherThanTheTextOfTheSampleId() {
        val evidence = db.uploadQueueEvidenceDao()
        val before = evidence.lastRowNumber()
        evidence.put(listOf(UploadQueueEvidence(UploadQueueTable.SENSOR.name, "opaque-id", 7)))
        assertEquals(before + 1, evidence.lastRowNumber())
        assertEquals(listOf(UploadQueueTable.SENSOR.name), evidence.newPayloadTypes(before))
        evidence.markNewRowsQueuedBy(before, 123)
        assertEquals(123L, evidence.get(UploadQueueTable.SENSOR.name, listOf("opaque-id")).single().queuedByServerMillis)
    }

    /** R2: before the first check-in of a boot, a capture outside every window is queued; one inside a window is held. */
    @Test fun rebootCapturesOfAParticipantWithAPastPauseQueueUnlessTheyOverlapIt() {
        boot(4)
        checkIn()
        boot(5)
        val sink = SensorSampleSink(db.sensorSampleDao(), ResearchPersistenceGate.guard(context))
        assertTrue(onPersistenceWorker {
            sink.write(listOf(sensor("after-reboot", now), sensor("inside-pause", now - 150 * minute)))
        } is ModuleResult.Ok)
        assertTrue(onPersistenceWorker {
            ResearchPersistenceGate.captureObservation(context, AndroidCollectionSource.BATTERY)
                .persist { db.batterySampleDao().insertAll(listOf(battery("battery-after-reboot", now))) }
        })

        assertEquals(setOf("after-reboot"), queuedSensors())
        assertEquals(listOf("battery-after-reboot"), db.batterySampleDao().getOldest(10).map { it.id })
        assertEquals(listOf("inside-pause"), held(UploadQueueTable.SENSOR).map { JSONObject(String(it.rawData)).getString("id") })
        assertEquals(emptyList<Any>(), held(UploadQueueTable.BATTERY))
    }

    /** R2: the first check-in after a reboot starts a new clock epoch; an offline backlog outside every window stays queued. */
    @Test fun aPreRebootOfflineSensorBacklogStaysQueuedAtTheFirstCheckInUnlessItOverlapsAPause() {
        boot(4)
        checkIn()
        val epoch = checkNotNull(ServerClock.of(context).captureClockEpochNow())
        val backlog = now - 10 * minute
        val edge = now - 2 * hour
        db.sensorSampleDao().insertAll(listOf(
            sensor("backlog", backlog, backlog..backlog + 1, epoch),
            sensor("pause-edge", edge, edge - minute..edge + minute, epoch),
            sensor("inside-pause", now - 150 * minute, (now - 150 * minute)..(now - 150 * minute + 1), epoch)))
        boot(5)
        checkIn()

        assertEquals(setOf("backlog"), queuedSensors())
        assertEquals(listOf("pause-edge"), held(UploadQueueTable.SENSOR).map { JSONObject(String(it.rawData)).getString("id") })
    }

    /**
     * Release: build 92 held captures for every participant. The next check-in returns each hold whose possible time lies
     * outside every window to its queue with its own id and authorization; a second check-in changes nothing, and the
     * capture uploads once. A hold overlapping a window stays held.
     */
    @Test fun aBuild92HoldOutsideEveryWindowReturnsToItsQueueOnceAndOneOverlappingAWindowStaysHeld() {
        boot(4)
        measure()
        val usage = event(now - 20 * minute).copy(clientEventId = UUID.randomUUID())
        val queuedBy = now - 19 * minute
        hold(UploadQueueTable.USAGE, "1:1:${usage.clientEventId}", JsonSerializer.serializeQueueEntry(listOf(usage)), queuedBy)
        hold(UploadQueueTable.BATTERY, "battery-out", serializeMalformedRow(battery("battery-out", now - 30 * minute)), queuedBy)
        // Build 92's check-in hold copied the sensor row's columns; its reboot hold had no queue time.
        hold(UploadQueueTable.SENSOR, "clock:sensor-out:${UUID.randomUUID()}", columns(sensor("sensor-out", now - 40 * minute)), null)
        hold(UploadQueueTable.SENSOR, "clock:sensor-in:${UUID.randomUUID()}", columns(sensor("sensor-in", now - 150 * minute)), null)

        checkIn()
        checkIn()

        assertEquals(setOf("sensor-out"), queuedSensors())
        assertEquals(listOf("battery-out"), db.batterySampleDao().getOldest(10).map { it.id })
        assertEquals(listOf(usage), queuedUsage())
        assertEquals(listOf("sensor-in"), held(UploadQueueTable.SENSOR).map { JSONObject(String(it.rawData)).getString("id") })
        assertEquals(emptyList<Any>(), held(UploadQueueTable.USAGE) + held(UploadQueueTable.BATTERY))
        val usageRow = db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 10).single()
        assertEquals("1:1", usageRow.queueKey)
        assertEquals(listOf(UploadQueueEvidence(UploadQueueTable.USAGE.name, usageRow.queueKey, 7, 12, queuedBy)),
            db.uploadQueueEvidenceDao().get(UploadQueueTable.USAGE.name, listOf(usageRow.queueKey)))
        assertEquals(listOf(UploadQueueEvidence(UploadQueueTable.BATTERY.name, "battery-out", 7, 12, queuedBy)),
            db.uploadQueueEvidenceDao().get(UploadQueueTable.BATTERY.name, listOf("battery-out")))

        db.recordDecisionDelivery(owner, 7, 12)
        val sent = mutableListOf<UUID>()
        withStudyApi(onCall = { args ->
            val headers = args[2] as Map<*, *>
            assertEquals("7", headers[CollectionUploadEvidence.SETTINGS_VERSION_HEADER])
            assertEquals("12", headers[CollectionUploadEvidence.DECISION_SEQ_HEADER])
            sent += decodedUploadBody<ChronicleData>(args[3]!!).map { (it as ChronicleUsageEvent).clientEventId!! }
        }) { method ->
            check(method == "uploadAndroidUsageEventData")
            UploadReceipt(sent.toSet(), emptySet(), settingsVersion = 7)
        }.use {
            repeat(2) { assertEquals(0, onPersistenceWorker { UploadWorkerDelegate(context, db).execute() }) }
        }
        assertEquals(listOf(usage.clientEventId), sent)
    }

    /**
     * U2: a usage event at a pause edge whose two recorded clock frames disagree about the pause is held, through the
     * same owner, and released once a check-in's windows no longer overlap either of its possible times.
     */
    @Test fun aPauseEdgeUsageEventIsHeldThenReleasedWhenTheWindowsNoLongerOverlapIt() {
        val pauseStart = now - 4 * minute
        val original = pauseStart - minute
        val raw = original + 2 * minute
        val elapsed = SystemClock.elapsedRealtime()
        boot(8)
        ServerClock(context.getSharedPreferences("server_clock", android.content.Context.MODE_PRIVATE), { raw }, { elapsed }, { 8 })
            .measure(Instant.ofEpochMilli(original), elapsed, elapsed)
        val edgeEvent = event(raw).copy(clientEventId = UUID.randomUUID())
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(listOf(edgeEvent))))
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))

        checkIn(listOf(CaptureWindow(utc(pauseStart), utc(now + minute))))
        assertEquals(emptyList<ExtractedUsageEvent>(), queuedUsage())
        assertEquals(listOf(edgeEvent), held(UploadQueueTable.USAGE).map { JsonSerializer.deserializeQueueEntry(it.rawData).single() })

        checkIn(listOf(CaptureWindow(utc(pauseStart + 2 * minute), utc(now + minute))))
        assertEquals(listOf(edgeEvent), queuedUsage())
        assertEquals(emptyList<Any>(), held(UploadQueueTable.USAGE))
    }

    private fun columns(row: SensorSampleEntry) = JSONObject().apply {
        put("id", row.id); put("sensorType", row.sensorType); put("timestamp", row.timestamp); put("timezone", row.timezone)
        put("x", row.x!!.toDouble()); put("y", row.y!!.toDouble()); put("z", row.z!!.toDouble()); put("w", JSONObject.NULL)
        put("accuracy", row.accuracy!!.toLong()); put("valuesJson", JSONObject.NULL)
        put("serverCaptureStartMillis", JSONObject.NULL); put("serverCaptureEndMillis", JSONObject.NULL)
        put("captureClockEpoch", JSONObject.NULL)
    }.toString().toByteArray()

    private fun hold(table: UploadQueueTable, sourceId: String, bytes: ByteArray, queuedBy: Long?) =
        quarantineMalformedSample(db, owner, table, sourceId, bytes,
            metadata = MalformedSampleQuarantine(reason = AMBIGUOUS_CAPTURE_CLOCK, settingsVersion = 7), onInserted = { archiveId ->
            db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence(UploadQueueTable.QUARANTINE.name, archiveId, 7, 12, queuedBy)))
        })
}
