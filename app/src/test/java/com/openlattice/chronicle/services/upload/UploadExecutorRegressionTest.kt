package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.storage.nextDecisionSeq
import com.openlattice.chronicle.collection.upload.CombinedUploadOutcome
import com.openlattice.chronicle.collection.upload.runCombinedUploadCore
import com.openlattice.chronicle.collection.state.CollectionHardStop
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.DECISION_SEQ_KEY
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.device.ExpansionUploadWorkerDelegate
import com.openlattice.chronicle.collection.device.toAndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.eraseSharedQueueModule
import com.openlattice.chronicle.constants.ANDROID_SYSTEM_PACKAGE
import com.openlattice.chronicle.constants.INTERACTION_BATTERY_CHARGING
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.storage.BatterySampleEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.ConnectivityStateSampleEntry
import com.openlattice.chronicle.storage.QUEUE_CAPTURE_VERSION_KEY
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.time.OffsetDateTime
import java.util.UUID
import okhttp3.RequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.openlattice.chronicle.utils.Utils
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
abstract class UsageUploadFixture {

    protected val context: Context = ApplicationProvider.getApplicationContext()
    protected lateinit var db: ChronicleDb
    protected lateinit var server: UploadServerEntity
    protected val posts = mutableListOf<List<ChronicleUsageEvent>>()
    protected val usagePosts get() = posts.map { it.size }
    protected val bodyBytes = mutableListOf<Long>()
    protected val usageVersions = mutableListOf<Int?>()
    protected val failures = mutableListOf<Exception>()

    @Before fun setUp() {
        EnrollmentTestStores.prefs = context.getSharedPreferences("executor-test", Context.MODE_PRIVATE)
        EncryptedPrefsHelper.getEncryptedPrefs(context).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, ChronicleDb::class.java).allowMainThreadQueries()
            .addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        val id = db.uploadServerDao().insert(UploadServerEntity(
            name = "test", url = "https://localhost", studyId = "11111111-1111-1111-1111-111111111111",
            participantId = "p1", sourceRandomDeviceId = "d1", createdAt = "2026-09-01T00:00:00Z",
        ))
        server = db.uploadServerDao().getById(id)!!
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(AndroidCollectionSource.UPLOAD_DIAGNOSTICS.id,
            true, ParticipantDecision.ACCEPTED.name, 0, false, 1))
        applyUsagePolicy(1)
        db.recordDecisionDelivery(server, 1, db.nextDecisionSeq())
    }

    @After fun tearDown() {
        db.close()
        EnrollmentTestStores.prefs = null
    }

    protected fun ids(rows: List<ChronicleUsageEvent>) = rows.mapTo(linkedSetOf()) { checkNotNull(it.clientEventId) }

    protected fun accepted(rows: List<ChronicleUsageEvent>) = UploadReceipt(ids(rows), emptySet(), checkNotNull(usageVersions.last()))

    /** The server's answer to each POST; it may throw to model a transport or HTTP failure. */
    protected fun executor(respond: (List<ChronicleUsageEvent>) -> UploadReceipt = ::accepted) = UploadExecutor(context, db, studyApiFor = {
        Proxy.newProxyInstance(ChronicleStudyApi::class.java.classLoader, arrayOf(ChronicleStudyApi::class.java)) { _, method, args ->
            check(method.name == "uploadAndroidUsageEventData") { "unexpected call ${method.name}" }
            val rows = decodedUploadBody<ChronicleData>(args[3]).filterIsInstance<ChronicleUsageEvent>()
            posts += rows
            bodyBytes += (args[3] as RequestBody).contentLength()
            usageVersions += (args[2] as Map<*, *>)[CollectionUploadEvidence.SETTINGS_VERSION_HEADER]?.toString()?.toInt()
            respond(rows)
        } as ChronicleStudyApi
    })

    /** One upload run against the current enrollment row; 1 means the run failed and kept its rows. */
    protected fun UploadExecutor.run(stopped: () -> Boolean = { false }) =
        uploadForServer(db.uploadServerDao().getById(server.id)!!, stopped) { failures += it }

    protected fun queued() = db.queueEntryData().getNextEntries(Int.MAX_VALUE)
        .flatMap { JsonSerializer.deserializeQueueEntry(it.data) }.filterIsInstance<ExtractedUsageEvent>()

    protected fun count(sql: String) = db.openHelper.readableDatabase.query(sql).use { it.moveToFirst(); it.getInt(0) }

    protected fun httpError(status: Int, body: String = "refused"): Nothing =
        throw retrofit2.HttpException(retrofit2.Response.error<Any>(status, body.toResponseBody()))

    /** The server's answer to a defect in a row; any other 400 is about the request. */
    protected val rowRejectedBody = """{"code":"${UploadLimits.UPLOAD_ROW_REJECTED_CODE}","message":"refused"}"""

    /** Row [id] holds one distinct current-format event. */
    protected fun validEntry(id: Long, activityClass: String? = null) = QueueEntry(1_000L + id, id, JsonSerializer.serializeQueueEntry(listOf(
        ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"),
            appPackageName = "a.b.c", interactionType = "Activity Resumed",
            timestamp = OffsetDateTime.parse("2026-09-24T10:00:00Z").plusNanos((id - 1) * 1_000_000L), timezone = "UTC",
            user = "u", applicationLabel = "abc",
            activityClass = activityClass, clientEventId = UUID(0, id),
            usageIdentityVersion = 2, uncertainReread = false,
        ),
    )))

    protected fun applyUsagePolicy(version: Int, enabled: Boolean = true) {
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(AndroidCollectionSource.USAGE_EVENTS.id,
            enabled, ParticipantDecision.ACCEPTED.name, 0, false, version))
    }

    protected fun overrideCaptureVersion(version: Int) {
        db.lifecycleStateDao().upsert(LifecycleStateEntity(QUEUE_CAPTURE_VERSION_KEY, version.toString(), 0))
    }

    protected fun disableUsageEvents(): ExtractedUsageEvent {
        val usage = JsonSerializer.deserializeQueueEntry(validEntry(1).data).single() as ExtractedUsageEvent
        db.collectionModuleStateDao().upsertAll(listOf(
            CollectionModuleStateEntity(AndroidCollectionSource.USAGE_EVENTS.id, false, ParticipantDecision.ACCEPTED.name, 0,
                false, 2),
            CollectionModuleStateEntity(AndroidCollectionSource.DEVICE_LIFECYCLE.id, true, ParticipantDecision.ACCEPTED.name, 0, false, 2)))
        return usage
    }

    protected fun lifecycleEvent(usage: ExtractedUsageEvent) = usage.copy(
        appPackageName = ANDROID_SYSTEM_PACKAGE,
        eventType = fromInteractionType(INTERACTION_BATTERY_CHARGING),
        interactionType = INTERACTION_BATTERY_CHARGING, user = "", clientEventId = UUID.randomUUID())

    protected fun assertRejectedRowIsIsolated(status: Int, refuse: (Int) -> Nothing = { httpError(it, rowRejectedBody) }) {
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        var rejectedSingleton = false
        executor { rows ->
            if (rows.size > 1 || !rejectedSingleton) {
                if (rows.size == 1) rejectedSingleton = true
                refuse(status)
            }
            accepted(rows)
        }.run()
        assertEquals(listOf(2, 1, 1), usagePosts)
        val quarantined = JsonSerializer.deserializeQueueEntry(db.localDataQuarantineDao().forSource("dataQueue").single().rawData)
        assertEquals(ids(posts[1]), quarantined.mapTo(linkedSetOf()) { (it as ExtractedUsageEvent).clientEventId })
        assertEquals(status, db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId,
            server.sourceRandomDeviceId, "${server.id}:${server.createdAt}").single().httpStatus)
        assertEquals(0, db.queueEntryData().getSize())
    }


}

class UploadExecutorRegressionTest : UsageUploadFixture() {
    @Test fun currentReceiptSurvivesFailureAndRetryAlongsideAnUnsupportedQueueItem() {
        applyUsagePolicy(1)
        val current = JsonSerializer.deserializeQueueEntry(validEntry(1).data).single() as ExtractedUsageEvent
        val unsupported = current.copy(clientEventId = null, usageIdentityVersion = null, uncertainReread = null)
        db.queueEntryData().insertEntries(buildUsageQueueEntries(listOf(unsupported, current), 1_001L) { 1L })

        assertEquals(1, executor { throw IOException("lost receipt") }.run())
        assertEquals(listOf(unsupported, current), queued())
        assertEquals(0, executor().run())
        assertEquals(listOf(current.clientEventId, current.clientEventId), posts.flatten().map { it.clientEventId })
        assertEquals(listOf(false, false), posts.flatten().map { it.uncertainReread })
        assertEquals(listOf(unsupported), queued())
    }

    /**
     * Shared Device Use answers are their own queue (contract 19 Dec): usage rows carry no label, so declining
     * Shared Device Use erases nothing from the usage queue and every waiting row still uploads once.
     */
    @Test fun decliningIdentificationLeavesTheUsageQueueAndUploadsEachWaitingEventOnce() {
        applyUsagePolicy(1)
        val queue = db.queueEntryData()
        fun event(id: Long) = JsonSerializer.deserializeQueueEntry(validEntry(id).data).single() as ExtractedUsageEvent
        fun enqueuePoll(at: Long, event: ExtractedUsageEvent) =
            queue.insertEntries(buildUsageQueueEntries(listOf(event), at) { at })

        val first = event(1)
        enqueuePoll(1_001, first)
        enqueuePoll(1_002, first) // A second poll replayed the same UsageStats history.
        assertEquals(0, executor().run())
        assertEquals(listOf(1), usagePosts)

        val waiting = event(2)
        enqueuePoll(1_003, waiting)
        enqueuePoll(1_004, waiting)
        val expectedId = queued().first { it.timestamp == waiting.timestamp }.clientEventId
        db.runInTransaction { eraseSharedQueueModule(db, AndroidCollectionSource.USER_IDENTIFICATION) }

        assertEquals(0, count("SELECT coalesce(sum(count), 0) FROM upload_diagnostics WHERE issueCode = 'MODULE_POLICY_ERASED'"))
        assertEquals(0, executor().run())
        assertEquals(0, executor().run())
        val sentAfterDecline = posts.drop(1).flatten().single()
        assertEquals(expectedId, sentAfterDecline.clientEventId)
        assertEquals(0, queue.getSize())
    }

    @Test fun anUpgradeDrainsOtherRowsWithoutPostingAnEarlierRestoredDiscard() {
        applyUsagePolicy(7)
        db.recordDecisionDelivery(server, 7, 12)
        db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "12", 0))
        val rejected = validEntry(1)
        val sample = (JsonSerializer.deserializeQueueEntry(rejected.data).single() as ExtractedUsageEvent)
            .copy(clientEventId = UUID.randomUUID())
        val raw = JsonSerializer.serializeQueueEntry(listOf(sample))
        quarantineMalformedSample(db, server, UploadQueueTable.USAGE,
            "${rejected.writeTimestamp}:${rejected.id}:${sample.clientEventId}", raw,
            metadata = MalformedSampleQuarantine(reason = SERVER_DISCARDED_CAPTURE, settingsVersion = 7))
        val held = db.localDataQuarantineDao().forSource("dataQueue").single()
        db.queueEntryData().insertEntries(listOf(QueueEntry(rejected.writeTimestamp, rejected.id, raw), validEntry(2)))

        assertEquals(0, executor().run())

        assertEquals(1, posts.flatten().size)
        Assert.assertFalse(sample.clientEventId in ids(posts.flatten()))
        assertEquals(0, queued().size)
        Assert.assertArrayEquals(raw, db.localDataQuarantineDao().byId(held.id)!!.rawData)
    }

    @Test fun onlyAnExplicitDeliveryForTheRightRevisionAndSequenceAuthorizesACapture() {
        db.queueEntryData().insertEntries((1L..3L).map { validEntry(it) })
        db.uploadQueueEvidenceDao().put(listOf(
            UploadQueueEvidence("USAGE", "1001:1", 2, 4),
            UploadQueueEvidence("USAGE", "1002:2", 2, 5),
            UploadQueueEvidence("USAGE", "1003:3", 3, 5),
        ))
        db.recordDecisionDelivery(server, 2, 5)
        assertEquals(0, executor().run())
        assertEquals(setOf(UUID(0, 2)), ids(posts.single()))
        assertEquals(listOf(UUID(0, 1), UUID(0, 3)), queued().map { it.clientEventId })
        Assert.assertFalse(db.decisionDelivered(server.copy(url = "https://other"), 2, 5))
        db.recordDecisionDelivery(server, 2, 4)
        assertEquals(0, executor().run())
        assertEquals(setOf(UUID(0, 1)), ids(posts.last()))
        assertEquals(listOf(UUID(0, 3)), queued().map { it.clientEventId })
    }

    @Test fun incompleteEvidenceStaysInPlaceAcrossNewConsentAndDoesNotBlockLaterRows() {
        db.queueEntryData().insertEntries((1L..4L).map { validEntry(it) })
        db.uploadQueueEvidenceDao().put(listOf(
            UploadQueueEvidence("USAGE", "1001:1", 7, null),
            UploadQueueEvidence("USAGE", "1002:2", null, 12),
        ))
        db.openHelper.writableDatabase.execSQL("DELETE FROM upload_queue_evidence WHERE rowId='1003:3'")
        overrideCaptureVersion(8)
        db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "13", 0))
        assertEquals(0, executor().run())
        assertEquals(0, executor().run())
        assertEquals(setOf(UUID(0, 4)), ids(posts.single()))
        assertEquals((1L..3L).map { UUID(0, it) }, queued().map { it.clientEventId })
        assertEquals(0, count("SELECT count(*) FROM local_data_quarantine"))
    }

    @Test fun version86ReceiptArchiveStillHoldsItsExactRecordWithoutDecisionEvidence() {
        applyUsagePolicy(7)
        val original = JsonSerializer.deserializeQueueEntry(validEntry(1).data).single() as ExtractedUsageEvent
        val sample = original.copy(clientEventId = UUID.randomUUID())
        val raw = JsonSerializer.serializeQueueEntry(listOf(sample))
        // Version 86 archived this row key, event ID and revision, then deleted the originating queue evidence.
        quarantineMalformedSample(db, server, UploadQueueTable.USAGE, "1001:1:${sample.clientEventId}", raw,
            metadata = MalformedSampleQuarantine(reason = SERVER_DISCARDED_CAPTURE, settingsVersion = 7))
        val held = db.localDataQuarantineDao().forSource("dataQueue").single()
        overrideCaptureVersion(8)
        db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "12", 0))
        assertEquals(0, executor().run())
        assertEquals(emptyList<List<ChronicleUsageEvent>>(), posts)
        assertEquals(emptyList<ExtractedUsageEvent>(), queued())
        Assert.assertArrayEquals(raw, db.localDataQuarantineDao().byId(held.id)!!.rawData)
    }

    @Test fun refusedCaptureRetainsOriginalAuthorizationAndIdentityAfterNewSettings() {
        applyUsagePolicy(7)
        db.recordDecisionDelivery(server, 7, 12)
        db.lifecycleStateDao().upsert(LifecycleStateEntity(
            DECISION_SEQ_KEY, "12", 0))
        db.queueEntryData().insertEntry(validEntry(1))
        val refused = executor { rows -> UploadReceipt(emptySet(), ids(rows), 7) }
        assertEquals(0, refused.run())
        val held = db.localDataQuarantineDao().forSource("dataQueue").single()
        val evidence = db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)).single()
        assertEquals(7, evidence.settingsVersion)
        assertEquals(12L, evidence.decisionSeq)
        val raw = JsonSerializer.deserializeQueueEntry(held.rawData).single() as ExtractedUsageEvent
        overrideCaptureVersion(8)
        assertEquals(0, executor().run())
        assertEquals(listOf(7), usageVersions)
        assertEquals(raw.clientEventId, posts.flatten().single().clientEventId)
        assertEquals(0, queued().size)
        Assert.assertArrayEquals(held.rawData, db.localDataQuarantineDao().byId(held.id)!!.rawData)
        assertEquals(listOf(evidence), db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(held.id)))
    }

    @Test fun typedRefusalsRetainExactPayloadAndEvidenceOutsideTheQueue() {
        val raw = "2026-09-24T10:00:00.000Z"
        val captured = OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        val sensor = SensorSampleEntry(UUID.randomUUID().toString(), "light", raw, "America/Santiago", 1f, 2f, 3f, null, 0)
        val battery = BatterySampleEntry(UUID.randomUUID().toString(), raw, "America/Santiago", 37, "DISCHARGING",
            "UNPLUGGED", 291, 3812, "GOOD")
        fun hold(type: UploadQueueTable, id: String, bytes: ByteArray) {
            quarantineMalformedSample(db, server, type, id, bytes,
                metadata = MalformedSampleQuarantine(reason = SERVER_DISCARDED_CAPTURE), onInserted = { archive ->
                    db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("QUARANTINE", archive, 7, 12, captured - 1_000)))
                })
        }
        hold(UploadQueueTable.SENSOR, "bad-sensor", "{".toByteArray())
        hold(UploadQueueTable.SENSOR, sensor.id, serializeMalformedRow(sensor))
        hold(UploadQueueTable.BATTERY, battery.id, serializeMalformedRow(battery))
        assertEquals(emptyList<SensorSampleEntry>(), db.sensorSampleDao().getByIds(listOf(sensor.id)))
        assertEquals(emptyList<BatterySampleEntry>(), db.batterySampleDao().getByIds(listOf(battery.id)))
        val archive = db.localDataQuarantineDao()
        val heldSensor = archive.forSource(UploadQueueTable.SENSOR.tableName).single { it.sourceId.endsWith(sensor.id) }
        val heldBattery = archive.forSource(UploadQueueTable.BATTERY.tableName).single()
        Assert.assertArrayEquals(serializeMalformedRow(sensor), heldSensor.rawData)
        Assert.assertArrayEquals(serializeMalformedRow(battery), heldBattery.rawData)
        val evidence = db.uploadQueueEvidenceDao().get("QUARANTINE", listOf(heldSensor.id, heldBattery.id))
        assertEquals(listOf(12L, 12L), evidence.map { it.decisionSeq })
        assertEquals(listOf(captured - 1_000, captured - 1_000), evidence.map { it.queuedByServerMillis })
    }

    @Test fun aHardStopErasesAnEarlierDiscardAndItsCaptureEvidence() {
        db.queueEntryData().insertEntry(validEntry(1))
        assertEquals(0, executor { rows -> UploadReceipt(emptySet(), ids(rows), 1) }.run())
        val held = db.localDataQuarantineDao().forSource("dataQueue").single()
        CollectionHardStop.clearQueues(db, ResearchErasureFence(context))
        assertEquals(0, db.localDataQuarantineDao().count("dataQueue"))
        assertEquals(emptyList<UploadQueueEvidence>(), db.uploadQueueEvidenceDao().get("QUARANTINE", listOf(held.id)))
        assertEquals(0, queued().size)
    }

    @Test fun interleavedCaptureVersionsUploadEveryRowUnderItsOwnVersion() {
        val queue = db.queueEntryData()
        applyUsagePolicy(1)
        queue.insertEntry(validEntry(1))
        applyUsagePolicy(2)
        db.bindAppliedSettings(server, 1, 2)
        queue.insertEntry(validEntry(2))
        overrideCaptureVersion(1)
        queue.insertEntry(validEntry(3))

        assertEquals(0, executor().run())

        assertEquals(listOf(1, 1, 1), usagePosts)
        assertEquals(listOf(1, 2, 1), usageVersions)
        assertEquals(0, queue.getSize())
    }

    @Test fun captureCutoffReceiptKeepsRefusedEventAndReportsItOnce() {
        applyUsagePolicy(1)
        val cutoff = OffsetDateTime.parse("2026-09-24T10:01:00Z")
        val before = JsonSerializer.deserializeQueueEntry(validEntry(1).data).filterIsInstance<ExtractedUsageEvent>().single()
        val queue = db.queueEntryData()
        queue.insertEntry(QueueEntry(1_001L, 1L, JsonSerializer.serializeQueueEntry(listOf(before,
            before.copy(timestamp = cutoff.plusSeconds(1), clientEventId = UUID.randomUUID())))))
        for (id in 2L..11L) queue.insertEntry(validEntry(id))
        val stored = mutableListOf<ChronicleUsageEvent>()
        var discarded = 0
        val uploader = executor { rows ->
            val (kept, late) = rows.partition { it.timestamp.isBefore(cutoff) }
            stored += kept
            discarded += late.size
            UploadReceipt(ids(kept), ids(late), 1)
        }
        assertEquals(0, uploader.run())
        assertEquals(11, stored.size)
        assertEquals(1, discarded)
        assertEquals(0, queue.getSize())
        uploader.run()
        assertEquals("No discarded capture is retried after the queue drains", 1, discarded)
        val held = db.localDataQuarantineDao().forSource("dataQueue").single()
        val event = JsonSerializer.deserializeQueueEntry(held.rawData).single() as ExtractedUsageEvent
        assertEquals(cutoff.plusSeconds(1).toInstant(), event.timestamp.toInstant())
        assertEquals("SERVER_DISCARDED_CAPTURE", held.reason)
        Assert.assertTrue(hasOriginalHeldAuthorization(db, held.id))
        val diagnostic = db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId,
            server.sourceRandomDeviceId, server.backupDestination).single()
        assertEquals("SERVER_REFUSED_CAPTURE", diagnostic.issueCode)
        assertEquals(1, diagnostic.count)
        // K2: the phone's delivered count is what the server stored, never the discarded capture.
        assertEquals(stored.size, db.uploadServerDao().getById(server.id)!!.usageUploadSuccessCount)
        assertEquals(stored.size, count("SELECT sum(usageEventsUploaded) FROM upload_stats"))
    }

    /** In-App Sections rows are their own queue (contract 19 Dec): erasing it leaves the App Usage row, which uploads no class. */
    @Test fun erasingInAppSectionsKeepsTheAppUsageRowAtItsHistoricalVersion() {
        val queue = db.queueEntryData()
        applyUsagePolicy(1)
        queue.insertEntry(validEntry(1, activityClass = "MainActivity"))
        applyUsagePolicy(2, enabled = false)

        db.runInTransaction { eraseSharedQueueModule(db, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS) }

        assertEquals(1, queued().size)
        executor().run()
        Assert.assertTrue(posts.flatten().all { it.serviceClass == null })
        assertEquals(listOf(1), usagePosts)
        assertEquals(listOf(1), usageVersions)
    }

    @Test fun malformedExpansionUsesItsPayloadFamilyWithoutAnEmptyUpload() {
        val dao = db.connectivityStateSampleDao()
        dao.insertAll(listOf(ConnectivityStateSampleEntry(
            "malformed", "not-a-date", "UTC", "SNAPSHOT", "WIFI", true, false, true,
        )))
        val failures = ExpansionUploadWorkerDelegate(context, db).uploadStream(
            servers = listOf(server),
            source = DedicatedUploadSource(
                table = UploadQueueTable.CONNECTIVITY_STATE,
                elementType = AndroidConnectivityStateEvent::class.java,
                getOldest = dao::getOldestForUpload,
                getByIds = dao::getByIds,
                idOf = { it.id },
                toDto = { it.toAndroidConnectivityStateEvent() },
                deleteByIds = dao::deleteByIds,
                plainUpload = { _, _, _, _ -> throw AssertionError("Malformed rows must not upload") },
            ),
        )
        assertEquals(0, failures)
        assertEquals(0, dao.count())
        assertEquals(1, db.localDataQuarantineDao().count(UploadQueueTable.CONNECTIVITY_STATE.tableName))
        val diagnostic = db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId,
            server.sourceRandomDeviceId, "${server.id}:${server.createdAt}").single()
        assertEquals(LocalUploadModuleFamily.CONNECTIVITY.name, diagnostic.moduleFamily)
        assertEquals(LocalOperationalIssue.SAMPLE_QUARANTINED.name, diagnostic.issueCode)
    }

    @Test fun unreadableRowMovesToQuarantineWithoutAnEmptyRequest() {
        db.queueEntryData().insertEntry(QueueEntry(2_000L, 7L, "not json".toByteArray()))

        assertEquals(0, executor().run())

        assertEquals(emptyList<Int>(), usagePosts)
        assertEquals(0, db.queueEntryData().getSize())
        assertEquals(1, count("SELECT count(*) FROM local_data_quarantine"))
    }

    @Test fun acknowledgmentAndUploadCountCommitTogether() {
        db.queueEntryData().insertEntry(validEntry(1))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_stats BEFORE UPDATE ON upload_stats BEGIN SELECT RAISE(ABORT, 'stats down'); END",
        )

        assertEquals(1, executor().run())

        assertEquals(listOf(1), usagePosts)
        assertEquals("server accepted, but the row must not go without the count", 1, db.queueEntryData().getSize())

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_stats")
        assertEquals(0, executor().run())

        assertEquals("the retry carries the same event identity", ids(posts[0]), ids(posts[1]))
        assertEquals(0, db.queueEntryData().getSize())
        assertEquals(1, count("SELECT sum(usageEventsUploaded) FROM upload_stats"))
    }

    @Test fun malformedItemDoesNotHideValidSibling() = malformedItemDoesNotHideValidSiblings(validFirst = false)

    @Test fun malformedMiddleItemDoesNotHideValidSiblings() = malformedItemDoesNotHideValidSiblings(validFirst = true)

    /** K6: malformed first and middle items are quarantined with a visible refusal; every valid sibling uploads. */
    private fun malformedItemDoesNotHideValidSiblings(validFirst: Boolean) {
        val valid = validEntry(1).data.toString(Charsets.UTF_8).removeSurrounding("[", "]")
        val second = validEntry(2).data.toString(Charsets.UTF_8).removeSurrounding("[", "]")
        val malformed = valid.replace(Regex("\"timestamp\":\"[^\"]+\""),
            "\"timestamp\":\"invalid-timestamp\"")
        check(malformed != valid)
        db.queueEntryData().insertEntry(QueueEntry(3_000L, 9L,
            (if (validFirst) "[$valid,$malformed,$second]" else "[$malformed,$valid]").toByteArray(Charsets.UTF_8)))

        assertEquals(0, executor().run())

        assertEquals(listOf(if (validFirst) 2 else 1), usagePosts)
        val quarantined = db.localDataQuarantineDao().forSource("dataQueue").single()
        assertEquals(JSONObject(malformed).toString(), JSONObject(quarantined.rawData.toString(Charsets.UTF_8)).toString())
        assertEquals(0, db.queueEntryData().getSize())
        val refusal = db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId,
            server.sourceRandomDeviceId, "${server.id}:${server.createdAt}").single()
        assertEquals(LocalOperationalIssue.SAMPLE_QUARANTINED.name, refusal.issueCode)
    }

    @Test fun largeBacklogStopsAfterTheRunCap() {
        db.queueEntryData().insertEntries((1L..(BATCH_SIZE.toLong() * (MAX_USAGE_BATCHES_PER_RUN + 1))).map(::validEntry))
        executor().run()
        assertEquals(MAX_USAGE_BATCHES_PER_RUN, usagePosts.size)
        assertEquals(BATCH_SIZE, db.queueEntryData().getSize())
    }
}

/** The upload loop's contract: a lost response, a partial receipt or a stop never loses or duplicates an event. */
class UploadQueueContractTest : UsageUploadFixture() {
    @Test fun missingReplayAcceptanceKeepsBothQueuesAndStillRunsTheSensorRoute() {
        val original = validEntry(1)
        val sql = db.openHelper.writableDatabase
        db.recordDecisionDelivery(server, 5, 7)
        val mark = BackupResponse("17:2", "00000001/000000FF", null, false)
        db.runInTransaction {
            val holds = BackupHolds(db, server)
            holds.observe(mark, true)
            holds.save(BackupRow("USAGE:${UUID(0, 1)}", "USAGE:1001:1", 0, listOf(AndroidCollectionSource.USAGE_EVENTS)),
                "2026-09-24T10:00:00Z", original.data, 5, 7, mark)
            holds.observe(mark.copy(lineage = "17:3", accepted = null), false)
        }
        db.queueEntryData().insertEntry(validEntry(2))
        var siblings = 0
        for (lostStatus in listOf(false, true)) {
            val uploader = executor { rows ->
                // Also cover status disappearing between the replay read and the receipt transaction.
                if (lostStatus) sql.execSQL("DELETE FROM backup_status")
                accepted(rows)
            }
            assertEquals(CombinedUploadOutcome.RETRY, runCombinedUploadCore(0, { uploader.run() }, { siblings++; 0 }))
            assertEquals(if (lostStatus) "Missing replacement acceptance" else "Missing backup acceptance mark",
                failures.last().message)
            assertEquals(setOf(UUID(0, 1)), ids(posts.last()))
            assertEquals(listOf(UUID(0, 2)), queued().map { it.clientEventId })
            assertEquals(1, count("SELECT count(*) FROM backup_copy WHERE lineage='17:2' AND accepted IS NOT NULL"))
            assertEquals(1, count("SELECT count(*) FROM backup_payload"))
            db.runInTransaction { assertEquals(0, db.releasePage(true)) }
        }
        assertEquals(2, siblings)
    }

    @Test fun replacementReplaysOriginalUsageEvidenceWithoutRewritingTheLiveQueueOrCountingTwice() {
        val entry = validEntry(1)
        val sql = db.openHelper.writableDatabase
        db.recordDecisionDelivery(server, 5, 7)
        val evidence = UploadQueueEvidence("USAGE", "1001:1", 5, 7, 1234, 1000, 1001, "original")
        db.queueEntryData().insertEntry(entry)
        db.uploadQueueEvidenceDao().put(listOf(evidence))
        val receipt = """{"acceptedIds":["${UUID(0, 1)}"],"discardedIds":[],"settingsVersion":5}"""
        MockWebServer().use { mock ->
            fun response(timeline: Int) = MockResponse().setBody(receipt).setHeader("X-Chronicle-System-ID", "17")
                .setHeader("X-Chronicle-Timeline", timeline).setHeader("X-Chronicle-Accepted-LSN", "1/FF")
            mock.enqueue(response(2))
            mock.enqueue(MockResponse().setBody(receipt))
            mock.enqueue(response(2)) // Delayed reply from the retired timeline.
            mock.enqueue(response(3))
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            val uploader = UploadExecutor(context, db) { api }
            assertEquals(0, uploader.run())
            assertEquals(0, db.queueEntryData().getSize())
            val original = mock.takeRequest()
            applyUsagePolicy(11)
            db.runInTransaction {
                BackupHolds(db, server).apply { observe(BackupResponse("17:3", null, null, false), false); settle() }
                assertEquals(0, db.releasePage(true))
            }
            fun page(epoch: String) = db.replayPage(server, UploadQueueTable.USAGE,
                QueueCaptureWindows(listOf(1100L..1200L),
                    Long.MIN_VALUE, 0, emptyList(), captureClockEpoch = epoch), 10)
            assertEquals(evidence, page("original").single().evidence)
            assertEquals(0, page("reboot").size)
            // A lost mark cannot turn the old copy into a pressure candidate.
            assertEquals(1, uploader.run())
            db.runInTransaction { assertEquals(0, db.releasePage(true)) }
            val retry = mock.takeRequest()
            var siblingRan = false
            assertEquals(CombinedUploadOutcome.RETRY, runCombinedUploadCore(0, { uploader.run() }, { siblingRan = true; 0 }))
            Assert.assertTrue(siblingRan)
            assertEquals(evidence, page("original").single().evidence)
            assertEquals(original.body, mock.takeRequest().body)
            assertEquals(0, uploader.run())
            val replay = mock.takeRequest()
            assertEquals(original.body, retry.body)
            assertEquals(original.body, replay.body)
            assertEquals("5", replay.getHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER))
            assertEquals("7", replay.getHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER))
            assertEquals(1, count("SELECT COUNT(*) FROM backup_copy WHERE lineage='17:3'"))
            assertEquals(0, page("original").size)
            assertEquals(1, count("SELECT sum(usageEventsUploaded) FROM upload_stats"))
            assertEquals(0, uploader.run())
            assertEquals(4, mock.requestCount)
            db.runInTransaction {
                BackupHolds(db, server).observe(BackupResponse("17:4", null, null, false), false)
            }
            mock.enqueue(response(4).setBody("""{"acceptedIds":[],"discardedIds":["${UUID(0, 1)}"],"settingsVersion":5}"""))
            assertEquals(0, uploader.run())
            assertEquals(1, count("SELECT count(*) FROM backup_copy WHERE accepted IS NULL"))
            assertEquals(1, count("SELECT count(*) FROM local_data_quarantine WHERE reason='SERVER_DISCARDED_CAPTURE'"))
            db.runInTransaction { assertEquals(0, db.releasePage(true)) }
            assertEquals(0, uploader.run())
            assertEquals(5, mock.requestCount)
        }
    }

    @Test fun replayedUsageEventHasOneHoldAndMissingMarksCannotDowngradeIt() {
        // App Usage required: its hold is required, and no replay or missing mark may make it optional.
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(AndroidCollectionSource.USAGE_EVENTS.id,
            true, ParticipantDecision.ACCEPTED.name, 0, true, 1))
        val entry = validEntry(1)
        db.queueEntryData().insertEntry(entry)
        val receipt = """{"acceptedIds":["${UUID(0, 1)}"],"discardedIds":[],"settingsVersion":1}"""
        MockWebServer().use { mock ->
            fun marked() = MockResponse().setBody(receipt).setHeader("X-Chronicle-System-ID", "17")
                .setHeader("X-Chronicle-Timeline", "2").setHeader("X-Chronicle-Accepted-LSN", "1/FF")
            mock.enqueue(marked())
            mock.enqueue(MockResponse().setBody(receipt))
            mock.enqueue(marked())
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            val uploader = UploadExecutor(context, db) { api }
            assertEquals(0, uploader.run())
            assertEquals(1, count("SELECT COUNT(*) FROM backup_payload"))
            db.queueEntryData().insertEntry(QueueEntry(entry.writeTimestamp, 2, entry.data))
            assertEquals(1, uploader.run())
            assertEquals(1, queued().size)
            assertEquals(0, uploader.run())
            assertEquals(0, queued().size)
            assertEquals(1, count("SELECT COUNT(*) FROM backup_payload"))
            assertEquals(1, count("SELECT required FROM backup_copy"))
        }
    }

    /**
     * Thirty days offline in Santiago (every 15-minute poll queued, across the September DST start), then
     * a reconnect that drains through the run cap with outages, lost responses and short receipts, the store reopened
     * from disk before every run. Every event reaches the server with its original instant, and the queue empties.
     */
    @Test fun aMonthOfflineDrainsThroughEveryFailureLosingAndChangingNothing() {
        fun openOnDisk() = Room.databaseBuilder(context, ChronicleDb::class.java, "month-backlog")
            .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        db.close()
        db = openOnDisk()
        applyUsagePolicy(1)
        server = db.uploadServerDao().getById(db.uploadServerDao().insert(server.copy(id = 0)))!!
        db.recordDecisionDelivery(server, 1, db.nextDecisionSeq())
        val zone = java.time.ZoneId.of("America/Santiago")
        val start = java.time.Instant.parse("2026-08-23T04:00:00Z")
        val generated = linkedMapOf<UUID, java.time.Instant>()
        var nextRow = 0L
        for (poll in 0 until POLLS_PER_DAY * BACKLOG_DAYS) {
            val events = (0 until EVENTS_PER_POLL).map { n ->
                val at = start.plusSeconds(poll * 900L + n * 60L)
                val id = UUID.randomUUID().also { generated[it] = at }
                ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"), appPackageName = "app.$n",
                    interactionType = "Activity Resumed", timestamp = at.atZone(zone).toOffsetDateTime(),
                    timezone = zone.id, user = "", applicationLabel = "App $n", clientEventId = id,
                    usageIdentityVersion = 2, uncertainReread = false)
            }
            db.queueEntryData().insertEntries(buildUsageQueueEntries(
                events, start.toEpochMilli() + poll) { nextRow++ })
        }
        assertEquals(POLLS_PER_DAY * BACKLOG_DAYS, db.queueEntryData().getSize())
        val stored = linkedMapOf<UUID, java.time.Instant>()
        var run = 0
        fun behaviour(rows: List<ChronicleUsageEvent>): UploadReceipt {
            if (run % 7 == 1) throw IOException("offline")
            val acceptedRows = if (run % 7 == 5) rows.take(rows.size / 2) else rows
            acceptedRows.forEach {
                val id = checkNotNull(it.clientEventId)
                assertEquals("every retry keeps the event instant", generated.getValue(id), it.timestamp.toInstant())
                stored.putIfAbsent(id, it.timestamp.toInstant())
            }
            if (run % 7 == 3) throw IOException("server committed, response lost")
            return accepted(acceptedRows)
        }

        while (db.queueEntryData().getSize() > 0) {
            check(++run < MAX_DRAIN_RUNS) { "backlog still holds ${db.queueEntryData().getSize()} rows after $run runs" }
            executor(::behaviour).run()
            db.close()
            db = openOnDisk()
        }

        assertEquals(generated, stored)
        Assert.assertTrue("one POST never exceeds a batch", posts.all { it.size <= BATCH_SIZE * EVENTS_PER_POLL })
        assertEquals(0, count("SELECT count(*) FROM local_data_quarantine"))
        assertEquals(0, count("SELECT count(*) FROM upload_queue_evidence"))
    }

    @Test fun responseLostAfterServerCommitResendsTheSameIdsAndTheServerStoresEachOnce() {
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        val stored = linkedSetOf<UUID>()
        var loseResponse = true
        val server = { rows: List<ChronicleUsageEvent> ->
            stored += ids(rows)
            if (loseResponse) { loseResponse = false; throw IOException("server committed, response lost") }
            accepted(rows)
        }

        assertEquals(1, executor(server).run())
        assertEquals("legacy rows get their IDs persisted before the first send", ids(posts[0]),
            queued().mapTo(linkedSetOf()) { it.clientEventId })
        // A new executor models the process restarting with only the database.
        assertEquals(0, executor(server).run())

        assertEquals(ids(posts[0]), ids(posts[1]))
        assertEquals(2, stored.size)
        assertEquals(0, db.queueEntryData().getSize())
        // K2: the lost first receipt counted nothing, so the delivered count equals the unique stored rows.
        assertEquals(stored.size, db.uploadServerDao().getById(this.server.id)!!.usageUploadSuccessCount)
    }

    /** The queue lives on disk: offline, a kill after the server committed, then a reboot lose and duplicate nothing. */
    @Test fun offlineThenKillMidUploadThenRebootResendsFromDiskAndTheServerStoresEachOnce() {
        fun openOnDisk() = Room.databaseBuilder(context, ChronicleDb::class.java, "kill-reboot-queue")
            .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        db.close()
        db = openOnDisk()
        server = db.uploadServerDao().getById(db.uploadServerDao().insert(server.copy(id = 0)))!!
        applyUsagePolicy(1)
        db.recordDecisionDelivery(server, 1, db.nextDecisionSeq())
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        val stored = linkedSetOf<UUID>()

        executor { throw IOException("offline") }.run()
        assertEquals(2, db.queueEntryData().getSize())
        executor { rows -> stored += ids(rows); throw IOException("killed after the server committed") }.run()
        db.close()
        db = openOnDisk()
        executor { rows -> stored += ids(rows); accepted(rows) }.run()

        assertEquals("every attempt sends the same event IDs", 1, posts.map(::ids).distinct().size)
        assertEquals(2, stored.size)
        assertEquals(0, db.queueEntryData().getSize())
    }

    @Test fun shortOrMalformedReceiptDeletesNothing() {
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        val receipts = listOf<(List<ChronicleUsageEvent>) -> UploadReceipt>(
            { UploadReceipt(setOf(ids(it).first()), emptySet(), 1) },
            { UploadReceipt(ids(it), ids(it), 1) },
            { UploadReceipt(setOf(UUID.randomUUID()), emptySet(), 1) },
            { UploadReceipt(emptySet(), emptySet(), 1) },
        )
        for (receipt in receipts) {
            assertEquals(1, executor(receipt).run())
            assertEquals(2, db.queueEntryData().getSize())
        }
        assertEquals(receipts.size, failures.size)
    }

    @Test fun backlogDrainsInOneRunUntilEmptyOrStopped() {
        db.queueEntryData().insertEntries((1L..BATCH_SIZE * 3L).map(::validEntry))
        assertEquals(0, executor().run())
        assertEquals(listOf(BATCH_SIZE, BATCH_SIZE, BATCH_SIZE), usagePosts)
        assertEquals(0, db.queueEntryData().getSize())

        db.queueEntryData().insertEntries((101L..100L + BATCH_SIZE * 3L).map(::validEntry))
        posts.clear()
        assertEquals(0, executor().run(stopped = { posts.isNotEmpty() }))
        assertEquals(listOf(BATCH_SIZE), usagePosts)
        assertEquals(BATCH_SIZE * 2, db.queueEntryData().getSize())
    }
}

class UploadDisabledModuleFlushTest : UsageUploadFixture() {
    @Test fun aStudyDisabledUsageModuleFlushesWithItsLifecycleSibling() {
        db.bindAppliedSettings(server, 1, 2)
        val usage = disableUsageEvents()
        val lifecycle = lifecycleEvent(usage)
        db.queueEntryData().insertEntry(QueueEntry(1_001, 1, JsonSerializer.serializeQueueEntry(listOf(usage, lifecycle))))

        assertEquals(0, executor().run())

        assertEquals(listOf(2), usagePosts)
        assertEquals(0, db.queueEntryData().getSize())
    }
}

class UploadRejectionRegressionTest : UsageUploadFixture() {
    @Test fun laterUnavailableCaptureCannotStarveRecoveryOfAnEarlierDecision() {
        MockWebServer().use { mock ->
            server = server.copy(url = mock.url("/").toString().trimEnd('/'), apiKey = "test-only")
            db.uploadServerDao().update(server)
            val api = Utils.createRetrofitAdapter(server.url).create(ChronicleStudyApi::class.java)
            val uploader = UploadExecutor(context, db) { api }
            for (sequence in 2L..3L) {
                db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, sequence.toString(), 0))
                db.recordDecisionDelivery(server, 1, sequence, "v1." + "A".repeat(40))
                db.queueEntryData().insertEntry(validEntry(sequence))
            }
            val problem = """{"status":400,"type":"${UploadLimits.DECISION_UNKNOWN_TYPE}"}"""
            mock.enqueue(MockResponse().setResponseCode(400).setBody(problem))
            mock.enqueue(MockResponse().setResponseCode(503))
            assertEquals(1, uploader.run())
            assertEquals("2", mock.takeRequest().getHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER))
            assertEquals("3", mock.takeRequest().getHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER))
            Assert.assertTrue(db.decisionHeld(server, 1, 2))

            mock.enqueue(MockResponse().setBody(
                """{"msg":"Restored collection acknowledgment ${UUID.randomUUID()}","settingsVersion":1,"decisionSeq":2}"""))
            mock.enqueue(MockResponse().setResponseCode(503))
            assertEquals(1, uploader.run())
            val proof = mock.takeRequest()
            assertEquals("restore-v1", proof.getHeader("X-Chronicle-Decision-Receipt"))
            assertEquals(2L, JSONObject(proof.body.readUtf8()).getLong("decisionSeq"))
            assertEquals("3", mock.takeRequest().getHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER))
            Assert.assertTrue(db.decisionHeld(server, 1, 2))
            assertEquals(2, db.queueEntryData().getSize())
        }
    }

    @Test fun restorePresentsOnlyTheOriginalDecisionAndNeverReleasesTheCapture() {
        MockWebServer().use { mock ->
            server = server.copy(url = mock.url("/").toString().trimEnd('/'), apiKey = "test-only")
            db.uploadServerDao().update(server)
            val sequence = Long.MAX_VALUE
            val receipt = "v1." + "A".repeat(40)
            db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, sequence.toString(), 0))
            db.recordDecisionDelivery(server, 1, sequence, receipt)
            db.bindAppliedSettings(server, 1, 3)
            overrideCaptureVersion(3)
            db.queueEntryData().insertEntry(validEntry(1))
            db.holdUnknownDecision(server, 3, sequence)
            val api = Utils.createRetrofitAdapter(server.url).create(ChronicleStudyApi::class.java)
            val executor = UploadExecutor(context, db) { check(it.url == server.url); api }
            fun drain() = assertEquals(0, executor.uploadForServer(server, { false }) { throw it })
            mock.enqueue(MockResponse().setResponseCode(403))
            var refresh = false
            db.restoreHeldDecisions(server, api, { false }) { refresh = true }
            Assert.assertTrue(refresh && db.decisionHeld(server, 3, sequence))
            mock.takeRequest()
            val reply = """{"msg":"Restored collection acknowledgment ${UUID.randomUUID()}","settingsVersion":1,"decisionSeq":$sequence}"""
            val responses = listOf(503 to "{}", 400 to "{}", 201 to reply, 200 to "{}",
                200 to reply.replace(sequence.toString(), "2"), 200 to reply.replace("Version\":1", "Version\":3"),
                200 to reply.replace(sequence.toString(), "\"$sequence\""), 200 to (reply.dropLast(1) + ""","receipt":"$receipt"}"""),
                200 to reply)
            for ((code, response) in responses) {
                mock.enqueue(MockResponse().setResponseCode(code).setBody(response))
                drain()
                val request = checkNotNull(mock.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("POST", request.method)
                assertEquals("/chronicle/v4/study/${server.studyId}/participant/p1/android/collection-ack", request.path)
                Assert.assertTrue(request.getHeader("X-Api-Key") == server.apiKey)
                assertEquals("d1", request.getHeader("X-Chronicle-Random-Device-Id"))
                assertEquals("restore-v1", request.getHeader("X-Chronicle-Decision-Receipt"))
                assertEquals("application/json", request.getHeader("Content-Type")?.substringBefore(';'))
                val body = JSONObject(request.body.readUtf8())
                assertEquals(3, body.length())
                assertEquals(1, body.getInt("settingsVersion"))
                assertEquals(sequence, body.getLong("decisionSeq"))
                Assert.assertTrue(body.getString("receipt") == receipt)
                Assert.assertTrue(db.decisionHeld(server, 3, sequence))
                assertEquals(1, db.queueEntryData().getSize())
            }
            mock.enqueue(MockResponse().setResponseCode(500))
            drain()
            assertEquals(2 + responses.size, mock.requestCount)
            Assert.assertTrue(db.heldDecisionReceipt(server, 3, sequence)?.receipt == receipt)
        }
    }

    @Test fun onlyFreshProofBoundAuthorizationPermitsAnOrdinaryRetry() {
        MockWebServer().use { mock ->
            server = server.copy(url = mock.url("/").toString().trimEnd('/'), apiKey = "test-only")
            db.uploadServerDao().update(server)
            val api = Utils.createRetrofitAdapter(server.url).create(ChronicleStudyApi::class.java)
            val receipt = "v1." + "A".repeat(40)
            val hash = "6cdcfea4b64fd1f0b7a58cd2f49aa6e805311cda83d44df011eee8d08df5013d"
            db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "2", 0))
            db.recordDecisionDelivery(server, 1, 2, receipt)
            db.bindAppliedSettings(server, 1, 3)
            overrideCaptureVersion(3)
            db.queueEntryData().insertEntry(validEntry(1))
            db.holdUnknownDecision(server, 3, 2)
            db.holdUnknownDecision(server, 1, 9)
            val reply = """{"msg":"Restored collection acknowledgment ${UUID.randomUUID()}",""" +
                """"settingsVersion":1,"decisionSeq":2,"retryReceiptSha256":"$hash"}"""
            fun attempt(body: String = reply, afterReply: () -> Boolean = { false }) {
                val prior = mock.requestCount
                mock.enqueue(MockResponse().setBody(body))
                db.restoreHeldDecisions(server, api, { mock.requestCount > prior && afterReply() }) { error("unexpected refusal") }
                assertEquals(prior + 1, mock.requestCount)
                Assert.assertTrue(db.decisionHeld(server, 1, 9))
                Assert.assertTrue(db.decisionReceipt(server, 1, 2) == receipt)
                assertEquals(1, db.queueEntryData().getSize())
            }
            for (invalid in listOf(reply.replace(hash, hash.uppercase()), reply.replace(hash, "0".repeat(64)),
                    reply.replace("\"$hash\"", "null"), reply.dropLast(1) + ""","retryReceiptSha256":"$hash"}""")) {
                attempt(invalid)
                Assert.assertTrue(db.decisionHeld(server, 3, 2))
            }
            attempt { true }
            Assert.assertTrue(db.decisionHeld(server, 3, 2))
            attempt { db.holdUnknownDecision(server, 3, 2); false }
            Assert.assertTrue(db.decisionHeld(server, 3, 2))
            attempt()
            Assert.assertFalse(db.decisionHeld(server, 3, 2))
            val problem = """{"status":400,"type":"${UploadLimits.DECISION_UNKNOWN_TYPE}"}"""
            assertEquals(0, executor { httpError(400, problem) }.run())
            Assert.assertTrue(db.heldDecisionReceipt(server, 3, 2)?.receipt == receipt)
            attempt()
            assertEquals(1, executor().run())
            assertEquals(listOf(1, 1), usagePosts)
            assertEquals(1, db.queueEntryData().getSize())
        }
    }

    @Test fun presentedProofCanLaterAuthorizeRetryButMissingMarksKeepTheCopyAcrossRestart() {
        val file = "restored-${UUID.randomUUID()}.db"
        fun reopen() {
            db.close()
            db = Room.databaseBuilder(context, ChronicleDb::class.java, file)
                .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        }
        try {
            MockWebServer().use { mock ->
                reopen()
                server = server.copy(url = mock.url("/").toString().trimEnd('/'), apiKey = "test-only")
                db.uploadServerDao().insert(server)
                applyUsagePolicy(1)
                val api = Utils.createRetrofitAdapter(server.url).create(ChronicleStudyApi::class.java)
                fun upload() = UploadExecutor(context, db) { api }.run()
                db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "2", 0))
                db.recordDecisionDelivery(server, 1, 2, "v1." + "A".repeat(40))
                db.queueEntryData().insertEntry(validEntry(1))
                db.holdUnknownDecision(server, 1, 2)
                assertEquals(0, count("SELECT count(*) FROM backup_status"))
                val restored = """{"msg":"Restored collection acknowledgment ${UUID.randomUUID()}","settingsVersion":1,"decisionSeq":2}"""
                val hash = "6cdcfea4b64fd1f0b7a58cd2f49aa6e805311cda83d44df011eee8d08df5013d"
                val receipt = """{"acceptedIds":["${UUID(0, 1)}"],"discardedIds":[],"settingsVersion":1}"""
                mock.enqueue(MockResponse().setBody(restored))
                assertEquals(0, upload())
                assertEquals(1, mock.requestCount)
                Assert.assertTrue(db.decisionHeld(server, 1, 2))
                reopen()
                mock.enqueue(MockResponse().setBody(restored.dropLast(1) + ""","retryReceiptSha256":"$hash"}"""))
                mock.enqueue(MockResponse().setBody(receipt))
                assertEquals(1, upload())
                assertEquals(3, mock.requestCount)
                Assert.assertFalse(db.decisionHeld(server, 1, 2))
                assertEquals(1, db.queueEntryData().getSize())
                reopen()
                mock.enqueue(MockResponse().setBody(receipt))
                assertEquals(1, upload())
                assertEquals(1, db.queueEntryData().getSize())
                mock.enqueue(MockResponse().setBody(receipt).setHeader("X-Chronicle-System-ID", "17")
                    .setHeader("X-Chronicle-Timeline", "2").setHeader("X-Chronicle-Accepted-LSN", "1/FF"))
                assertEquals(0, upload())
                assertEquals(5, mock.requestCount)
                assertEquals(0, db.queueEntryData().getSize())
                assertEquals(1, count("SELECT count(*) FROM backup_payload"))
                db.runInTransaction {
                    val holds = BackupHolds(db, server)
                    holds.observe(BackupResponse("17:2", null, "00000001/000000FF", false), false)
                    holds.settle()
                    assertEquals(1, count("SELECT count(*) FROM backup_payload"))
                    holds.observe(BackupResponse("17:2", null, "00000001/00000100", false), false)
                    holds.settle()
                    assertEquals(0, count("SELECT count(*) FROM backup_payload"))
                }
            }
        } finally {
            db.close()
            context.deleteDatabase(file)
        }
    }

    @Test fun heldCaptureLinksOnlyTheAcknowledgedRevisionAfterSettingsChanges() {
        db.recordDecisionDelivery(server, 1, 1, "original")
        db.bindAppliedSettings(server, 1, 2)
        db.bindAppliedSettings(server, 2, 3)
        db.recordDecisionDelivery(server, 3, 1, "wrong revision")
        db.recordDecisionDelivery(server, 1, 2, "later")
        db.holdUnknownDecision(server, 3, 1)
        db.holdUnknownDecision(server, 1, 1)
        Assert.assertTrue(db.heldDecisionReceipt(server, 3, 1)?.receipt == "original")
        Assert.assertTrue(db.heldDecisionReceipt(server, 1, 1) == null)
        Assert.assertTrue(db.heldDecisionReceipt(server, 1, 2) == null)
        Assert.assertTrue(db.decisionHeld(server, 1, 1))
        Assert.assertFalse(db.decisionHeld(server, 1, 2))
    }

    @Test fun changingTheDestinationCannotTransferAHeldReceipt() {
        db.recordDecisionDelivery(server, 1, 1, "original")
        db.holdUnknownDecision(server, 1, 1)
        val other = server.copy(url = "https://other")
        db.uploadServerDao().update(other)
        db.recordDecisionDelivery(other, 1, 1, "replacement")
        Assert.assertTrue(db.heldDecisionReceipt(server, 1, 1) == null)
        Assert.assertTrue(db.heldDecisionReceipt(other, 1, 1) == null)
        Assert.assertTrue(db.decisionHeld(other, 1, 1))
    }

    @Test fun missingReceiptKeepsTheHoldWithoutBorrowingAnotherRevisionOrSequence() {
        db.recordDecisionDelivery(server, 2, 1, "wrong revision")
        db.recordDecisionDelivery(server, 1, 2, "later")
        db.holdUnknownDecision(server, 1, 1)
        Assert.assertTrue(db.decisionHeld(server, 1, 1))
        Assert.assertTrue(db.heldDecisionReceipt(server, 1, 1) == null)
        db.recordDecisionDelivery(server, 1, 1, "late")
        db.holdUnknownDecision(server, 1, 1)
        Assert.assertTrue(db.heldDecisionReceipt(server, 1, 1) == null)
        Assert.assertTrue(db.decisionHeld(server, 1, 1))
    }

    private fun assertOriginalDecisionHeld(token: String) {
        Assert.assertTrue(db.heldDecisionReceipt(server, 5, 7)?.receipt == token)
        Assert.assertTrue(db.heldDecisionReceipt(server.copy(url = "https://other"), 5, 7) == null)
        Assert.assertTrue(db.heldDecisionReceipt(server, 5, 8) == null)
        Assert.assertTrue(db.decisionHeld(server, 5, 7))
        Assert.assertFalse(db.decisionHeld(server.copy(createdAt = "other"), 5, 7))
        db.holdUnknownDecision(server, 5, 7)
        assertEquals(3, count("SELECT sum(count) FROM upload_diagnostics WHERE issueCode='ORIGINAL_AUTHORIZATION_MISSING'"))
        db.recordDecisionDelivery(server, 5, 7)
        Assert.assertTrue(db.heldDecisionReceipt(server, 5, 7)?.receipt == token)
    }

    @Test fun unknownDecisionSurvivesRestartAndOnlyBlocksItsOriginalSequence() {
        val file = "decision-${UUID.randomUUID()}.db"
        fun reopen() {
            db.close()
            db = Room.databaseBuilder(context, ChronicleDb::class.java, file)
                .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        }
        try {
            reopen()
            db.uploadServerDao().insert(server)
            overrideCaptureVersion(5)
            db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(AndroidCollectionSource.UPLOAD_DIAGNOSTICS.id,
                true, ParticipantDecision.ACCEPTED.name, 0, false, 5))
            val token = "v1." + "A".repeat(3 * 1024 * 1024)
            db.runInTransaction { db.recordDecisionDelivery(server, 5, 7, token) }
            db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "7", 0))
            val originals = listOf(validEntry(1), validEntry(2)).flatMap { JsonSerializer.deserializeQueueEntry(it.data) }
            db.queueEntryData().insertEntry(QueueEntry(1001, 1, JsonSerializer.serializeQueueEntry(originals)))
            val dao = db.connectivityStateSampleDao()
            val sample = ConnectivityStateSampleEntry(
                "held", "2026-01-01T00:00:00Z", "UTC", "SNAPSHOT", "WIFI", true, false, true)
            dao.insertAll(listOf(sample))
            val problem = """{"status":400,"type":"${UploadLimits.DECISION_UNKNOWN_TYPE}"}"""
            assertEquals(0, executor { httpError(400, problem) }.run())
            assertEquals(listOf(2), usagePosts)
            assertEquals(mapOf("ORIGINAL_AUTHORIZATION_MISSING" to 3), heldCaptureCounts(db, server))
            assertEquals(0, count("SELECT count(*) FROM local_data_quarantine"))
            reopen()
            assertOriginalDecisionHeld(token)
            db.queueEntryData().insertEntry(validEntry(5))
            db.bindAppliedSettings(server, 5, 6)
            overrideCaptureVersion(6)
            db.queueEntryData().insertEntry(validEntry(6))
            assertEquals(0, executor().run())
            assertEquals(listOf(2), usagePosts)
            assertEquals(mapOf("ORIGINAL_AUTHORIZATION_MISSING" to 5), heldCaptureCounts(db, server))
            overrideCaptureVersion(5)
            db.recordDecisionDelivery(server, 5, 8)
            db.lifecycleStateDao().upsert(LifecycleStateEntity(DECISION_SEQ_KEY, "8", 0))
            db.queueEntryData().insertEntry(validEntry(3))
            db.connectivityStateSampleDao().insertAll(listOf(sample.copy(id = "later", timestamp = "2026-01-02T00:00:00Z")))
            assertEquals("later", db.connectivityStateSampleDao().getOldestForUpload(1).single().id)
            db.bindAppliedSettings(server, 5, 6)
            overrideCaptureVersion(6)
            db.queueEntryData().insertEntry(validEntry(4))
            assertEquals(0, executor().run())
            assertEquals(0, executor().run())
            assertEquals(listOf(5, 5, 6), usageVersions)
            assertEquals(listOf(UUID(0, 1), UUID(0, 2), UUID(0, 5), UUID(0, 6)), queued().map { it.clientEventId })
            db.uploadServerDao().delete(server.id)
            assertEquals(0, count("SELECT count(*) FROM lifecycle_state WHERE key GLOB 'decision-receipt:*'"))
            Assert.assertFalse(db.decisionDelivered(server, 5, 8))
            Assert.assertFalse(db.decisionHeld(server, 5, 7))
        } finally {
            db.close()
            context.deleteDatabase(file)
        }
    }

    @Test fun invalid400BatchQuarantinesOnlyTheRejectedRow() = assertRejectedRowIsIsolated(HttpURLConnection.HTTP_BAD_REQUEST)

    @Test fun aRowRejectedThroughTheCallAdapterIsIsolated() = assertRejectedRowIsIsolated(HttpURLConnection.HTTP_BAD_REQUEST) {
        throw ChronicleCallException("POST", "upload", rowRejectedBody, it)
    }

    @Test fun aRequestLevel400QuarantinesNothingAndKeepsTheRows() {
        db.queueEntryData().insertEntries(listOf(validEntry(1), validEntry(2)))
        // An older server refusing a zone id it does not know, or contract drift: no row-level code.
        for (body in listOf("refused", """{"code":"VALIDATION_FAILED","message":"refused"}""")) {
            failures.clear()
            assertEquals(1, executor { httpError(HttpURLConnection.HTTP_BAD_REQUEST, body) }.run())
            assertEquals(400, uploadHttpStatus(failures.single()))
        }
        assertEquals(listOf(2, 2), usagePosts)
        assertEquals(2, db.queueEntryData().getSize())
        assertEquals(0, db.localDataQuarantineDao().forSource("dataQueue").size)
    }

    /**
     * A 413 splits one queue row of four events; the server accepts the first half and the connection resets on the
     * second. Only the accepted events leave the row and the counters; the unsent siblings keep their IDs and the row
     * its capture evidence, and the retry sends exactly those siblings.
     */
    @Test fun splitSuccessThenFailureSettlesOnlyAccountedItems() {
        applyUsagePolicy(3)
        db.recordDecisionDelivery(server, 3, db.nextDecisionSeq())
        val one = JsonSerializer.deserializeQueueEntry(validEntry(1).data).single() as ExtractedUsageEvent
        val four = (0L..3L).map { one.copy(appPackageName = "app$it", clientEventId = UUID.randomUUID(),
            timestamp = one.timestamp.plusSeconds(it)) }
        db.queueEntryData().insertEntry(QueueEntry(1_001L, 1L, JsonSerializer.serializeQueueEntry(four)))
        val firstHalf = four.take(2).mapTo(linkedSetOf()) { it.clientEventId!! }
        val secondHalf = four.drop(2).mapTo(linkedSetOf()) { it.clientEventId!! }

        assertEquals(1, executor { rows ->
            when {
                rows.size > 2 -> httpError(HttpURLConnection.HTTP_ENTITY_TOO_LARGE)
                ids(rows) == firstHalf -> accepted(rows)
                else -> throw IOException("connection reset")
            }
        }.run())

        assertEquals(listOf(4, 2, 2), usagePosts)
        assertEquals("the unsent siblings stay queued with their IDs", secondHalf,
            queued().mapTo(linkedSetOf()) { it.clientEventId })
        assertEquals("only the accepted half is counted", 2, count("SELECT coalesce(sum(usageEventsUploaded), 0) FROM upload_stats"))
        assertEquals("the remaining row keeps its capture evidence", 3,
            count("SELECT settingsVersion FROM upload_queue_evidence WHERE payloadType = 'USAGE'"))
        assertEquals(0, db.localDataQuarantineDao().forSource("dataQueue").size)

        posts.clear()
        assertEquals(0, executor().run())
        assertEquals("the retry sends exactly the siblings", listOf(secondHalf), posts.map(::ids))
        assertEquals(0, db.queueEntryData().getSize())
        assertEquals(4, count("SELECT sum(usageEventsUploaded) FROM upload_stats"))
    }

    /** The same split, with the acknowledgment transaction failing: nothing settles and every event is resent. */
    @Test fun splitWhoseAcknowledgmentFailsKeepsEveryEvent() {
        val one = JsonSerializer.deserializeQueueEntry(validEntry(1).data).single() as ExtractedUsageEvent
        val four = (0L..3L).map { one.copy(appPackageName = "app$it", clientEventId = UUID.randomUUID()) }
        db.queueEntryData().insertEntry(QueueEntry(1_001L, 1L, JsonSerializer.serializeQueueEntry(four)))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_stats BEFORE UPDATE ON upload_stats BEGIN SELECT RAISE(ABORT, 'stats down'); END")
        val all = four.mapTo(linkedSetOf()) { it.clientEventId!! }

        assertEquals(1, executor { rows -> if (rows.size > 2) httpError(HttpURLConnection.HTTP_ENTITY_TOO_LARGE) else accepted(rows) }.run())
        assertEquals(all, queued().mapTo(linkedSetOf()) { it.clientEventId })

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_stats")
        posts.clear()
        assertEquals(0, executor().run())
        assertEquals(all, posts.flatMap(::ids).toSet())
        assertEquals(0, db.queueEntryData().getSize())
    }

    @Test fun oversizedBatchIsSplitUntilItFitsWithoutBlockingLaterRows() {
        db.queueEntryData().insertEntries((1L..4L).map(::validEntry))
        executor { rows -> if (rows.size > 1) httpError(HttpURLConnection.HTTP_ENTITY_TOO_LARGE) else accepted(rows) }.run()
        assertEquals(listOf(4, 2, 1, 1, 2, 1, 1), usagePosts)
        assertEquals(0, db.queueEntryData().getSize())
    }
}

private const val BACKLOG_DAYS = 30
private const val POLLS_PER_DAY = 96
private const val EVENTS_PER_POLL = 8

/** 2,880 queued polls drain 50 per run; four runs in seven succeed, so about 101 runs empty the queue. */
private const val MAX_DRAIN_RUNS = 150
