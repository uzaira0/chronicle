package com.openlattice.chronicle.sensors

import android.content.res.Configuration

/**
 * The `ActivityInfo.CONFIG_*` bits in bit order, each named as the contract asks (AndroidDeviceSettingsEvent
 * .configurationChanges: the android.content.res.Configuration field that changed, such as orientation, uiMode,
 * locales). A bit that covers several fields keeps the platform's `android:configChanges` name (screenSize,
 * smallestScreenSize, layoutDirection, grammaticalGender). The values are the platform's (android-15.0.0_r1
 * ActivityInfo.java:967-1127); windowConfiguration, assetsPaths and resourcesUnused are hidden in the SDK but can
 * appear in a stored delta.
 */
private val CONFIGURATION_FIELDS: List<Pair<Int, String>> = listOf(
    0x0001 to "mcc", 0x0002 to "mnc", 0x0004 to "locales", 0x0008 to "touchscreen", 0x0010 to "keyboard",
    0x0020 to "keyboardHidden", 0x0040 to "navigation", 0x0080 to "orientation", 0x0100 to "screenLayout",
    0x0200 to "uiMode", 0x0400 to "screenSize", 0x0800 to "smallestScreenSize", 0x1000 to "densityDpi",
    0x2000 to "layoutDirection", 0x4000 to "colorMode", 0x8000 to "grammaticalGender",
    0x8000000 to "resourcesUnused", 0x10000000 to "fontWeightAdjustment", 0x20000000 to "windowConfiguration",
    0x40000000 to "fontScale", 0x80000000.toInt() to "assetsPaths",
)

/** Names of the set bits of [mask]; a bit the platform adds later is kept as its hex value rather than dropped. */
internal fun configurationFieldNames(mask: Int): List<String> {
    val known = CONFIGURATION_FIELDS.filter { (bit, _) -> mask and bit != 0 }.map { it.second }
    val rest = CONFIGURATION_FIELDS.fold(mask) { left, (bit, _) -> left and bit.inv() }
    return known + (0 until 32).map { 1 shl it }.filter { rest and it != 0 }.map { "0x%08X".format(it) }
}

/**
 * Which configuration fields a type 5 row changed. Usage stats stores each CONFIGURATION_CHANGE as the delta from the
 * previous configuration (`Configuration.generateDelta`), with undefined fields for those that stayed the same, so the
 * fields that differ from an empty configuration are the fields that changed. The first entry of a usage-stats day is
 * stored in full and therefore lists every defined field (UsageStatsService/IntervalStats).
 */
fun configurationChanges(delta: Configuration?): List<String>? =
    delta?.let { configurationFieldNames(Configuration().diff(it)) }
