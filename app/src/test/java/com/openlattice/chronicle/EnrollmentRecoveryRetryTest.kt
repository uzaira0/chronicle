package com.openlattice.chronicle

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.api.EnrollmentResponse
import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.collection.state.validateEnrollmentModulePartition
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.storage.ChronicleDb
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import com.openlattice.chronicle.collection.settings.effectiveEnabledSources

/** An enrollment left in recovery retries when the participant comes back to the screen, and from its button. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class EnrollmentRecoveryRetryTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ChronicleDb

    @After fun closeStore() = onPersistenceWorker { if (::db.isInitialized) db.close() }

    @Test fun openEnrollmentReportsMissingHardwareAndUnsupportedSourcesAsUnavailable() {
        assumeTrue(BuildConfig.DISTRIBUTION_CHANNEL == "OPEN")
        onPersistenceWorker {
            db = EnrollmentTestStores.install(context)
            assertTrue(DistributionModulePolicy.supports(AndroidCollectionSource.SENSOR_GYROSCOPE))
            val unavailable = setOf(AndroidCollectionSource.SENSOR_GYROSCOPE,
                AndroidCollectionSource.ACCESSIBILITY_INTERACTION, AndroidCollectionSource.AUDIO_ACTIVITY,
                AndroidCollectionSource.AUDIO_CONTENT, AndroidCollectionSource.NOTIFICATION_ACTIVITY, AndroidCollectionSource.SLEEP_SEGMENTS,
                AndroidCollectionSource.ACTIVITY_RECOGNITION, AndroidCollectionSource.HEALTH_CONNECT)
            val preview = EnrollmentTestStores.enrollmentPreview(
                unavailable + setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.UPLOAD_DIAGNOSTICS),
            )
            val revision = preview.manifest.collectionSettings
            val plan = CollectionLoopCoordinator(context).consentPlanFor(revision)
            assertEquals(setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.UPLOAD_DIAGNOSTICS), plan.optional.toSet())
            assertTrue(plan.required.isEmpty())
            val invitation = EnrollmentInvitation(preview.manifest.studyId, preview.manifest.participantId,
                preview.manifest.serverOrigin, "new-open-enrollment")
            val submission = WizardStep.Reviewed(invitation, preview).submission(context, plan.optional.toSet(), emptySet())
            assertEquals(unavailable, submission.partition.unavailable)
            reserveEnrollment(context, submission)

            val reports = mutableListOf<AndroidCollectionAcknowledgment>()
            EnrollmentTestStores.installApi(studyApi { method, args ->
                when (method) {
                    "enroll" -> EnrollmentResponse(UUID.randomUUID(), apiKey = args!![7] as String)
                    "reportCollectionAck" -> {
                        reports += args!!.filterIsInstance<AndroidCollectionAcknowledgment>().single()
                        OK()
                    }
                    else -> error(method)
                }
            }).use {
                val result = EnrollmentRecoveryManager.resumeIfNeeded(context)
                val messages = ShadowLog.getLogs().filter { it.tag in setOf("EnrollmentRecovery", "CollectionLoopCoordinator") }
                    .joinToString("\n") { it.msg.orEmpty() }
                assertEquals(messages, EnrollmentRecoveryResult.COMPLETED, result)
            }
            val report = reports.single()
            assertEquals(ConsentTrigger.ENROLLMENT, report.trigger)
            assertEquals(unavailable, report.unavailableSources)
            assertEquals(setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.UPLOAD_DIAGNOSTICS), report.acknowledgedSources)
            assertTrue(report.declinedSources.isEmpty())
            val store = CollectionLoopStore.of(context)
            assertTrue(store.collects(AndroidCollectionSource.BATTERY))
            assertEquals(unavailable, store.loadAll().values.filter { it.unavailable }.map { it.moduleId }.toSet())
        }
    }

    @Test fun theRecoveryScreenRetriesOnReturnAndFromItsButton() {
        onPersistenceWorker {
            db = EnrollmentTestStores.install(context)
            val preview = EnrollmentTestStores.enrollmentPreview()
            val settings = preview.manifest.collectionSettings
            reserveEnrollment(context, EnrollmentSubmission(preview = preview,
                partition = validateEnrollmentModulePartition(settings, settings.effectiveEnabledSources(), emptySet(), emptySet()),
                serverUrl = preview.manifest.serverOrigin, enrollmentAccessCode = "retry-test-invitation"))
        }
        val requests = AtomicInteger()
        EnrollmentTestStores.installApi(studyApi { method, _ ->
            assertEquals("enroll", method)
            requests.incrementAndGet()
            throw ChronicleCallException("POST", "request", "", 503)
        }).use {
            val controller = Robolectric.buildActivity(Enrollment::class.java).setup()
            val retry = controller.get().findViewById<Button>(R.id.button)
            fun awaitRequests(count: Int) {
                val deadline = System.currentTimeMillis() + 8_000
                while ((requests.get() < count || retry.visibility != View.VISIBLE) && System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(20)
                }
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(count, requests.get())
            }
            try {
                awaitRequests(1)
                assertTrue(retry.isEnabled)
                assertEquals(context.getString(R.string.enrollment_retry), retry.text.toString())
                controller.pause().stop()
                controller.restart().resume()
                awaitRequests(2)
                retry.performClick()
                awaitRequests(3)
            } finally { controller.pause().stop().destroy() }
        }
    }
}
