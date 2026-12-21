package com.openlattice.chronicle.release

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.res.Configuration
import android.os.PersistableBundle
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.usageAccessMessage
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.state.CollectionConsentCopy
import com.openlattice.chronicle.collection.state.StudyPhoneSettings
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.state.admitsUsageEvent
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.sensors.UsageEventsChronicleSensor
import java.util.TreeMap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowUsageStatsManager

/** Keep the disclosed App Usage events aligned with the rows admitted to the upload queue. */
@RunWith(RobolectricTestRunner::class)
class UsageEventDisclosureContractTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @After fun tearDown() { EnrollmentTestStores.prefs = null }

    @Test fun everyUsageEventTheSensorUploadsIsDisclosed() {
        EnrollmentTestStores.prefs = app.getSharedPreferences("usage-disclosure-test", Context.MODE_PRIVATE)
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        val now = System.currentTimeMillis()
        // Every platform event type through APP_COMPONENT_USED (31), hidden ones such as NOTIFICATION_SEEN (10) included.
        val types = 0..31
        types.forEach { type ->
            shadowOf(app.getSystemService(UsageStatsManager::class.java)).addEvent(ShadowUsageStatsManager.EventBuilder
                .buildEvent().setPackage("example.app").setEventType(type).setTimeStamp(now - 1_000 + type)
                // Payloads some types must carry to cross the platform parcel; the sensor reads none of them.
                .setConfiguration(Configuration()).setShortcutId("shortcut").setExtras(PersistableBundle()).build())
        }
        val appOnly = UsageEventsChronicleSensor(app).poll(now - 2_000, now, TreeMap())!!
            .filterIsInstance<ExtractedUsageEvent>()
            .filter { admitsUsageEvent(it.eventType, it.timestamp.toInstant().toEpochMilli(), emptyMap()) }
        // App Usage's types in the contract's section 2 table; 5, 10, 12, 15-18 and 26-29 belong to other types.
        assertEquals(listOf(0, 1, 2, 3, 4, 6, 7, 8, 9, 11, 13, 14, 19, 20, 21, 22, 23, 24, 25, 30, 31), appOnly.map { it.eventType })
        val uploaded = appOnly.map { it.interactionType }
        val names = uploaded.filterNot { it == "None" || it.startsWith("Unknown importance:") }.distinct()
        // Type 0 (None) is App Usage's too but names no event; every other uploaded type has a name.
        assertEquals(uploaded.distinct() - "None", names)
        val disclosures = mapOf(
            "privacy policy" to app.getString(R.string.platform_privacy_policy_full),
            "data safety" to checkNotNull(javaClass.getResourceAsStream("/data-safety.md")).bufferedReader().use { it.readText() },
        )
        disclosures.forEach { (where, text) ->
            names.forEach { assertTrue("$where must name $it", it in text) }
            // Unknown types are not stored (contract 19 Dec), so no text promises them.
            assertFalse("$where must not promise unnamed event types", "any other event type by its number" in text)
        }
        // The data-choice step says the same in plain words: every uploaded label belongs to one bullet, and that
        // bullet says it. A label with no bullet (a new Android event type) fails here until the step covers it.
        val bullets = app.resources.getStringArray(R.array.consent_usage_events_collects).toList()
        assertEquals(bullets.toString(), PLAIN_BULLETS.size, bullets.size)
        PLAIN_BULLETS.forEachIndexed { index, phrases ->
            phrases.forEach { assertTrue("usage consent bullet $index must say '$it': ${bullets[index]}", it in bullets[index]) }
        }
        assertEquals(setOf(0, 1, 2, 3), names.map { BULLET_OF_LABEL.getValue(it) }.toSet())
        // Each type is its own consent: no bullet makes one type depend on App Usage, and since Android 11 Chronicle
        // receives no Shortcut Invocation entries, so no bullet promises shortcuts (fact check 19 Dec, row 8).
        val consent = listOf(R.array.consent_usage_events_collects, R.array.consent_device_lifecycle_collects,
            R.array.consent_device_settings_collects, R.array.consent_in_app_activity_class_collects)
            .flatMap { app.resources.getStringArray(it).toList() }
        consent.forEach { assertFalse(it, "also allow App Usage" in it || "shortcut" in it.lowercase()) }
        // In-App Sections records only the name of the section of an app, never what is on the screen.
        val inApp = app.resources.getStringArray(R.array.consent_in_app_activity_class_collects)
        assertEquals(2, inApp.size)
        assertTrue(inApp[0], "name of the section" in inApp[0])
        assertTrue("never" in app.resources.getStringArray(R.array.consent_in_app_activity_class_not_collects).first())
        names.forEach { assertTrue("no plain-language usage consent bullet covers $it", it in BULLET_OF_LABEL) }
        bullets.forEach { bullet -> names.forEach { assertFalse("usage consent shows the Android name $it", it in bullet) } }
    }

    @Test fun originalUsageExplainsTheExtraEventsBeforeConsentAndAtUsageAccess() {
        val usage = AndroidCollectionSource.USAGE_EVENTS
        for (language in listOf("en", "es-CL")) {
            val context = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })
            val copy = CollectionConsentCopy.consentTemplate(context, usage, emptySet(), originalChronicle = true)
            assertTrue(context.getString(R.string.consent_original_usage_collects_3) in copy.whatItCollects)
            assertFalse(context.getString(R.string.consent_usage_events_collects_4) in copy.whatItCollects)
            assertTrue(context.getString(R.string.consent_notifications_not_collects_1) in copy.whatItDoesNotCollect)
            val basic = context.usageAccessMessage(listOf(usage)).toString()
            try {
                assertTrue(StudyPhoneSettings.save(app, AndroidCollectionSettings(
                    CollectionSettings.CURRENT_VERSION, 1, emptyMap(), originalChronicle = true)))
                val original = context.usageAccessMessage(listOf(usage)).toString()
                val withoutApps = context.usageAccessMessage(listOf(AndroidCollectionSource.APP_NETWORK_USAGE))
                for (id in listOf(R.string.usage_access_notifications, R.string.usage_access_settings,
                    R.string.usage_access_system_events)) {
                    assertTrue(context.getString(id) in original)
                    assertFalse(context.getString(id) in basic)
                    assertFalse(context.getString(id) in withoutApps)
                }
            } finally {
                StudyPhoneSettings.clear(app)
            }
        }
    }

    @Test fun usageAccessExplainsOnlyAllowedSourcesWithoutRepeatingConsent() {
        for (language in listOf("en", "es")) {
            val context = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })
            val plain = context.resources.getStringArray(R.array.consent_usage_events_collects)
            assertEquals(PLAIN_BULLETS.size, plain.size)
            val basic = context.usageAccessMessage(listOf(AndroidCollectionSource.USAGE_EVENTS)).toString()
            assertEquals(3, basic.split("\n\n").size)
            assertTrue(context.getString(R.string.usage_access_disclosure_body) in basic)
            assertFalse(plain.any { it in basic })
            for ((source, label) in listOf(
                AndroidCollectionSource.APP_NETWORK_USAGE to R.string.usage_access_network,
                AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS to R.string.usage_access_screens,
            )) {
                assertFalse(context.getString(label) in basic)
                val extra = context.usageAccessMessage(listOf(AndroidCollectionSource.USAGE_EVENTS, source))
                assertTrue(context.getString(label) in extra)
                assertFalse(context.getString(R.string.usage_access_apps) in context.usageAccessMessage(listOf(source)))
            }
        }
    }

    private companion object {
        /** What each plain-language bullet of the usage data-choice step must say, in order. */
        val PLAIN_BULLETS = listOf(
            listOf("apps you open", "how long"),
            listOf("ongoing background work", "playing music", "giving directions"),
            // User Interaction (7) is notification actions, widget taps and media controls, not taps inside apps;
            // Chooser Action (9) is the app picked in the Share menu.
            listOf("notification", "widgets", "media controls", "Share menu"),
            listOf("often Android expects"),
        )

        /** Each App Usage-only label maps to a participant-facing bullet. */
        val BULLET_OF_LABEL = mapOf(
            "Activity Resumed" to 0, "Activity Paused" to 0, "Activity Stopped" to 0,
            "Activity Destroyed" to 0, "End of Day" to 0, "Continue Previous Day" to 0, "Flush to Disk" to 0,
            "Foreground Service Start" to 1, "Foreground Service Stop" to 1,
            "Continuing Foreground Service" to 1, "Rollover Foreground Service" to 1,
            // Android names a system UI tap, a notification action, a widget tap or a shortcut a user interaction.
            "System Interaction" to 2, "User Interaction" to 2, "Shortcut Invocation" to 2, "Chooser Action" to 2,
            "Locus ID Set" to 0,
            "Standby Bucket Changed" to 3, "Slice Pinned Priv" to 3, "Slice Pinned App" to 3, "App Component Used" to 3,
        )
    }

    @Test fun thePlayListingNamesEachDataTypeWithoutShortcuts() {
        val listing = checkNotNull(javaClass.getResourceAsStream("/listing.md")).bufferedReader().use { it.readText() }
            .replace(Regex("\\s+"), " ")
        val collected = listing.substringAfter("WHAT A STUDY CAN COLLECT").substringBefore("NOT COLLECTED")
        val excluded = listing.substringAfter("NOT COLLECTED").substringBefore("To withdraw")
        listOf("App Usage:", "In-App Sections:", "System Events:", "Notifications:", "Shared Device Use:", "Settings History",
            "Connection Status", "ongoing background work").forEach {
            assertTrue(collected, it in collected)
            assertFalse(excluded, it in excluded)
        }
        assertFalse(collected, "shortcut" in collected.lowercase())
        assertTrue(collected, "never what is on the screen" in collected)
        assertFalse(excluded, "notification views and interruptions" in excluded || "Health Connect" in excluded)
    }
}
