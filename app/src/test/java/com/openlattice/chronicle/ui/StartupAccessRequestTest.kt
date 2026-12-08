package com.openlattice.chronicle.ui

import android.app.Application
import android.app.AppOpsManager
import android.widget.LinearLayout
import android.widget.TextView
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class StartupAccessRequestTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun startupRequestsMissingNotificationListenerAccess() {
        assertStartupDisclosure(AndroidCollectionSource.NOTIFICATION_ACTIVITY,
            "nad_title_notification")
    }

    @Test fun startupRequestsMissingAccessibilityAccess() {
        assertStartupDisclosure(AndroidCollectionSource.ACCESSIBILITY_INTERACTION, "accessibility_disclosure_title")
    }

    @Test fun startupAccessibilityDisclosureSurvivesRecreation() {
        assertStartupDisclosure(AndroidCollectionSource.ACCESSIBILITY_INTERACTION, "accessibility_disclosure_title", recreate = true)
    }

    private fun assertStartupDisclosure(module: AndroidCollectionSource, titleResource: String, recreate: Boolean = false) {
        AuditStores.install(app, enrolled = true, manifestOverrides = mapOf(module to AndroidSourceSetting(enabled = true)))
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        val fragment = DataSharingFragment()
        fragment.access.requestMissingAccessAtStartup()
        withHostedFragment(fragment) { controller ->
            awaitDashboardUi(attempts = 1000) {
                fragment.requireView().findViewById<LinearLayout>(R.id.appUsageModuleList).childCount > 0
            }
            if (!DistributionModulePolicy.supports(module)) {
                assertNull("excluded modules cannot request access", ShadowDialog.getLatestDialog())
                val deadControls = listOf(R.string.ds_open_notification_settings_cd, R.string.ds_open_accessibility_cd)
                    .map(app::getString)
                assertTrue((fragment.requireView() as ViewGroup).descendants.none { it.contentDescription in deadControls })
                return@withHostedFragment
            }
            val title = app.getString(app.resources.getIdentifier(titleResource, "string", app.packageName))
            assertNotNull("missing access must start its disclosure after the status read", ShadowDialog.getLatestDialog())
            if (recreate) {
                controller.recreate()
                val restored = controller.get().supportFragmentManager.fragments.filterIsInstance<DataSharingFragment>().single()
                assertTrue("an unanswered disclosure still blocks startup", restored.access.startupAccessRequestOpen)
            }
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(title, dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString())
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        }
    }
}
