package com.openlattice.chronicle

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import java.util.Locale

object OemBackgroundGuidance {
    fun vendorKey(manufacturer: String): String? = when (manufacturer.trim().lowercase(Locale.ROOT)) {
        "xiaomi", "redmi", "poco" -> "xiaomi"
        "huawei", "honor" -> "huawei"
        "oppo", "realme", "oneplus" -> "oppo"
        "vivo" -> "vivo"
        "samsung" -> "samsung"
        else -> null
    }

    // Samsung's Unrestricted setting is already covered by the battery step.
    fun matches(manufacturer: String): Boolean = vendorKey(manufacturer)?.let { it != "samsung" } == true

    // Keep component selection independent of Android so plain JVM tests can verify order.
    internal fun preferredComponents(manufacturer: String): List<Pair<String, String>> =
        when (vendorKey(manufacturer)) {
            "xiaomi" -> listOf(
                "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
                "com.miui.powerkeeper" to "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
            )
            "huawei" -> listOf(
                "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            )
            "oppo" -> listOf(
                "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                "com.oplus.battery" to "com.oplus.powermanager.fuelgaue.PowerAppsBgSettingActivity",
            )
            "vivo" -> listOf(
                "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            )
            "samsung" -> listOf(
                "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
            )
            else -> emptyList()
        }

    /**
     * The screens to try, in order: the vendor's own background screens, then Chronicle's App info, which every
     * device has and where vendors that hide their screen keep battery and background controls. Top-level Settings
     * is the navigator's last resort, for a device where App info cannot open.
     */
    fun preferredIntents(manufacturer: String, packageName: String, packageLabel: String): List<Intent> {
        val vendorScreens = preferredComponents(manufacturer).map { (owner, activity) ->
            Intent().setClassName(owner, activity).apply {
                if (owner == "com.miui.powerkeeper") {
                    putExtra("package_name", packageName)
                    putExtra("package_label", packageLabel)
                }
            }
        }
        return vendorScreens + Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
    }
}
