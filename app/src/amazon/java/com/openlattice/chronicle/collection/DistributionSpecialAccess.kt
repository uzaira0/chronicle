package com.openlattice.chronicle.collection

import android.content.Context
import androidx.fragment.app.Fragment

internal object DistributionSpecialAccess {
    fun interactionAccessibilityEnabled(context: Context): Boolean = false

    fun notificationListenerAccessGranted(context: Context): Boolean = false

    fun openInteractionAccessibilitySettings(context: Context): Boolean = false

    fun showInteractionAccessibilityDisclosure(fragment: Fragment, continuesStartup: Boolean = false): Unit = Unit
}
