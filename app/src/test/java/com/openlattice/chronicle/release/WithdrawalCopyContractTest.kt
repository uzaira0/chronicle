package com.openlattice.chronicle.release

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.StudyDisclosureCopy
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.study.WithdrawalMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WithdrawalCopyContractTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val policy get() = context.getString(R.string.platform_privacy_policy_full)

    @Test fun everyFlavorGivesTheFullWithdrawalPathInBothLanguages() {
        for (language in listOf("en", "es")) {
            val local = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
            })
            val path = listOf(R.string.nav_settings, R.string.settings_study_server_details, R.string.server_delete)
                .joinToString(" > ") { local.getString(it) }
            for (id in listOf(R.string.platform_privacy_policy_full, R.string.data_sharing_intro,
                R.string.enrolled_withdrawal, R.string.enrollment_existing_study_rejection)) {
                assertTrue("$language: $id must include $path", path in local.getString(id))
            }
            val notice = local.getString(R.string.platform_privacy_policy_full)
            assertFalse(notice.contains("no in-app withdrawal"))
            assertFalse(notice.contains("To withdraw from Chronicle collection, uninstall"))
            assertFalse(notice.contains("Para dejar de participar en la recopilación de Chronicle, desinstale"))
        }
    }

    @Test fun eraseStudyConsentDescribesTheWithdrawalPolicyWithoutPromisingErasure() {
        val labels = StudyDisclosureCopy.Labels.fromResources(context)
        val preview = EnrollmentTestStores.enrollmentPreview()
        val body = StudyDisclosureCopy.from(
            preview.copy(manifest = preview.manifest.copy(withdrawalMode = WithdrawalMode.ERASE)), labels,
        ).body.details.last().second
        assertTrue(body.contains("Withdrawing stops collection at once. Data already collected is kept or erased by " +
            "the study team, according to this study's withdrawal policy."))
        assertFalse(body.contains("Withdrawing erases"))
    }

    @Test fun policiesDiscloseDeviceFieldsAndRedactedDiagnosticsWithoutStoredIpClaims() {
        listOf("device model", "manufacturer", "Android version", "diagnostic", "HTTP status", "exception class").forEach {
            assertTrue("Policy must disclose $it", policy.contains(it))
        }
        assertFalse(policy.contains("IP address"))
        assertTrue(policy.contains("October 7, 2026"))
        assertTrue(policy.contains("parent or guardian permission"))
    }

    /** Each diagnostic occurrence uploads on its own (UploadDiagnosticsUploader); only the phone's history is per day. */
    @Test fun policiesDescribeIndividualDiagnosticOccurrencesNotDailyAggregates() {
        val spanish = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("es"))
        }).getString(R.string.platform_privacy_policy_full)
        assertTrue(policy.contains("Chronicle reports upload success, failure, retry, collection-access loss, every reason " +
            "Chronicle's process ended (including app crash, native crash and app not responding)"))
        assertTrue(policy.contains("as separate records, each with its count and occurrence time"))
        assertTrue(spanish.contains("Chronicle informa por separado cada registro de envíos exitosos, fallidos y reintentados"))
        listOf(policy, spanish).forEach {
            assertFalse(it.contains("daily aggregates") || it.contains("agregados diarios"))
            assertFalse(it.contains("first and last occurrence") || it.contains("la primera y la última vez"))
        }
    }

    @Test fun openFlavorPolicyDescribesTheSlimBuild() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.OPEN)
        listOf("Health Connect", "Notification Activity", "Interaction Events").forEach { assertFalse(policy.contains(it)) }
        listOf("random UUID per enrollment", "list of hardware sensors", "hardware sensor measurements",
            "does not collect precise location", "no advertising or cross-app tracking SDK").forEach {
            assertTrue("Open policy must disclose $it", policy.contains(it))
        }
    }
}
