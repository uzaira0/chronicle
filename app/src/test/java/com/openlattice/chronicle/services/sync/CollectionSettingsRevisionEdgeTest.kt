package com.openlattice.chronicle.services.sync

import android.app.AppOpsManager
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.api.MobileEnrollmentManifest
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.audit.auditWorkerParameters
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.state.CollectionAckRetryQueue
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.CollectionSettingsSyncWorker
import com.openlattice.chronicle.collection.state.PendingCollectionAckRecord
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.CollectionConsentContracts
import com.openlattice.chronicle.preferences.PARTICIPATION_STATUS
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.PendingCollectionAckEntity
import java.io.IOException
import java.time.OffsetDateTime
import java.util.Collections
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import com.openlattice.chronicle.collection.settings.effectiveSources

/** The study-settings run on an enrolled phone when the server's answer, the phone's state or local storage is unusual. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [SyncCollectionFailureTest.FailingUsageProvider::class])
class CollectionSettingsRevisionEdgeTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val calls = Collections.synchronizedList(mutableListOf<String>())

    @Before fun enroll() {
        AuditStores.install(context, enrolled = true)
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            context.applicationInfo.uid, context.packageName, AppOpsManager.MODE_ALLOWED)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
    }

    @After fun close() {
        SyncCollectionFailureTest.FailingUsageProvider.failure = null
        EnrollmentTestStores.db?.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    private fun server(answer: (String) -> Any?) = EnrollmentTestStores.installApi(studyApi { method, _ ->
        calls += method
        answer(method)
    })

    private fun settingsRun(): ListenableWorker.Result =
        onPersistenceWorker { CollectionSettingsSyncWorker(context, auditWorkerParameters()).doWork() }

    private fun owner() = onPersistenceWorker { ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()!! }

    private fun currentSettings(): AndroidCollectionSettings = requireNotNull(ChronicleJson.moshi
        .adapter(MobileEnrollmentManifest::class.java).fromJson(requireNotNull(owner().studyDisclosureJson))).collectionSettings

    private fun supportedCurrentSettings(): AndroidCollectionSettings = currentSettings().let { current ->
        current.copy(sources = current.effectiveSources().mapValues { (id, setting) ->
            if (DistributionModulePolicy.supports(id)) setting else setting.copy(enabled = false)
        })
    }

    /** The next revision; [change] edits each module this build collects, the others stay off as a server sends them. */
    private fun nextRevision(change: (AndroidCollectionSource, AndroidSourceSetting) -> AndroidSourceSetting): AndroidCollectionSettings {
        val current = supportedCurrentSettings()
        return current.copy(settingsVersion = current.settingsVersion + 1, sources = current.effectiveSources().mapValues { (id, setting) ->
            if (DistributionModulePolicy.supports(id)) change(id, setting) else setting.copy(enabled = false)
        })
    }

    private fun appliedVersion(module: AndroidCollectionSource) =
        onPersistenceWorker { CollectionLoopStore.of(context).loadAll().getValue(module).appliedVersion }

    /** The study team paused the participant: the settings run asks the server nothing and succeeds. */
    @Test fun aPausedParticipantsSettingsRunAsksTheServerNothing() {
        checkNotNull(EnrollmentTestStores.prefs).edit().putString(PARTICIPATION_STATUS, ParticipationStatus.PAUSED.name).commit()
        server { error("no request expected") }.use { assertEquals(ListenableWorker.Result.success(), settingsRun()) }
        assertEquals(emptyList<String>(), calls.toList())
    }

    @Test fun openAppliesSupportedSettingsAndAcknowledgesAllUnavailableSourcesAfterEnrollment() {
        assumeTrue(BuildConfig.DISTRIBUTION_CHANNEL == "OPEN")
        assertTrue(DistributionModulePolicy.supports(AndroidCollectionSource.SENSOR_GYROSCOPE))
        val unavailable = setOf(AndroidCollectionSource.SENSOR_GYROSCOPE,
            AndroidCollectionSource.ACCESSIBILITY_INTERACTION, AndroidCollectionSource.HEALTH_CONNECT)
        val base = nextRevision { _, setting -> setting }
        val revision = base.copy(sources = base.sources + mapOf(
            AndroidCollectionSource.SENSOR_GYROSCOPE to AndroidSourceSetting(enabled = true),
            AndroidCollectionSource.ACCESSIBILITY_INTERACTION to AndroidSourceSetting(enabled = true, required = true),
            AndroidCollectionSource.HEALTH_CONNECT to AndroidSourceSetting(enabled = true),
        ))
        val reports = mutableListOf<AndroidCollectionAcknowledgment>()
        EnrollmentTestStores.installApi(studyApi { method, args ->
            when (method) {
                "getAndroidCollectionSettings" -> revision
                "reportCollectionAck" -> {
                    reports += args!!.filterIsInstance<AndroidCollectionAcknowledgment>().single()
                    OK()
                }
                else -> error("Unexpected settings request $method")
            }
        }).use {
            assertEquals(ListenableWorker.Result.success(), settingsRun())
            assertEquals(ListenableWorker.Result.success(), settingsRun())
        }
        assertEquals(revision.settingsVersion, appliedVersion(AndroidCollectionSource.BATTERY))
        assertTrue(CollectionLoopStore.of(context).collects(AndroidCollectionSource.BATTERY))
        assertTrue(unavailable.none(CollectionLoopStore.of(context)::collects))
        val states = onPersistenceWorker { CollectionLoopStore.of(context).loadAll() }
        assertEquals(unavailable, states.values.filter { it.unavailable }.map { it.moduleId }.toSet())
        assertTrue(states.values.none { it.requiredButNotAccepted || it.requiredAndDeclined })
        assertTrue(states.getValue(AndroidCollectionSource.ACCESSIBILITY_INTERACTION).requiredApplied)
        assertFalse(states.getValue(AndroidCollectionSource.HEALTH_CONNECT).requiredApplied)
        assertEquals(unavailable, reports.single().unavailableSources)
        assertEquals(revision.settingsVersion, reports.single().settingsVersion)
        assertTrue(reports.single().acknowledgedSources.isEmpty())
        assertTrue(reports.single().declinedSources.isEmpty())
    }

    /** Permanent policy failures are reported without retrying or applying any part of the revision. */
    @Test fun aRevisionThisBuildCannotHonourIsNotApplied() {
        val module = AndroidCollectionSource.BATTERY
        val before = appliedVersion(module)
        val jittered = nextRevision { id, setting ->
            if (id == module) setting.copy(collectionCadence = CollectionCadence(intervalSeconds = 900, jitterSeconds = 30)) else setting
        }
        val revisions = listOf(jittered to "upload_failure")
        for ((revision, errorType) in revisions) {
            server { method -> if (method == "getAndroidCollectionSettings") revision else throw IOException("offline") }.use {
                assertEquals(ListenableWorker.Result.success(), settingsRun())
            }
            val recorded = onPersistenceWorker { LocalUploadDiagnosticsStore.of(context).pending() }
            assertTrue(recorded.toString(), recorded.any {
                it.moduleFamily == LocalUploadModuleFamily.APP_RUNTIME.name && it.errorType == errorType
            })
        }
        assertEquals(before, appliedVersion(module))
        assertTrue(CollectionLoopStore.of(context).collects(module))
    }

    @Test fun anUnappliableRevisionCannotPartiallyDisableAnotherModule() {
        val module = AndroidCollectionSource.BATTERY
        val before = appliedVersion(module)
        val revision = nextRevision { id, setting ->
            when (id) {
                module -> setting.copy(enabled = false)
                // Jitter on an interval-gated source is what makes the revision unappliable; a cadence on a source
                // that takes none (upload diagnostics) is dropped by the reader and would not.
                AndroidCollectionSource.CONNECTIVITY -> setting.copy(
                    collectionCadence = CollectionCadence(intervalSeconds = 900, jitterSeconds = 30),
                )
                else -> setting
            }
        }
        server { method -> if (method == "getAndroidCollectionSettings") revision else throw IOException("offline") }.use {
            assertEquals(ListenableWorker.Result.success(), settingsRun())
        }
        assertEquals(before, appliedVersion(module))
        assertTrue(CollectionLoopStore.of(context).collects(module))
        assertTrue(onPersistenceWorker { LocalUploadDiagnosticsStore.of(context).pending() }.isNotEmpty())
    }

    @Test fun anUnappliableRevisionRetriesWhenItsDiagnosticCannotBeStored() {
        val module = AndroidCollectionSource.BATTERY
        val before = appliedVersion(module)
        val revision = nextRevision { id, setting ->
            if (id == module) setting.copy(collectionCadence = CollectionCadence(intervalSeconds = 900, jitterSeconds = 30)) else setting
        }
        onPersistenceWorker {
            ChronicleDb.getInstance(context).openHelper.writableDatabase.execSQL("DROP TABLE upload_diagnostics")
        }
        server { method -> if (method == "getAndroidCollectionSettings") revision else throw IOException("offline") }.use {
            assertEquals(ListenableWorker.Result.retry(), settingsRun())
        }
        assertEquals(before, appliedVersion(module))
    }

    /** Reading unread usage fails while a revision turns battery off: the revision still applies. */
    @Test fun aRevisionAppliesWhenTheUsageReadBeforeItFails() {
        val module = AndroidCollectionSource.BATTERY
        val disabled = nextRevision { id, setting -> if (id == module) setting.copy(enabled = false) else setting }
        SyncCollectionFailureTest.FailingUsageProvider.failure = IllegalArgumentException("usage provider broke")
        SyncCollectionFailureTest.FailingUsageProvider.queried = false
        server { method -> if (method == "getAndroidCollectionSettings") disabled else throw IOException("offline") }.use {
            assertEquals(ListenableWorker.Result.success(), settingsRun())
        }
        assertTrue("the usage read was attempted", SyncCollectionFailureTest.FailingUsageProvider.queried)
        assertEquals(disabled.settingsVersion, appliedVersion(module))
        assertFalse(CollectionLoopStore.of(context).collects(module))
    }

    /** The server refuses a queued decision for good: it is dropped so later decisions are not held, and the study sees it. */
    @Test fun aDecisionTheServerRefusesForGoodIsDroppedAndRecorded() {
        val record = PendingCollectionAckRecord.from(owner(), setOf(AndroidCollectionSource.BATTERY), emptySet(),
            trigger = ConsentTrigger.PARTICIPANT_TOGGLE, acknowledgedAt = OffsetDateTime.now())
        onPersistenceWorker { CollectionAckRetryQueue.of(context).enqueue(listOf(record)) }
        val refusal = """{"code":"${CollectionConsentContracts.COLLECTION_ACK_REJECTED_CODE}","message":"refused"}"""
        val current = supportedCurrentSettings()
        server { method ->
            when (method) {
                "reportCollectionAck" -> throw HttpException(Response.error<Any>(400, refusal.toResponseBody()))
                "getAndroidCollectionSettings" -> current
                else -> throw IOException("offline")
            }
        }.use { assertEquals(ListenableWorker.Result.success(), settingsRun()) }
        assertTrue(calls.toString(), "reportCollectionAck" in calls)
        assertEquals(emptyList<PendingCollectionAckRecord>(), onPersistenceWorker { CollectionAckRetryQueue.of(context).load() })
        val recorded = onPersistenceWorker { LocalUploadDiagnosticsStore.of(context).pending() }
        assertTrue(recorded.toString(), recorded.any {
            it.moduleFamily == LocalUploadModuleFamily.APP_RUNTIME.name && it.httpStatus == 400
        })
    }

    /** The decision store cannot be read: the run retries and the unreadable record stays for recovery. */
    @Test fun anUnreadableDecisionStoreRetriesAndKeepsTheRecord() {
        onPersistenceWorker {
            ChronicleDb.getInstance(context).pendingCollectionAckDao()
                .insertAll(listOf(PendingCollectionAckEntity(stableKey = "corrupt", record = "{")))
        }
        val current = supportedCurrentSettings()
        server { method -> if (method == "getAndroidCollectionSettings") current else throw IOException("offline") }.use {
            assertEquals(ListenableWorker.Result.retry(), settingsRun())
        }
        assertEquals(listOf("{"), onPersistenceWorker { ChronicleDb.getInstance(context).pendingCollectionAckDao().getAll().map { it.record } })
    }
}
