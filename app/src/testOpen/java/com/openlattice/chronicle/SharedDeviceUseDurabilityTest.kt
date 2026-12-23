package com.openlattice.chronicle

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.device.ExpansionUploadWorkerDelegate
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.collection.identification.OPEN_SHARED_DEVICE_SPAN_KEY
import com.openlattice.chronicle.collection.identification.SharedDeviceUseSpans
import com.openlattice.chronicle.collection.identification.TargetUserRouter
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.ResearchPersistenceBarrier
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.utils.Utils
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowUsageStatsManager

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SharedDeviceUseDurabilityTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = ChronicleDb.getInstance(context)
    private val spans get() = SharedDeviceUseSpans.of(context)
    private val samples get() = db.sharedDeviceUseSampleDao()

    @Before fun install() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        AuditStores.install(context, enrolled = true)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        StorageAdmission.clear(context)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
    }

    @After fun close() {
        db.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    @Test fun twoUploadsBeforeScreenOffThenOneAcknowledgedAnswer() {
        MockWebServer().use { mock ->
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            EnrollmentTestStores.installApi(api).use {
                onPersistenceWorker {
                    val worker = ExpansionUploadWorkerDelegate(context, db)
                    assertTrue(TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE) is ModuleResult.Ok)
                    val answer = checkNotNull(spans.open())
                    val version = checkNotNull(ResearchPersistenceGate.currentSettingsVersion())
                    val receipt = """{"acceptedIds":["${answer.id}"],"settingsVersion":$version}"""
                    mock.enqueue(MockResponse().setBody(receipt).setHeader("X-Chronicle-System-ID", "17")
                        .setHeader("X-Chronicle-Timeline", "2").setHeader("X-Chronicle-Accepted-LSN", "1/FF"))
                    repeat(2) { assertEquals(0, worker.execute()) }
                    assertEquals(0, mock.requestCount)
                    ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
                    spans.screenOff()
                    assertEquals(answer.id, samples.getOldestForUpload(1).single().id)
                    assertEquals(0, worker.execute())
                    assertEquals(1, mock.requestCount)
                    assertTrue(mock.takeRequest().path!!.endsWith("/android/shared-device-use"))
                    assertEquals(0, samples.count())
                }
            }
        }
    }

    @Test fun replacementAndPreviousAnswerCommitTogether() {
        onPersistenceWorker {
            val first = DeviceUser.STUDY_PARTICIPANT
            assertTrue(TargetUserRouter.setTargetUser(context, first) is ModuleResult.Ok)
            val original = checkNotNull(spans.open())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
            refuseOpen()
            assertTrue(TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE) is ModuleResult.Failed)
            assertEquals(original, spans.open())
            assertEquals(0, samples.count())
            assertEquals(listOf(first.stored), db.userQueueEntryData().getUserTimestamps().map { it.user })
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER refuse_open")
            assertTrue(TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE) is ModuleResult.Ok)
            val saved = samples.getOldestForUpload(1).single()
            assertEquals(original.id, saved.id)
            assertEquals(Instant.ofEpochMilli(original.answeredAt + 12_000), Instant.parse(saved.appliesUntil))
            assertEquals(DeviceUser.SOMEONE_ELSE.stored, spans.open()?.answer)
        }
    }

    @Test fun replacementAfterMissedScreenOffOnlyLabelsTheEarlierSession() {
        onPersistenceWorker {
            val at = System.currentTimeMillis() - 10_000
            spans.answered(DeviceUser.STUDY_PARTICIPANT, at, at)
            val original = checkNotNull(spans.open())
            // A later boot has no monotonic duration for this answer, but the phone kept its usage history.
            Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
            shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
                context.applicationInfo.uid, context.packageName, AppOpsManager.MODE_ALLOWED)
            val history = shadowOf(context.getSystemService(UsageStatsManager::class.java))
            for (off in listOf(at + 2_000, at + 7_000)) {
                history.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage("android")
                    .setEventType(UsageEvents.Event.SCREEN_NON_INTERACTIVE).setTimeStamp(off).build())
            }
            assertTrue(TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE) is ModuleResult.Ok)
            val saved = samples.getByIds(listOf(original.id)).single()
            assertEquals(Instant.ofEpochMilli(at + 2_000), Instant.parse(saved.appliesUntil))
            assertEquals(DeviceUser.SOMEONE_ELSE.stored, spans.open()?.answer)
        }
    }

    private fun refuseOpen() {
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER refuse_open BEFORE INSERT ON lifecycle_state
            WHEN NEW.key = '$OPEN_SHARED_DEVICE_SPAN_KEY'
            BEGIN SELECT RAISE(ABORT, 'synthetic'); END
        """.trimIndent())
    }

    @Test fun failedOpenNeverReportsSuccessOrCommitsTheLabel() {
        onPersistenceWorker {
            refuseOpen()
            val result = TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE)
            assertTrue("Unexpected result $result", result is ModuleResult.Failed)
            assertNull(spans.open())
            assertTrue(db.userQueueEntryData().getUserTimestamps().isEmpty())
        }
    }

    @Test fun failedQueueWriteRetainsTheAnswerForRetryAcrossClockChanges() {
        for (step in listOf(-86_400_000L, 86_400_000L)) {
            onPersistenceWorker {
                val at = System.currentTimeMillis()
                spans.answered(DeviceUser.STUDY_PARTICIPANT, at, at)
                val answer = checkNotNull(spans.open())
                val count = samples.count()
                ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
                val elapsed = SystemClock.elapsedRealtime()
                val sql = db.openHelper.writableDatabase
                sql.execSQL("""
                    CREATE TRIGGER refuse_queue BEFORE INSERT ON shared_device_use_samples
                    BEGIN SELECT RAISE(ABORT, 'synthetic'); END
                """.trimIndent())
                spans.screenOff(at + 12_000 + step, elapsed)
                assertEquals(answer, spans.open())
                assertEquals(count, samples.count())
                sql.execSQL("DROP TRIGGER refuse_queue")
                spans.screenOff(at + 12_000 + step, elapsed)
                spans.screenOff(at + 12_000 + step, elapsed)
                assertNull(spans.open())
                assertEquals(count + 1, samples.count())
                val saved = samples.getByIds(listOf(answer.id)).single()
                assertEquals(Instant.ofEpochMilli(at + 12_000), Instant.parse(saved.appliesUntil))
            }
        }
    }

    @Test fun resetClosesTheAnswerCommittedWhileItWaitedForTheWriter() {
        onPersistenceWorker {
            val lock = ReentrantReadWriteLock(true)
            ResearchPersistenceGate.initialize(context, ResearchPersistenceBarrier(lock))
            val reset = FutureTask { TargetUserRouter.setTargetUser(context, DeviceUser.NOT_SET) }
            val reader = Thread(reset, "pending-reset").apply { isDaemon = true }
            lock.writeLock().lock()
            try {
                reader.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!lock.hasQueuedThread(reader) && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue(lock.hasQueuedThread(reader))
                assertTrue(TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE) is ModuleResult.Ok)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            } finally {
                lock.writeLock().unlock()
            }
            assertTrue(reset.get(5, TimeUnit.SECONDS) is ModuleResult.Ok)
            assertNull(spans.open())
            assertEquals(1, samples.count())
        }
    }

    @Test fun aStudyDisableCannotLabelLaterUsageWhenCollectionResumes() {
        onPersistenceWorker {
            val at = System.currentTimeMillis()
            spans.answered(DeviceUser.SOMEONE_ELSE, at, at)
            val answer = checkNotNull(spans.open())
            val store = CollectionLoopStore.of(context)
            val active = store.loadAll().getValue(AndroidCollectionSource.USER_IDENTIFICATION)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
            val fence = ResearchErasureFence(context)
            val collecting = store.loadAll().keys
            ResearchPersistenceGate.stop {
                store.save(listOf(active.copy(serverEnabled = false)))
                fence.reconcileModuleCollection(collecting - active.moduleId, now = at + 3_000)
            }
            spans.screenOff()
            assertEquals(0, samples.count())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
            ResearchPersistenceGate.stop {
                store.save(listOf(active))
                fence.reconcileModuleCollection(collecting, now = at + 12_000)
            }
            SharedDeviceUseSpans(context, firstScreenOffAfter = { _, _ -> null }, now = { at + 12_000 })
                .closeMissed(at + 12_000)
            val saved = samples.getByIds(listOf(answer.id)).single()
            assertEquals(Instant.ofEpochMilli(at + 3_000), Instant.parse(saved.appliesUntil))
            assertNull(spans.open())
        }
    }

    @Test fun pendingRevocationErasesTheOpenAnswerEvenWhenScreenOffCouldNotWrite() {
        onPersistenceWorker {
            spans.answered(DeviceUser.SOMEONE_ELSE, null)
            val fence = ResearchErasureFence(context)
            ResearchPersistenceGate.stop {
                fence.erase(setOf(AndroidCollectionSource.USER_IDENTIFICATION),
                    ownerKey = ResearchPersistenceGate.currentOwnerKey())
            }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            spans.screenOff()
            CollectionLoopCoordinator(context).replayPendingErasures()
            assertNull(spans.open())
            assertEquals(0, samples.count())
        }
    }

    @Test fun temporaryStorageRefusalRetainsTheAnswerForTheNextClose() {
        onPersistenceWorker {
            spans.answered(DeviceUser.SOMEONE_ELSE, null)
            val answer = checkNotNull(spans.open())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            assertTrue(!StorageAdmission.allowed(context, 0))
            spans.screenOff()
            assertEquals(answer, spans.open())
            assertEquals(0, samples.count())
            assertTrue(StorageAdmission.allowed(context, Long.MAX_VALUE))
            // A wake without an unlock has no USER_PRESENT broadcast. The next off arrives later.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            val recovered = SharedDeviceUseSpans(context, firstScreenOffAfter = { from, _ ->
                assertTrue(!db.inTransaction())
                from + 2_000
            })
            recovered.screenOff(answer.answeredAt + 7_000)
            assertNull(spans.open())
            val saved = samples.getByIds(listOf(answer.id)).single()
            assertEquals(Instant.ofEpochMilli(answer.answeredAt + 2_000), Instant.parse(saved.appliesUntil))
        }
    }

    @Test fun missedScreenOffDuringPauseNeverLabelsThePauseOrLaterActivity() {
        onPersistenceWorker {
            val at = System.currentTimeMillis()
            spans.answered(DeviceUser.SOMEONE_ELSE, at, at)
            val answer = checkNotNull(spans.open())
            val pause = Instant.ofEpochMilli(at + 3_000).atOffset(ZoneOffset.UTC)
            val owner = checkNotNull(db.uploadServerDao().getConfiguredServer())
            val fence = ResearchErasureFence(context)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
            assertTrue(ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(),
                ParticipationStatus.PAUSED, listOf(CaptureWindow(pause))))
            spans.screenOff()
            assertEquals(0, samples.count())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(8))
            assertTrue(ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(),
                ParticipationStatus.ENROLLED, listOf(CaptureWindow(pause, pause.plusSeconds(6)))))
            assertEquals(answer, spans.open())
            // Robolectric advances elapsed time without advancing System.currentTimeMillis().
            SharedDeviceUseSpans(context, firstScreenOffAfter = { _, _ -> null }, now = { at + 12_000 })
                .closeMissed(at + 12_000)
            val saved = samples.getByIds(listOf(answer.id)).single()
            assertEquals(Instant.ofEpochMilli(at), Instant.parse(saved.appliesFrom))
            assertEquals(pause.toInstant(), Instant.parse(saved.appliesUntil))
            assertNull(spans.open())
        }
    }

    @Test fun earlierClockMappingThatOverlapsAPauseHoldsTheClippedAnswer() {
        onPersistenceWorker {
            val at = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            ServerClock.of(context).measure(Instant.ofEpochMilli(at), elapsed, elapsed)
            spans.answered(DeviceUser.SOMEONE_ELSE, at, at)
            val answer = checkNotNull(spans.open())
            val pause = Instant.ofEpochMilli(at + 3_000).atOffset(ZoneOffset.UTC)
            val owner = checkNotNull(db.uploadServerDao().getConfiguredServer())
            val fence = ResearchErasureFence(context)
            // Elapsed time advances while the wall clock stays behind, giving two possible offsets.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
            assertTrue(ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(),
                ParticipationStatus.ENROLLED, listOf(CaptureWindow(pause, pause.plusSeconds(6)))))
            SharedDeviceUseSpans(context, firstScreenOffAfter = { _, _ -> null }).closeMissed(at + 12_000)
            assertEquals(0, samples.count())
            assertNull(spans.open())
            val held = db.localDataQuarantineDao().forSource(UploadQueueTable.SHARED_DEVICE_USE.tableName).single()
            assertEquals(AMBIGUOUS_CAPTURE_CLOCK, held.reason)
            val row = org.json.JSONObject(held.rawData.toString(Charsets.UTF_8))
            assertEquals(answer.id, row.getString("id"))
            assertTrue(Instant.parse(row.getString("appliesUntil")) <= pause.toInstant())
        }
    }

    @Test fun lateMissedOffLookupCannotClearTheNextAnswer() {
        onPersistenceWorker {
            val at = System.currentTimeMillis()
            spans.answered(DeviceUser.STUDY_PARTICIPANT, at, at)
            val first = checkNotNull(spans.open())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
            val late = SharedDeviceUseSpans(context, firstScreenOffAfter = { _, _ ->
                // Another receiver finishes its answer while the first is reading UsageStats.
                spans.answered(DeviceUser.SOMEONE_ELSE, at + 11_000, at + 12_000)
                at + 10_000
            })
            late.closeMissed(at + 12_000)
            assertEquals(DeviceUser.SOMEONE_ELSE.stored, spans.open()?.answer)
            assertEquals(1, samples.count())
            assertEquals(first.id, samples.getByIds(listOf(first.id)).single().id)
        }
    }
}
