package com.openlattice.chronicle.collection

import android.content.Context
import androidx.fragment.app.Fragment
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.interaction.InteractionAccessibilityOnboarding
import com.openlattice.chronicle.collection.permissions.PermissionKind
import com.openlattice.chronicle.services.notifications.NotificationListener
import com.openlattice.chronicle.ui.CollectionAccessDisclosureDialog

internal object DistributionSpecialAccess : CollectionSpecialAccess {
    override fun interactionAccessibilityEnabled(context: Context): Boolean =
        InteractionAccessibilityOnboarding.isServiceEnabled(context)

    override fun notificationListenerAccessGranted(context: Context): Boolean =
        // Component-specific grants start at API 27: https://developer.android.com/reference/android/app/NotificationManager#isNotificationListenerAccessGranted(android.content.ComponentName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(
                ComponentName(context, NotificationListener::class.java)) == true
        } else {
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        }

    override fun openInteractionAccessibilitySettings(context: Context) =
        InteractionAccessibilityOnboarding.openAccessibilitySettings(context)

    override fun showInteractionAccessibilityDisclosure(fragment: Fragment, continuesStartup: Boolean) =
        CollectionAccessDisclosureDialog.show(fragment, PermissionKind.ACCESSIBILITY, continuesStartup,
            disclosureResources = R.string.accessibility_disclosure_title to R.string.accessibility_disclosure_body)
}
