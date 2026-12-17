package com.openlattice.chronicle.services.upload

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.WorkerWrapper
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.audit.citedRevision
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.enrollment.ENROLLMENT_REFRESH_WORK_NAME
import com.openlattice.chronicle.services.sync.CHRONICLE_SYNC_WORK_NAME
import com.openlattice.chronicle.services.sync.buildPeriodicChronicleSyncRequest
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.ui.awaitDashboardUi
import java.io.IOException
import java.io.UncheckedIOException
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [RestrictedApiShadow::class, EnrollmentTestStores.LifecycleModules::class])
class PeriodicSyncCadenceTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val accepted = mutableListOf<UUID>()
    private val attemptedSensors = mutableListOf<UUID>()
    private val attemptedUsage = mutableListOf<List<UUID>>()
    private val eventId = UUID.randomUUID()
    @Volatile private var now = System.currentTimeMillis()

    @Test fun requestLevelUsage400KeepsPeriodicSensorUploadsOnCadence() = runPeriodicSync()

    @Test fun requestLevelUsage400DoesNotSuppressSensor503Backoff() = runPeriodicSync(
        sensorFailure = ChronicleCallException("POST", "request", "", HttpURLConnection.HTTP_UNAVAILABLE),
    )

    @Test fun requestLevelUsage400DoesNotSuppressSensorTransportBackoff() = runPeriodicSync(
        sensorFailure = UncheckedIOException(IOException("Connection reset")),
    )

    @Test fun aUsageCaptureAuthorizationRefusalRetainsRowsAndRefreshesStatus() =
        runPeriodicSync(usageStatus = HttpURLConnection.HTTP_FORBIDDEN)

    private fun runPeriodicSync(usageStatus: Int = HttpURLConnection.HTTP_BAD_REQUEST, sensorFailure: Exception? = null) {
        // Drain the rule's first ForceStopRunnable before the replacement opens the same work database.
        val initialized = CountDownLatch(1)
        WorkManagerImpl.getInstance(context).workTaskExecutor.executeOnTaskThread { initialized.countDown() }
        assertTrue("Initial WorkManager startup did not complete", initialized.await(10, TimeUnit.SECONDS))
        val config = Configuration.Builder().setClock { now }.build()
        val work = workManagerRule.install(config) { app, cfg ->
            WorkManagerImpl(app, cfg) { _, _, _, _, _, _ -> emptyList() }
        }
        AuditStores.install(context, enrolled = true)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        val db = checkNotNull(EnrollmentTestStores.db)
        val previousTransport = RestrictedApiShadow.transport
        try {
            installUploadApis(usageStatus, sensorFailure)
            enqueueUsageEvent(db)
            val periodic = buildPeriodicChronicleSyncRequest()
            work.enqueueUniquePeriodicWork(CHRONICLE_SYNC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, periodic)
                .result.get(10, TimeUnit.SECONDS)
            val id = periodic.id.toString()
            val dao = work.workDatabase.workSpecDao()
            val backsOff = sensorFailure != null || usageStatus == HttpURLConnection.HTTP_FORBIDDEN
            repeat(if (backsOff) 1 else 2) {
                val previousUsageCalls = attemptedUsage.size
                val sensorId = UUID.randomUUID()
                db.sensorSampleDao().insertAll(listOf(SensorSampleEntry(sensorId.toString(), "accelerometer",
                    OffsetDateTime.now(ZoneOffset.UTC).toString(), "UTC", 1f, 2f, 3f, null, null)))
                val spec = onPersistenceWorker { checkNotNull(dao.getWorkSpec(id)) }
                val execution = WorkerWrapper.Builder(context, config, work.workTaskExecutor, work.processor,
                    work.workDatabase, spec, listOf()).build().launch()
                awaitDashboardUi(attempts = 1_000) { execution.isDone }
                execution.get(10, TimeUnit.SECONDS)
                assertUploadAttempts(db, previousUsageCalls, sensorId, sensorFailure == null)
                val next = work.getWorkInfoById(periodic.id).get(10, TimeUnit.SECONDS)
                if (backsOff) {
                    assertEquals(now + spec.backoffDelayDuration, next.nextScheduleTimeMillis)
                    assertEquals(1, next.runAttemptCount)
                } else {
                    assertEquals("Only the normal periodic interval should elapse", now + TimeUnit.MINUTES.toMillis(15),
                        next.nextScheduleTimeMillis)
                    assertEquals(0, next.runAttemptCount)
                }
                now = next.nextScheduleTimeMillis
            }
            if (usageStatus == HttpURLConnection.HTTP_FORBIDDEN) {
                val refresh = work.getWorkInfosForUniqueWork(ENROLLMENT_REFRESH_WORK_NAME).get(10, TimeUnit.SECONDS)
                assertEquals(1, refresh.count { !it.state.isFinished })
            }
        } finally {
            RestrictedApiShadow.transport = previousTransport
            EnrollmentTestStores.api = null
            ResearchPersistenceGate.resetAfterLocalStoreRecovery()
            db.close()
            EnrollmentTestStores.db = null
            EnrollmentTestStores.prefs = null
        }
    }

    private fun assertUploadAttempts(db: ChronicleDb, previousUsageCalls: Int, sensorId: UUID, sensorAccepted: Boolean) {
        assertEquals(sensorId, attemptedSensors.lastOrNull())
        assertEquals(1, attemptedUsage.drop(previousUsageCalls).flatten().count { it == eventId })
        val queued = db.queueEntryData().getNextEntries(Int.MAX_VALUE)
            .flatMap { JsonSerializer.deserializeQueueEntry(it.data) }.filterIsInstance<ExtractedUsageEvent>()
        assertEquals(1, queued.count { it.clientEventId == eventId })
        if (sensorAccepted) assertEquals(sensorId, accepted.lastOrNull())
        assertEquals(if (sensorAccepted) 0 else 1, db.sensorSampleDao().count())
    }

    private fun enqueueUsageEvent(db: ChronicleDb) {
        val event = ExtractedUsageEvent(
            "test.app", "Activity Resumed", 1, OffsetDateTime.now(ZoneOffset.UTC), "UTC", "", "Test app",
            clientEventId = eventId,
            usageIdentityVersion = ANDROID_USAGE_IDENTITY_VERSION,
            uncertainReread = false,
        )
        db.queueEntryData().insertEntry(QueueEntry(now, 1, JsonSerializer.serializeQueueEntry(listOf(event))))
    }

    private fun installUploadApis(usageStatus: Int, sensorFailure: Exception?) {
        val apiClass = RestrictedChronicleStudyApi::class.java
        val sensorApi = Proxy.newProxyInstance(apiClass.classLoader, arrayOf(apiClass)) { _, method, args ->
            check(method.name == "uploadAndroidSensorDataReceipt")
            val ids = decodedUploadBody<List<AndroidSensorSample>>(args!![3]).map { it.id }
            attemptedSensors += ids
            if (sensorFailure != null) throw sensorFailure
            accepted += ids
            UploadReceipt(ids.toSet(), emptySet(), citedRevision(args))
        } as RestrictedChronicleStudyApi
        RestrictedApiShadow.transport = { sensorApi }
        EnrollmentTestStores.api = studyApi { method, args ->
            when (method) {
                "getDeviceParticipationStatus" ->
                    MobileParticipationStatus(ParticipationStatus.ENROLLED, OffsetDateTime.now(ZoneOffset.UTC), emptyList())
                "uploadAndroidUsageEventData" -> {
                    attemptedUsage += uploadIds(args!![3], "clientEventId")
                    throw ChronicleCallException("POST", "request", "", usageStatus)
                }
                "uploadAndroidBatteryData" -> UploadReceipt(uploadIds(args!![3], "id").toSet(), emptySet(), citedRevision(args))
                "uploadAndroidUploadDiagnostics" ->
                    UploadReceipt(uploadIds(args!![3], "id").toSet(), emptySet(), 0)
                else -> error("Unexpected API call $method")
            }
        }
    }

    private fun uploadIds(body: Any?, key: String): List<UUID> =
        decodedUploadBody<List<Map<String, Any?>>>(body).map { UUID.fromString(it.getValue(key) as String) }
}
