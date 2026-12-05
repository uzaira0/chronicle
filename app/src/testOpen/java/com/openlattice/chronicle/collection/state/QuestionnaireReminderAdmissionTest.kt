package com.openlattice.chronicle.collection.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.api.MobileEnrollmentManifest
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.withdrawal.WithdrawalState
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.openlattice.chronicle.collection.settings.effectiveSources

/**
 * QUESTIONNAIRE is a non-choice module: it never has a consent decision, so reminder admission
 * must come from the enrollment manifest, not the accepted-module set (build 64 dropped every
 * reminder). Owner, withdrawal and erasure fences still refuse.
 */
@RunWith(RobolectricTestRunner::class)
class QuestionnaireReminderAdmissionTest {
    @get:org.junit.Rule val backgroundPersistence = BackgroundPersistenceRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun enroll(questionnaireEnabled: Boolean) {
        AuditStores.install(
            context,
            enrolled = true,
            manifestOverrides = mapOf(AndroidCollectionSource.QUESTIONNAIRE to AndroidSourceSetting(enabled = questionnaireEnabled)),
        )
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        ResearchPersistenceGate.initialize(context)
    }

    private fun admitted(): Boolean {
        var posted = false
        val token = ResearchPersistenceGate.captureStudyEnabledObservation(context, AndroidCollectionSource.QUESTIONNAIRE)
        return token.persist { posted = true } && posted
    }

    @Test fun activeEnrollmentWithQuestionnaireEnabledIsAdmitted() {
        enroll(questionnaireEnabled = true)
        assertTrue(admitted())
    }

    @Test fun studyWithoutQuestionnaireIsRefused() {
        enroll(questionnaireEnabled = false)
        assertFalse(admitted())
    }

    @Test fun aLaterSettingsVersionThatDisablesQuestionnaireRefusesIt() {
        enroll(questionnaireEnabled = true)
        val owner = requireNotNull(EnrollmentTestStores.db).uploadServerDao().getConfiguredServer()!!
        val settings = requireNotNull(ChronicleJson.moshi.adapter(MobileEnrollmentManifest::class.java)
            .fromJson(requireNotNull(owner.studyDisclosureJson))).collectionSettings
        val disabled = settings.copy(settingsVersion = settings.settingsVersion + 1,
            sources = settings.effectiveSources().mapValues { (id, setting) ->
                setting.copy(enabled = id != AndroidCollectionSource.QUESTIONNAIRE && setting.enabled &&
                    DistributionModulePolicy.supports(id))
            })
        assertEquals(SettingsApplicationOutcome.APPLIED, CollectionLoopCoordinator(context)
            .applyFetchedSettings(owner, ResearchErasureFence(context).settingsGeneration(), disabled))
        assertFalse(admitted())
    }

    @Test fun withdrawalAfterCaptureIsRefused() {
        enroll(questionnaireEnabled = true)
        val token = ResearchPersistenceGate.captureStudyEnabledObservation(context, AndroidCollectionSource.QUESTIONNAIRE)
        WithdrawalStateStore(context).setState(WithdrawalState.PENDING)
        assertFalse(token.persist { error("must not post") })
    }

    @Test fun pendingErasureAfterCaptureIsRefused() {
        enroll(questionnaireEnabled = true)
        val token = ResearchPersistenceGate.captureStudyEnabledObservation(context, AndroidCollectionSource.QUESTIONNAIRE)
        context.getSharedPreferences("research_erasure_fence", Context.MODE_PRIVATE).edit()
            .putStringSet("pending", setOf(AndroidCollectionSource.USAGE_EVENTS.id)).commit()
        assertFalse(token.persist { error("must not post") })
    }
}
