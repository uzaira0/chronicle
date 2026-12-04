package com.openlattice.chronicle.utils

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.ANDROID_NS
import com.openlattice.chronicle.OemBackgroundGuidance
import com.openlattice.chronicle.mergedMainManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.w3c.dom.Element

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class DeviceSettingsNavigatorTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val vendor = ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")

    @Test fun anExplicitMissingActivityFallsBackInsteadOfResolvingItself() {
        val intent = Intent().setComponent(vendor)
        assertFalse(DeviceSettingsNavigator.canOpen(app, intent))
        assertEquals(listOf(Settings.ACTION_SETTINGS), opened(app, listOf(intent)).map { it.action })
    }

    /** Without a vendor screen the guidance opens Chronicle's App info; top-level Settings only when App info cannot open. */
    @Test fun withoutAVendorScreenBackgroundGuidanceOpensAppInfoBeforeTopLevelSettings() {
        val appInfo = ComponentName("com.android.settings", "com.android.settings.AppInfo")
        shadowOf(app.packageManager).addActivityIfNotPresent(appInfo)
        shadowOf(app.packageManager).addIntentFilterForActivity(appInfo, IntentFilter(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .apply { addCategory(Intent.CATEGORY_DEFAULT); addDataScheme("package") })
        val missing = Intent().setComponent(vendor)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, DeviceSettingsNavigator.resolvedIntent(app, missing).action)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened(app, listOf(missing)).single().action)
        for (manufacturer in listOf("Xiaomi", "Huawei", "Oppo", "Vivo", "Samsung", "Motorola", "")) {
            val candidates = OemBackgroundGuidance.preferredIntents(manufacturer, app.packageName, "Chronicle")
            assertTrue(manufacturer, candidates.dropLast(1).all { it.component != null && !DeviceSettingsNavigator.canOpen(app, it) })
            val first = opened(app, candidates).single()
            assertEquals(manufacturer, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, first.action)
            assertEquals(manufacturer, "package:${app.packageName}", first.dataString)
            assertEquals(manufacturer, listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS),
                opened(app, candidates, refuse = Settings.ACTION_APPLICATION_DETAILS_SETTINGS).map { it.action })
        }
    }

    @Test fun anUnresolvableAppInfoPageFallsBackToTopLevelSettings() {
        val candidates = OemBackgroundGuidance.preferredIntents("Samsung", app.packageName, "Chronicle")
        assertEquals(listOf(Settings.ACTION_SETTINGS), opened(app, candidates).map { it.action })
    }

    /** The screens [DeviceSettingsNavigator.open] starts, in order; a launch of [refuse] throws as a missing screen does. */
    private fun opened(base: Context, preferred: List<Intent>, refuse: String? = null): List<Intent> {
        val attempted = mutableListOf<Intent>()
        val context = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                attempted += intent
                if (intent.action == refuse) throw ActivityNotFoundException("refused")
            }
        }
        DeviceSettingsNavigator.open(context, preferred)
        return attempted
    }

    @Test fun theMergedManifestMakesEverySupportedOemSettingsPackageVisible() {
        val queries = mergedMainManifest().getElementsByTagName("queries")
        val packages = (0 until queries.length).flatMap { index ->
            val nodes = (queries.item(index) as Element).getElementsByTagName("package")
            (0 until nodes.length).map { (nodes.item(it) as Element).getAttributeNS(ANDROID_NS, "name") }
        }.toSet()
        assertTrue(packages.toString(), packages.containsAll(setOf("com.miui.securitycenter", "com.miui.powerkeeper",
            "com.huawei.systemmanager", "com.coloros.safecenter", "com.oplus.battery", "com.vivo.permissionmanager",
            "com.samsung.android.lool")))
    }

    @Test fun aVendorLaunchRefusalStillOpensGeneralSettings() {
        shadowOf(app.packageManager).addActivityIfNotPresent(vendor)
        for (failure in listOf(ActivityNotFoundException("removed after resolve"), SecurityException("not exported"))) {
            val attempted = mutableListOf<Intent>()
            val context = object : ContextWrapper(app) {
                override fun startActivity(intent: Intent) {
                    attempted += intent
                    if (intent.component == vendor) throw failure
                }
            }
            assertTrue(DeviceSettingsNavigator.open(context, Intent().setComponent(vendor)))
            assertEquals(listOf(vendor, null), attempted.map { it.component })
            assertEquals(Settings.ACTION_SETTINGS, attempted.last().action)
            assertTrue(attempted.all { it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 })
        }
    }

    @Test fun anUnavailableFallbackReturnsFalseWithoutCrashing() {
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) = throw ActivityNotFoundException("no settings")
        }
        assertFalse(DeviceSettingsNavigator.open(context, Intent().setComponent(vendor)))
    }

    @Test fun anUnavailablePackageQueryStillReachesTheFallback() {
        var opened: Intent? = null
        val context = object : ContextWrapper(app) {
            override fun getPackageManager(): PackageManager = throw SecurityException("package query refused")
            override fun startActivity(intent: Intent) { opened = intent }
        }
        assertFalse(DeviceSettingsNavigator.canOpen(context, Intent().setComponent(vendor)))
        assertTrue(DeviceSettingsNavigator.open(context, Intent().setComponent(vendor)))
        assertEquals(Settings.ACTION_SETTINGS, opened?.action)
    }
}
