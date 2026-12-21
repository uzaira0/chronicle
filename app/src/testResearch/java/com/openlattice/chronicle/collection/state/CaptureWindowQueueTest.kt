package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.mapUsageSamplesForUpload
import com.openlattice.chronicle.collection.usage.SystemUsageEventPoller
import com.openlattice.chronicle.collection.lifecycle.LifecycleEventMapper
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.time.HistoricalClockFrame
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.hardware.Sensor
import android.hardware.SensorManager
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.audit.auditWorkerParameters
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.services.sync.ChronicleSyncWorker
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.sensors.AndroidSensorGateway
import com.openlattice.chronicle.collection.sensors.SensorGateway
import com.openlattice.chronicle.collection.sink.SensorSampleSink
import com.openlattice.chronicle.collection.usage.DaoUsagePollCheckpointStore
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.enrollment.EnrollmentMonitoringWorker
import com.openlattice.chronicle.services.sensors.sensorCaptureEvidence
import com.openlattice.chronicle.services.usage.UsageIdentityState
import com.openlattice.chronicle.services.usage.UsageIdentityWindow
import com.openlattice.chronicle.services.usage.UsageOccurrenceIdentity
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.time.UsageClockFrameTracker
import android.os.SystemClock
import android.provider.Settings
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Random
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.SensorBuilder
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowUsageStatsManager

/**
 * Two clocks: the server publishes its capture windows on its clock, the phone stamps rows on its own. A queued row
 * is dropped exactly when the moment it was captured lies inside a window.
 */
class CaptureWindowQueueTest : ResearchErasureTestFixture() {
    private val minute = TimeUnit.MINUTES.toMillis(1)
    private val santiago = ZoneId.of("America/Santiago")

    /** The phone's wall clock is the server's plus [skew]; the measurement poll is instantaneous. */
    private fun measure(skew: Long) {
        val elapsed = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(System.currentTimeMillis() - skew), elapsed, elapsed)
    }

    /** A phone stamp written in Santiago local time, as the collectors write it. */
    private fun stamp(phoneMillis: Long) = OffsetDateTime.ofInstant(Instant.ofEpochMilli(phoneMillis), santiago)

    private fun sensor(id: String, phoneMillis: Long) = SensorSampleEntry(id, AndroidSensorType.accelerometer.name,
        stamp(phoneMillis).toString(), santiago.id, 1f, 2f, 3f, null, 0)

    private fun usage(id: String, phoneMillis: Long) = event(phoneMillis).copy(applicationLabel = id, timestamp = stamp(phoneMillis))

    private fun queuedSensors() = db.sensorSampleDao().getOldest(1_000).map { it.id }.toSet()

    private fun queuedUsage() = db.queueEntryData().getEntriesAfter(Long.MIN_VALUE, Long.MIN_VALUE, 1_000)
        .flatMap { JsonSerializer.deserializeQueueEntry(it.data) }.filterIsInstance<ExtractedUsageEvent>()
        .map { it.applicationLabel }.toSet()

    private fun apply(windows: List<CaptureWindow>) = onPersistenceWorker {
        ResearchPersistenceGate.applyCaptureWindows(context, owner, fence.settingsGeneration(), windows, null)
    }

    /** The phone runs 20 s ahead; a row captured 10 s before the pause uploads, one 10 s after it does not. */
    @Test fun aRowTenSecondsBeforeThePauseUploadsUnderTwentySecondsOfSkew() {
        val skew = 20_000L
        measure(skew)
        val serverPause = System.currentTimeMillis() - skew - 5 * minute
        db.sensorSampleDao().insertAll(listOf(sensor("before", serverPause - 10_000 + skew), sensor("after", serverPause + 10_000 + skew)))
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(listOf(
            usage("before", serverPause - 10_000 + skew), usage("after", serverPause + 10_000 + skew)))))
        apply(listOf(CaptureWindow(utc(serverPause))))
        assertEquals(setOf("before"), queuedSensors())
        assertEquals(setOf("before"), queuedUsage())
    }

    @Test fun aLateClosedPauseForgetsOverlappingAndUndatableReceiptEvidence() {
        val skew = 20_000L
        val boot = 7
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, boot)
        measure(skew)
        val frame = UsageClockFrameTracker.of(context).observe()
        val pause = System.currentTimeMillis() - 5 * minute
        fun receipt(start: Long, end: Long, digest: String, observedBoot: Int = boot) =
            UsageIdentityWindow(start, end, frame.epoch, frame.shift, observedBoot, digest,
                emptyList(), emptyList(), false)
        val windows = listOf(receipt(pause - 2 * minute, pause - minute, "before"),
            receipt(pause - minute, pause + minute, "overlap"), receipt(pause + 2 * minute, pause + 3 * minute, "after"),
            receipt(pause - 4 * minute, pause - 3 * minute, "undatable", boot - 1))
        val generation = fence.generation(AndroidCollectionSource.USAGE_EVENTS)
        val identity = UsageOccurrenceIdentity.forOwner(db.lifecycleStateDao(), owner, generation)
        identity.write(UsageIdentityState(pause + 3 * minute, windows))

        apply(listOf(CaptureWindow(utc(pause - skew), utc(pause + minute - skew))))

        val retained = checkNotNull(identity.read())
        assertEquals(pause + 3 * minute, retained.polledThrough)
        assertEquals(listOf("before", "after"), retained.windows.map { it.digest })
        identity.write(retained.copy(windows = listOf(retained.windows.first().copy(includesActivityClass = true),
            retained.windows.last())))
        onPersistenceWorker { eraseModuleAuxiliaryState(context, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS) }
        assertEquals(retained.copy(windows = listOf(retained.windows.last())), identity.read())
    }

    @Test fun aValidQueuedRecordBeforeARealPauseSurvivesAClockCorrection() {
        verifyCorrection(legacy = false)
    }

    @Test fun aLegacyRowWithTwoPossibleClockFramesIsHeldAndNeverSubmitted() {
        verifyCorrection(legacy = true)
    }

    @Test fun aHardStopKeepsTheBytesOfASensorRowWithTwoPossibleCaptureTimes() {
        val raw = System.currentTimeMillis()
        val stop = raw - minute
        db.sensorSampleDao().insertAll(listOf(sensor("disputed-stop", raw)))
        val old = HistoricalClockFrame(Long.MIN_VALUE..raw, -2 * minute)

        dropQueuedCapturesInside(db, QueueCaptureWindows(emptyList(), stop, 0, listOf(old)))

        assertEquals(emptySet<String>(), queuedSensors())
        assertEquals(AMBIGUOUS_CAPTURE_CLOCK, db.localDataQuarantineDao().forSource(UploadQueueTable.SENSOR.tableName).single().reason)
    }

    @Test fun aSensorWriteAfterOfflineRestartRetainsClockDisputedBytesUnderTheRealSinkGate() {
        val bootCount = android.provider.Settings.Global.BOOT_COUNT
        android.provider.Settings.Global.putInt(context.contentResolver, bootCount, 4)
        measure(0)
        val stopped = System.currentTimeMillis() - 10 * minute
        assertTrue(onPersistenceWorker {
            ResearchPersistenceGate.applyCaptureWindows(context, owner, fence.settingsGeneration(), emptyList(), HardStop(1, utc(stopped)))
        })
        android.provider.Settings.Global.putInt(context.contentResolver, bootCount, 5)
        val sample = sensor("after-offline-restart", stopped - minute)
        val sink = SensorSampleSink(db.sensorSampleDao(), ResearchPersistenceGate.guard(context))
        assertTrue(onPersistenceWorker { sink.write(listOf(sample)) } is ModuleResult.Ok)

        assertEquals(emptySet<String>(), queuedSensors())
        val held = db.localDataQuarantineDao().forSource(UploadQueueTable.SENSOR.tableName).single()
        assertEquals(AMBIGUOUS_CAPTURE_CLOCK, held.reason)
        assertEquals(sample.id, org.json.JSONObject(String(held.rawData)).getString("id"))
    }

    @Test fun nativeCaptureBoundsSurviveBufferingAndProveASensorSampleWasAfterTheHardStop() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 8)
        measure(0)
        val clock = ServerClock.of(context)
        val runtime = runtime()
        val elapsedNanos = SystemClock.elapsedRealtimeNanos()
        val observed = checkNotNull(clock.sensorCaptureEvidence(elapsedNanos))
        val manager = context.getSystemService(SensorManager::class.java)
        val accelerometer = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build()
        shadowOf(manager).addSensor(accelerometer)
        val gateway = AndroidSensorGateway(context, object : SensorGateway.SampleListener {
            override fun onSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int, timestamp: OffsetDateTime) =
                error("Continuous delivery must carry elapsed time")
            override fun onTrigger(sensorType: AndroidSensorType, values: FloatArray, timestamp: OffsetDateTime) =
                error("Unexpected trigger delivery")
            override fun onCapturedSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int?, timestamp: OffsetDateTime,
                                          origin: CollectionPersistenceGuard, elapsedNanos: Long) {
                runtime.recordSample(sensorType, values, accuracy, timestamp, origin, clock.sensorCaptureEvidence(elapsedNanos))
            }
        }, captureAdmission = { ResearchPersistenceGate.captureObservation(context, AndroidCollectionSource.forSensor(it)) })
        try {
            assertTrue(gateway.registerContinuousSensor(AndroidSensorType.accelerometer, 200_000, 0))
            val event = SensorEventBuilder.newBuilder(accelerometer, floatArrayOf(1f, 2f, 3f)).setTimestamp(elapsedNanos).build()
            shadowOf(manager).sendSensorEventToListeners(event)
            assertEquals(1, runtime.bufferedCount)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(2))
            val later = SystemClock.elapsedRealtime()
            val serverNow = observed.serverTimes.first + (later - TimeUnit.NANOSECONDS.toMillis(elapsedNanos))
            clock.measure(Instant.ofEpochMilli(serverNow), later, later)
            assertTrue(onPersistenceWorker { runtime.flushBuffer() } is ModuleResult.Ok)
        } finally {
            gateway.unregisterAll()
        }
        val stored = db.sensorSampleDao().getOldest(1).single()
        assertEquals(observed.serverTimes.first, stored.serverCaptureStartMillis)
        assertEquals(observed.serverTimes.last, stored.serverCaptureEndMillis)
        assertEquals(observed.clockEpoch, stored.captureClockEpoch)
        val raw = OffsetDateTime.parse(stored.timestamp).toInstant().toEpochMilli()
        val old = HistoricalClockFrame(Long.MIN_VALUE..raw, -5 * minute)
        val window = QueueCaptureWindows(emptyList(), observed.serverTimes.first - minute, 0, listOf(old),
            captureClockEpoch = clock.captureClockEpochNow())

        dropQueuedCapturesInside(db, window)

        assertEquals(setOf(stored.id), queuedSensors())
    }

    private fun verifyCorrection(legacy: Boolean) {
        val now = System.currentTimeMillis()
        val pause = now - 4 * minute
        val original = pause - minute
        val raw = original + 2 * minute
        val elapsed = SystemClock.elapsedRealtime()
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 8)
        val oldClock = ServerClock(context.getSharedPreferences("server_clock", android.content.Context.MODE_PRIVATE),
            { raw }, { elapsed }, { 8 })
        oldClock.measure(Instant.ofEpochMilli(original), elapsed, elapsed)
        val persist = {
            db.sensorSampleDao().insertAll(listOf(sensor("before", raw)))
            db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(listOf(usage("before", raw)))))
        }
        if (legacy) persist() else assertEquals(true, onPersistenceWorker {
            ResearchPersistenceGate.guard(context).persist(persist)
        })
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(5))
        val t = SystemClock.elapsedRealtime()
        val corrected = ServerClock(context.getSharedPreferences("server_clock", android.content.Context.MODE_PRIVATE),
            { now }, { t }, { 8 })
        corrected.measure(Instant.ofEpochMilli(now), t, t)
        // Use the actual current wall for reconciliation; JVM and Android wall clocks can advance differently in Robolectric.
        ServerClock.of(context).measure(Instant.ofEpochMilli(System.currentTimeMillis()), t, t)
        // Both frames place this different row within the pause. It must be erased even when another row is uncertain.
        val inside = pause + 3 * minute
        db.sensorSampleDao().insertAll(listOf(sensor("during", inside)))
        db.queueEntryData().insertEntry(QueueEntry(2, 2, JsonSerializer.serializeQueueEntry(listOf(usage("during", inside)))))
        apply(listOf(CaptureWindow(utc(pause), utc(now + minute))))
        assertEquals(if (legacy) 1 else 0, db.localDataQuarantineDao().count("sensor_samples"))
        assertEquals(if (legacy) 1 else 0, db.localDataQuarantineDao().count("dataQueue"))
        if (legacy) {
            assertEquals(emptySet<String>(), queuedSensors())
            assertEquals(emptySet<String>(), queuedUsage())
            val held = db.localDataQuarantineDao().forSource("sensor_samples").single()
            assertEquals("AMBIGUOUS_CAPTURE_CLOCK", held.reason)
            assertEquals("before", org.json.JSONObject(String(held.rawData)).getString("id"))
            val usageBytes = db.localDataQuarantineDao().forSource("dataQueue").single().rawData
            val event = JsonSerializer.deserializeQueueEntry(usageBytes).single() as ExtractedUsageEvent
            assertEquals(raw, event.timestamp.toInstant().toEpochMilli())
        } else {
            assertEquals(setOf("before"), queuedSensors())
            assertEquals(setOf("before"), queuedUsage())
            val queued = db.sensorSampleDao().getOldest(1).single()
            assertEquals(raw, OffsetDateTime.parse(queued.timestamp).toInstant().toEpochMilli())
            // A real withdrawal/re-enrollment retires all older captures even where the phone already held them before it.
            onPersistenceWorker {
                ResearchPersistenceGate.applyCaptureWindows(context, owner, fence.settingsGeneration(), emptyList(),
                    HardStop(1, utc(pause)))
            }
            assertEquals(emptySet<String>(), queuedSensors())
            assertEquals(emptySet<String>(), queuedUsage())
        }
    }

    @Test fun twoPassesPreserveBothLegacyEventsAfterTheirQueueIndexesChange() {
        val at = System.currentTimeMillis()
        val first = usage("first", at).copy(clientEventId = null, usageIdentityVersion = null, uncertainReread = null)
        val second = usage("second", at + 5 * minute).copy(clientEventId = null, usageIdentityVersion = null, uncertainReread = null)
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(listOf(first, second))))
        val frame = HistoricalClockFrame(Long.MIN_VALUE..Long.MAX_VALUE, -minute)
        for (stamp in listOf(at, at + 5 * minute)) {
            dropQueuedCapturesInside(db, QueueCaptureWindows(listOf(stamp..stamp), Long.MIN_VALUE, 0, listOf(frame)))
        }
        val archived = db.localDataQuarantineDao().forSource("dataQueue").map {
            JsonSerializer.deserializeQueueEntry(it.rawData).single() as ExtractedUsageEvent
        }
        assertEquals(setOf(first, second), archived.toSet())
        assertEquals(emptySet<String>(), queuedUsage())
    }

    @Test fun disputedCaptureRetainsTheExactIdsBytesAndOriginalAuthorization() {
        val at = System.currentTimeMillis()
        val original = usage("disputed", at).copy(clientEventId = java.util.UUID.randomUUID())
        val raw = JsonSerializer.serializeQueueEntry(listOf(original))
        val sensor = sensor("disputed", at)
        db.queueEntryData().insertEntry(QueueEntry(1, 1, raw))
        db.sensorSampleDao().insertAll(listOf(sensor))
        val usageCapture = UploadQueueEvidence(UploadQueueTable.USAGE.name, "1:1", 7, 12, at + minute)
        val sensorCapture = UploadQueueEvidence(UploadQueueTable.SENSOR.name, sensor.id, 8, 13, at + minute)
        db.uploadQueueEvidenceDao().put(listOf(usageCapture, sensorCapture))
        val frame = HistoricalClockFrame(Long.MIN_VALUE..Long.MAX_VALUE, -minute)
        dropQueuedCapturesInside(db, QueueCaptureWindows(listOf(at..at), Long.MIN_VALUE, 0, listOf(frame)))

        assertEquals(emptySet<String>(), queuedUsage())
        assertEquals(emptySet<String>(), queuedSensors())
        val archive = db.localDataQuarantineDao()
        val heldUsage = archive.forSource(UploadQueueTable.USAGE.tableName).single()
        val heldSensor = archive.forSource(UploadQueueTable.SENSOR.tableName).single()
        org.junit.Assert.assertArrayEquals(raw, heldUsage.rawData)
        assertEquals(sensor.id, org.json.JSONObject(String(heldSensor.rawData)).getString("id"))
        assertEquals(listOf(usageCapture.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = heldUsage.id)),
            db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(heldUsage.id)))
        assertEquals(listOf(sensorCapture.copy(payloadType = UploadQueueTable.QUARANTINE.name, rowId = heldSensor.id)),
            db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(heldSensor.id)))
    }

    // Platform history carries the device zone at read time, as upstream Chronicle always recorded it: preprocessing
    // reads a blank zone as UTC. Only a zone change between an event and its read stamps the newer zone.
    @Test fun platformHistoryTakesTheDeviceZoneAtReadTimeAndLiveEventsKeepTheirMeasuredZone() {
        val at = Instant.parse("2026-11-29T14:18:40.335Z").toEpochMilli()
        val oldZone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Santiago"))
            val live = LifecycleEventMapper.buildEvent(
                "synthetic", "Battery Charging", at)
            val os = shadowOf(context.getSystemService(UsageStatsManager::class.java))
            os.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage("example.app").setClass("Travel")
                .setTimeStamp(at).setEventType(UsageEvents.Event.ACTIVITY_RESUMED).build())
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Auckland"))
            val history = requireNotNull(SystemUsageEventPoller(context)
                .poll(at - 1, at + 1, java.util.TreeMap())).filterIsInstance<ExtractedUsageEvent>().single()
            val rows = mapUsageSamplesForUpload(listOf(history, live)).filterIsInstance<ChronicleUsageEvent>()
            assertEquals(listOf(at, at), rows.map { it.timestamp.toInstant().toEpochMilli() })
            assertEquals(listOf("Pacific/Auckland", "America/Santiago"), rows.map { it.timezone })
        } finally { java.util.TimeZone.setDefault(oldZone) }
    }

    /** Generated timelines: skews of seconds, minutes and hours either way, closed and open windows, rows anywhere. */
    @Test fun generatedTimelinesDropExactlyTheRowsCapturedInsideAWindow() {
        val random = Random(20261028)
        repeat(40) { run ->
            CollectionHardStop.clearQueues(db, ResearchErasureFence(context))
            context.getSharedPreferences("server_clock", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            val skew = listOf(1_000L, 60_000L, 3_600_000L)[random.nextInt(3)] * (random.nextInt(5) + 1) *
                (if (random.nextBoolean()) 1 else -1)
            measure(skew)
            val serverNow = System.currentTimeMillis() - skew
            val windows = (0 until random.nextInt(3) + 1).map {
                val start = serverNow - random.nextInt(6 * 60) * minute
                val end = start + (random.nextInt(90) + 1) * minute
                CaptureWindow(utc(start), utc(end).takeIf { end < serverNow && random.nextInt(4) > 0 })
            }
            fun inside(serverMillis: Long) = windows.any { window ->
                serverMillis >= window.start.toInstant().toEpochMilli() &&
                    (window.end == null || serverMillis < window.end!!.toInstant().toEpochMilli())
            }
            // Rows at least a second from every boundary: the measurement itself is good to a few milliseconds.
            val boundaries = windows.flatMap { listOfNotNull(it.start, it.end) }.map { it.toInstant().toEpochMilli() }
            val captured = generateSequence { serverNow - random.nextInt(7 * 60 * 60) * 1_000L }
                .filter { at -> boundaries.none { Math.abs(it - at) < 1_000 } }.take(30).toList()
            val ids = captured.indices.map { "row-$it" }
            db.sensorSampleDao().insertAll(captured.mapIndexed { i, at -> sensor(ids[i], at + skew) })
            captured.mapIndexed { i, at -> usage(ids[i], at + skew) }.chunked(4).forEach {
                db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(it)))
            }
            apply(windows)
            val expected = ids.filterIndexed { i, _ -> !inside(captured[i]) }.toSet()
            assertEquals("run $run skew $skew", expected, queuedSensors())
            assertEquals("run $run skew $skew", expected, queuedUsage())
        }
    }

    /**
     * The monitor learns of a completion it missed. The last usage poll reads up to the window start and keeps
     * the 10-second-before row (clock skew); what was captured inside the window, queued or not, never uploads.
     */
    @Test fun theLastUsagePollBeforeACompletionKeepsWhatCameBeforeIt() {
        val skew = 20_000L
        val phoneNow = System.currentTimeMillis()
        val scope = ResearchPersistenceGate.observationScope(context, AndroidCollectionSource.USAGE_EVENTS)!!
        DaoUsagePollCheckpointStore(db.usagePollCheckpointDao(), scope.key, scope.floorMillis)
            .commitPollTimestamp(phoneNow - 10 * minute)
        val phoneStop = phoneNow - 5 * minute
        val manager = shadowOf(context.getSystemService(UsageStatsManager::class.java))
        for ((activity, at) in listOf("unread-before" to phoneStop - 2 * minute, "unread-just-before" to phoneStop - 10_000,
            "unread-inside" to phoneStop + minute)) {
            // Each read row is its own app: an App Usage row is told apart by its label (the package, no label known).
            manager.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(activity).setClass(activity)
                .setTimeStamp(at).setEventType(UsageEvents.Event.ACTIVITY_RESUMED).build())
        }
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(listOf(
            usage("queued-before", phoneStop - 3 * minute), usage("queued-inside", phoneStop + 2 * minute)))))
        withStudyApi { method ->
            check(method == "getDeviceParticipationStatus") { method }
            polled(ParticipationStatus.COLLECTION_COMPLETED, listOf(CaptureWindow(utc(phoneStop - skew))),
                serverTime = System.currentTimeMillis() - skew)
        }.use { onPersistenceWorker { EnrollmentMonitoringWorker(context, auditWorkerParameters()).doWork() } }
        assertEquals(setOf("queued-before", "unread-before", "unread-just-before"), queuedUsage())
    }

    /**
     * The dashboard paused at server T and the phone never heard (its clock runs 3 min ahead). The sync worker fires
     * at T+7 min: the row captured after T never uploads; the row captured before it uploads or stays queued.
     */
    @Test fun theSyncWorkerAppliesAMissedPauseBeforeItUploads() {
        val skew = 3 * minute
        measure(skew)
        val serverPause = System.currentTimeMillis() - skew - 7 * minute
        db.queueEntryData().insertEntry(QueueEntry(1, 1, JsonSerializer.serializeQueueEntry(listOf(
            usage("before", serverPause - minute + skew), usage("after", serverPause + 5 * minute + skew)))))
        val sent = mutableSetOf<String>()
        EnrollmentTestStores.installApi(studyApi { method, args ->
            when (method) {
                "getDeviceParticipationStatus" -> polled(ParticipationStatus.PAUSED, listOf(CaptureWindow(utc(serverPause))),
                    serverTime = System.currentTimeMillis() - skew)
                "uploadAndroidUsageEventData" -> {
                    val call = checkNotNull(args)
                    val headers = call[2] as Map<*, *>
                    val revision = headers[CollectionUploadEvidence.SETTINGS_VERSION_HEADER] as String
                    val events = decodedUploadBody<ChronicleData>(call[3]).map { it as ChronicleUsageEvent }
                    events.forEach { sent += it.applicationLabel }
                    UploadReceipt(events.mapTo(linkedSetOf()) { it.clientEventId!! }, emptySet(), settingsVersion = revision.toInt())
                }
                else -> error(method)
            }
        }).use { onPersistenceWorker { ChronicleSyncWorker(context, auditWorkerParameters()).doWork() } }
        val queued = queuedUsage()
        assertEquals(setOf("before"), sent + queued)
        assertTrue("An acknowledged event must leave the queue", sent.intersect(queued).isEmpty())
    }
}
