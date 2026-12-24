package com.openlattice.chronicle

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.ui.DataSharingFragment
import com.openlattice.chronicle.ui.CollectionAccessDisclosureDialog
import com.openlattice.chronicle.ui.awaitDashboardUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * After enrollment the dashboard asks one thing at a time: the notification question first, and the battery
 * question only after the participant has answered it. Two Chronicle dialogs are never on screen together.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class StartupDialogOrderTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun ActivityController<MainActivity>.openDialogs() =
        get().supportFragmentManager.fragments.filterIsInstance<DialogFragment>().filter { it.dialog?.isShowing == true }
            .mapNotNull { it.tag }

    private fun usageDisclosureShown() = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().any {
        it.isShowing && it.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString() ==
            app.getString(R.string.usage_access_disclosure_title)
    }

    /** Lets the dashboard's off-main routing reads finish; there is no single condition to wait for. */
    private fun settle() = repeat(100) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    private fun ActivityController<MainActivity>.answerRationale() {
        val rationale = get().supportFragmentManager.findFragmentByTag(NotificationRationaleDialog.TAG) as DialogFragment
        (rationale.dialog as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun installWithoutUsageAccess(notificationsAllowed: Boolean = true) {
        AuditStores.install(app, enrolled = true)
        if (notificationsAllowed) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        else shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED)
    }

    @Test fun unavailableSettingsStillFinishesTheAccessQuestionBeforeBattery() {
        installWithoutUsageAccess()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitDashboardUi(attempts = 1000) { usageDisclosureShown() }
            shadowOf(app).checkActivities(true)
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            awaitDashboardUi(attempts = 1000) { controller.openDialogs() == listOf("batteryExemption") }
            assertFalse(usageDisclosureShown())
        } finally {
            shadowOf(app).checkActivities(false)
            controller.pause().stop().destroy()
        }
    }

    @Test fun rotatingDuringTheUsageDisclosureKeepsTheQuestionAheadOfBattery() {
        installWithoutUsageAccess()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitDashboardUi(attempts = 1000) { usageDisclosureShown() }
            controller.recreate()
            settle()
            assertTrue("the unanswered disclosure survives rotation", usageDisclosureShown())
            assertEquals("the battery question still waits", listOf(CollectionAccessDisclosureDialog.TAG), controller.openDialogs())
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            awaitDashboardUi(attempts = 1000) { controller.openDialogs() == listOf("batteryExemption") }
        } finally { controller.pause().stop().destroy() }
    }

    /**
     * An accepted data type without its Android access is the next question after notifications: the dashboard lands
     * on Data Sharing and starts its request (the Usage Access disclosure), and the battery question waits for the
     * answer. It is asked once per app open: a return from another screen or a rotation does not ask again.
     */
    @Test fun missingAccessIsAskedAfterNotificationsAndBeforeBatteryOncePerAppOpen() {
        installWithoutUsageAccess(notificationsAllowed = false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            awaitDashboardUi(attempts = 1000) { controller.openDialogs().isNotEmpty() }
            assertEquals(listOf(NotificationRationaleDialog.TAG), controller.openDialogs())
            assertFalse(usageDisclosureShown())
            controller.answerRationale()
            awaitDashboardUi(attempts = 1000) { usageDisclosureShown() }
            assertTrue(controller.get().supportFragmentManager.findFragmentById(R.id.mainFragmentContainer) is DataSharingFragment)
            assertEquals("the battery question waits", listOf(CollectionAccessDisclosureDialog.TAG), controller.openDialogs())

            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            awaitDashboardUi(attempts = 1000) { controller.openDialogs() == listOf("batteryExemption") }
            assertFalse(usageDisclosureShown())

            val battery = controller.get().supportFragmentManager.findFragmentByTag("batteryExemption") as DialogFragment
            (battery.dialog as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            controller.pause().stop().start().resume()
            settle()
            assertFalse("a return does not ask again", usageDisclosureShown())
            controller.recreate()
            settle()
            assertFalse("a rotation does not ask again", usageDisclosureShown())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun notificationRationaleUsesStudySettingsRegardlessOfParticipantDecision() {
        val expected = mapOf(
            (false to false) to R.string.notification_rationale_body,
            (true to false) to R.string.notification_rationale_body_reminders,
            (false to true) to R.string.notification_rationale_body_identification,
            (true to true) to R.string.notification_rationale_body_both,
        )
        for ((settings, body) in expected) {
            val (reminders, identification) = settings
            for (decision in listOf(ParticipantDecision.ACCEPTED, ParticipantDecision.DECLINED)) {
                val module = CollectionModuleState(
                    moduleId = AndroidCollectionSource.USER_IDENTIFICATION,
                    serverEnabled = identification,
                    decision = decision,
                    decidedAtEpochMillis = 1L,
                    requiredApplied = false,
                    appliedVersion = 1,
                )
                val other = module.copy(moduleId = AndroidCollectionSource.BATTERY, serverEnabled = true)
                assertEquals(body, notificationRationaleBody(reminders, listOf(other, module), shared = true))
                val personal = if (reminders) R.string.notification_rationale_body_reminders else R.string.notification_rationale_body
                assertEquals(personal, notificationRationaleBody(reminders, listOf(other, module), shared = false))
            }
        }
    }

    @Test fun notificationsAreAskedFirstAndBatteryOnlyAfterTheAnswer() {
        AuditStores.install(app, enrolled = true)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            awaitDashboardUi(attempts = 1000) { controller.openDialogs().isNotEmpty() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(NotificationRationaleDialog.TAG), controller.openDialogs())
            val rationale = controller.get().supportFragmentManager.findFragmentByTag(NotificationRationaleDialog.TAG) as DialogFragment
            (rationale.dialog as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            awaitDashboardUi(attempts = 1000) { controller.openDialogs() == listOf("batteryExemption") }
            assertEquals(listOf("batteryExemption"), controller.openDialogs())
        } finally { controller.pause().stop().destroy() }
    }
}
