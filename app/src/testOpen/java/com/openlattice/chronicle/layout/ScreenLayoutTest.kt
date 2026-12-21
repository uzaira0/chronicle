package com.openlattice.chronicle.layout

import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.descendants
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.transition.TransitionManager
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.openlattice.chronicle.Enrollment
import com.openlattice.chronicle.EnrollmentScreen
import com.openlattice.chronicle.ui.awaitDashboardUi
import com.openlattice.chronicle.LocalStoreRecoveryActivity
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.PermissionActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.ServerEnrollmentActivity
import com.openlattice.chronicle.StudyDisclosureActivity
import com.openlattice.chronicle.UserIdentificationActivity
import com.openlattice.chronicle.services.upload.SilenceForm
import com.openlattice.chronicle.collection.state.StudyPhoneSettings
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.SilenceFormActivity
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionOrientationActivity
import com.openlattice.chronicle.collection.state.ConsentPlan
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.notifications.NotificationPermissionActivity
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.insertOwnedDay
import com.openlattice.chronicle.storage.LocalStoreRecoveryReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import java.util.Locale

/**
 * Every participant-facing screen, on the device and text extremes Android allows: small and
 * large screens, landscape, font scale up to 2.0, long (Spanish, en-XA pseudo) and RTL text,
 * dark theme, with real status/navigation bar and camera-cutout insets. A screen passes only
 * when no text is cut off, no view spills out of its parent, nothing interactive sits under a
 * system bar, and Google's Accessibility Test Framework reports no errors.
 *
 * `testOpenDebugUnitTest` runs the checks. `recordRoborazziOpenDebug` / `verifyRoborazziOpenDebug`
 * record / compare the reference screenshots in src/testOpen/screenshots (SDK 36, [GOLDEN] set).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 36])
class ScreenLayoutTest(
    private val screen: Screen,
    private val device: Device,
    private val locale: String,
) {
    // The server history date is visible in the reference screenshots.
    private val historyDay = if (screen == Screen.SERVER_DETAILS) "2026-12-18" else java.time.LocalDate.now().toString()
    private val content = ScreenContentChecks(screen, device, locale, historyDay)

    enum class Screen(val enrolled: Boolean = true) {
        OVERVIEW, OVERVIEW_ATTENTION, UPLOADS, UPLOADS_FAILED, UPLOADS_DETAILS, DATA_SHARING, DATA_SHARING_WAITING, SETTINGS, SERVER_DETAILS,
        ENROLLMENT(enrolled = false), ENROLLMENT_WAITING(enrolled = false), ENROLLMENT_DONE,
        STUDY_DISCLOSURE(enrolled = false), CONSENT(enrolled = false), CONSENT_OPTIONAL(enrolled = false),
        USAGE_PERMISSION, NOTIFICATION_PERMISSION, USER_IDENTIFICATION, SILENCE_FORM,
        LOCAL_STORE_RECOVERY(enrolled = false),
    }

    /** [bars] = status/nav/cutout insets in dp (left, top, right, bottom). */
    enum class Device(val qualifiers: String, val fontScale: Float, val bars: IntArray) {
        COMPACT("w360dp-h800dp-port-xhdpi", 1f, intArrayOf(0, 24, 0, 48)),
        TABLET_NORMAL("sw800dp-w800dp-h1280dp-port-xhdpi", 1f, intArrayOf(0, 24, 0, 48)),
        TABLET_MAX("sw800dp-w800dp-h1280dp-port-xhdpi", 2f, intArrayOf(0, 24, 0, 48)),
        PHONE("w411dp-h891dp-port-xxhdpi", 1.0f, intArrayOf(0, 24, 0, 48)),
        SMALL_HUGE_FONT("w320dp-h568dp-port-xhdpi", 2.0f, intArrayOf(0, 24, 0, 48)),
        LANDSCAPE_LARGE_FONT("w891dp-h411dp-land-xxhdpi", 1.3f, intArrayOf(32, 24, 48, 0)),
        TABLET("sw800dp-w800dp-h1280dp-port-xhdpi", 1.3f, intArrayOf(0, 24, 0, 48)),
        TABLET_LANDSCAPE("sw800dp-w1280dp-h800dp-land-xhdpi", 1.3f, intArrayOf(0, 24, 0, 48)),
        PHONE_DARK("w411dp-h891dp-port-night-xxhdpi", 1.0f, intArrayOf(0, 24, 0, 48)),
    }

    @Test
    fun screenFitsEveryDevice() {
        // Below Android 13 there is no runtime notification permission; the screen closes itself.
        assumeTrue(screen != Screen.NOTIFICATION_PERMISSION || Build.VERSION.SDK_INT >= 33)
        val sourceCheckCase = screen == Screen.OVERVIEW && device == Device.COMPACT
        if (sourceCheckCase && locale == "en" && Build.VERSION.SDK_INT == 36) checkScreenSources()
        val context = ApplicationProvider.getApplicationContext<Context>()
        RuntimeEnvironment.setQualifiers("$locale-${device.qualifiers}")
        RuntimeEnvironment.setFontScale(device.fontScale)
        AuditStores.install(context, screen.enrolled)
        prepareScreenState(context)

        ActivityScenario.launch<Activity>(intent(context)).use { scenario ->
            openScreen(scenario)
            var issues = emptyList<String>()
            scenario.onActivity { activity -> issues = checkScreen(activity) }
            assertTrue(
                "$screen on $device [$locale] SDK ${Build.VERSION.SDK_INT}:\n  " + issues.joinToString("\n  "),
                issues.isEmpty(),
            )
        }
    }

    /** The stored state each screen shows: Usage Access, a due silence form, upload history, a denied permission. */
    private fun prepareScreenState(context: Context) {
        when (screen) {
            Screen.USAGE_PERMISSION, Screen.DATA_SHARING_WAITING, Screen.OVERVIEW_ATTENTION ->
                usageAccess(context, AppOpsManager.MODE_IGNORED)
            Screen.OVERVIEW -> usageAccess(context, AppOpsManager.MODE_ALLOWED)
            Screen.SILENCE_FORM -> prepareSilenceForm(context)
            Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS, Screen.SERVER_DETAILS -> prepareUploadHistory(context)
            else -> Unit
        }
        if (screen == Screen.NOTIFICATION_PERMISSION) {
            shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** A study with a 24-hour silence form; nothing sent since 18 Dec 09:00, asked about 25 hours later. */
    private fun prepareSilenceForm(context: Context) {
        StudyPhoneSettings.save(context, AndroidCollectionSettings(CollectionSettings.CURRENT_VERSION, 1, emptyMap(),
            silentAfterHours = 24))
        val silentSince = java.time.LocalDateTime.parse("2026-12-18T09:00").atZone(java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        SilenceForm.delivered(context, silentSince)
        assertTrue(SilenceForm.checkSilence(context, silentSince + Duration.ofHours(25).toMillis()))
    }

    private fun prepareUploadHistory(context: Context) {
        val db = ChronicleDb.getInstance(context)
        val server = checkNotNull(db.uploadServerDao().getConfiguredServer())
        db.uploadStatsDao().apply {
            insertOwnedDay(server, historyDay)
            incrementUsageCount(server.id, historyDay, 508)
            incrementUsageFailureCount(server.id, historyDay, 2)
            incrementBatteryCount(server.id, historyDay, 96)
        }
    }

    /** Brings the launched activity to the state the case checks. */
    private fun openScreen(scenario: ActivityScenario<Activity>) {
        if (screen == Screen.OVERVIEW_ATTENTION) {
            // Finish the automatic Data Sharing selection before switching back to Overview.
            settle(scenario, Screen.DATA_SHARING)
            scenario.onActivity { (it as MainActivity).selectTab(R.id.nav_overview) }
        }
        settle(scenario)
        scenario.onActivity {
            // Selecting a tab at launch can also leave the navigation labels between frames.
            if (it is MainActivity) {
                TransitionManager.endTransitions(it.findViewById<View>(R.id.nav_overview).parent as ViewGroup)
            }
        }
        if (screen == Screen.ENROLLMENT_WAITING) {
            scenario.onActivity {
                androidx.lifecycle.ViewModelProvider(it as Enrollment)[Enrollment.WizardState::class.java]
                    .submissionState.value = EnrollmentScreen.Submitting()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (screen == Screen.UPLOADS_DETAILS) {
            scenario.onActivity { it.findViewById<View>(R.id.uploadsDetailsButton).performClick() }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Runs every check on the shown screen; returns the geometry and accessibility issues. */
    private fun checkScreen(activity: Activity): List<String> {
        val root = activity.window.decorView
        // Before Android 15 the window keeps content clear of the bars; from 15 the app must.
        val bars = if (Build.VERSION.SDK_INT >= 35) applySystemBars(root) else Rect()
        var issues = LayoutChecks.run(root, bars) + LayoutChecks.accessibility(root,
            if (device == Device.PHONE_DARK) root.drawToBitmap() else null)
        content.check(activity, root)
        verifyGolden(root)
        issues = issues + LayoutChecks.toggleGeometry(root)
        if (screen == Screen.SETTINGS && locale in listOf("en", "es")) content.checkDialogs(activity)
        return issues
    }

    private fun checkScreenSources() {
        val main = listOf(File("src/main"), File("app/src/main")).first(File::isDirectory)
        val xml = Regex("""(?:android|app):(?:textSize|fontFamily|textStyle|padding\w*|layout_margin\w*)\s*=""")
        val kotlin = Regex("""\b(?:setPadding(?:Relative)?|setMargins|setTextSize|setTypeface)\s*\(|\b(?:textSize|typeface)\s*=""")
        val controllers = setOf(
            "OverviewFragment", "SettingsHomeFragment", "UploadsFragment", "StudyDisclosureActivity", "Enrollment",
            "LocalStoreRecoveryActivity", "CollectionOrientationActivity", "ServerEnrollmentActivity", "PermissionActivity",
            "NotificationPermissionActivity", "UserIdentificationActivity", "SilenceFormActivity",
        )
        val screens = main.resolve("res/layout").listFiles().orEmpty().filter {
            (it.name.startsWith("activity_") && it.name != "activity_main.xml") ||
                it.nameWithoutExtension in setOf("fragment_overview", "fragment_uploads", "fragment_settings_home")
        }
        val sources = main.walk().filter { it.extension == "kt" && it.nameWithoutExtension in controllers }.toList()
        assertEquals(controllers, sources.map { it.nameWithoutExtension }.toSet())
        for (file in screens + sources) {
            val pattern = if (file.extension == "xml") xml else kotlin
            val inline = file.readLines().filter(pattern::containsMatchIn)
            assertTrue("Use kit roles for ${file.name}: $inline", inline.isEmpty())
        }
    }


    private fun verifyGolden(root: View) {
        if (Build.VERSION.SDK_INT != 36) return
        if (!GOLDEN(screen, device, locale)) {
            if (System.getProperty("roborazzi.test.record") == "true" && locale in listOf("en", "es"))
                root.captureRoboImage("build/layout/$screen-$device-$locale.png")
            return
        }
        if (COMPARES_OR_RECORDS_GOLDENS) assertHostFormatsDigitsLikeTheGoldens()
        root.captureRoboImage(
            "src/testOpen/screenshots/${screen.name.lowercase()}_${device.name.lowercase()}_$locale.png",
            // Keep native rendering comparisons exact so even a changed word fails.
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f),
            ),
        )
    }


    private fun intent(context: Context): Intent = when (screen) {
        Screen.OVERVIEW, Screen.OVERVIEW_ATTENTION -> tab(context, R.id.nav_overview)
        Screen.UPLOADS, Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS -> tab(context, R.id.nav_uploads)
        Screen.DATA_SHARING, Screen.DATA_SHARING_WAITING -> tab(context, R.id.nav_data_sharing)
        Screen.SETTINGS -> tab(context, R.id.nav_settings)
        Screen.SERVER_DETAILS -> Intent(context, ServerEnrollmentActivity::class.java).putExtra(
            ServerEnrollmentActivity.EXTRA_SERVER_ID,
            checkNotNull(ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()).id,
        )
        Screen.ENROLLMENT, Screen.ENROLLMENT_WAITING, Screen.ENROLLMENT_DONE -> Intent(context, Enrollment::class.java)
        // The real disclosure: every section heading and enabled-function line from resources,
        // around the study-authored policy text of the enrollment-preview fixture.
        Screen.STUDY_DISCLOSURE -> StudyDisclosureActivity.intent(context, disclosurePreview())
        Screen.CONSENT -> CollectionOrientationActivity.intent(context, EIGHT_MODULE_PLAN)
        Screen.CONSENT_OPTIONAL -> CollectionOrientationActivity.intent(context, EIGHT_MODULE_PLAN.copy(required = emptyList()))
        Screen.USAGE_PERMISSION -> Intent(context, PermissionActivity::class.java)
        Screen.NOTIFICATION_PERMISSION -> Intent(context, NotificationPermissionActivity::class.java)
        Screen.USER_IDENTIFICATION -> Intent(context, UserIdentificationActivity::class.java)
        Screen.SILENCE_FORM -> Intent(context, SilenceFormActivity::class.java)
        Screen.LOCAL_STORE_RECOVERY ->
            LocalStoreRecoveryActivity.intent(context, LocalStoreRecoveryReason.DATABASE_OPEN_FAILED)
    }

    private fun disclosurePreview(): EnrollmentPreviewResponse {
        val json = requireNotNull(javaClass.getResource("/enrollment-preview.json")).readText()
        val preview = requireNotNull(ChronicleJson.moshi.adapter(EnrollmentPreviewResponse::class.java).fromJson(json))
        val manifest = preview.manifest
        return preview.copy(manifest = manifest.copy(participantPolicy =
            manifest.participantPolicy.copy(consentDocumentUrl = "https://research.example.org/consent")))
    }

    private fun tab(context: Context, id: Int) =
        Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_SELECT_TAB, id)

    private fun usageAccess(context: Context, mode: Int) {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            context.applicationInfo.uid,
            context.packageName,
            mode,
        )
    }

    /** Dispatches real bar/cutout insets the way the window does on a device, then re-lays out. */
    private fun applySystemBars(root: View): Rect {
        val density = root.resources.displayMetrics.density
        val px = device.bars.map { (it * density).toInt() }
        val bars = Rect(px[0], px[1], px[2], px[3])
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, bars.top, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, bars.right, bars.bottom))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(bars.left, 0, 0, 0))
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, insets)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(root.left, root.top, root.right, root.bottom)
        return bars
    }

    private fun ActivityScenario<Activity>.awaitPage(ready: (Activity) -> Boolean) {
        awaitDashboardUi {
            var bound = false
            onActivity { bound = ready(it) }
            bound
        }
    }

    /** Check the current instance each time: applying a locale can recreate the activity. */
    private fun settle(scenario: ActivityScenario<Activity>, page: Screen = screen) {
        scenario.awaitPage { activity ->
            fun view(id: Int) = activity.findViewById<View>(id)
            when (page) {
                Screen.OVERVIEW, Screen.OVERVIEW_ATTENTION ->
                    view(R.id.overviewServerHealth) != null && view(R.id.overviewLastUpload) != null &&
                        view(R.id.overviewParticipantId) != null && view(R.id.overviewCollectionStatus) != null
                // Pending counts load independently of today's figures and server history.
                Screen.UPLOADS, Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS ->
                    view(R.id.uploadsRemainingLabel)?.isShown == true &&
                        (view(R.id.uploadsToday) as? ViewGroup)?.childCount?.let { it > 0 } == true &&
                        (view(R.id.uploadsHistory) as? ViewGroup)?.descendants?.any { it is TextView } == true
                Screen.DATA_SHARING, Screen.DATA_SHARING_WAITING ->
                    ((view(R.id.appUsageModuleList) as? ViewGroup)?.childCount ?: 0) > 0
                // The heading appears once the settings state (switch, device-user answer) has been rendered.
                Screen.SETTINGS -> view(R.id.openServerSettingsButton) != null && view(R.id.androidSettingsHeading)?.isShown == true
                Screen.SERVER_DETAILS -> view(R.id.statsContainer)?.isShown == true &&
                    activity.findViewById<TextView>(R.id.serverUrlText)?.text?.isNotEmpty() == true
                Screen.ENROLLMENT_DONE -> view(R.id.doneButton)?.isShown == true
                Screen.ENROLLMENT, Screen.ENROLLMENT_WAITING -> view(R.id.button)?.isEnabled == true
                Screen.USAGE_PERMISSION -> view(R.id.open_settings_btn)?.isEnabled == true
                Screen.SILENCE_FORM -> view(R.id.silence_lost_btn)?.isEnabled == true
                else -> true
            }
        }
        // Let selection and toggle animations finish so a capture never lands mid-frame.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        scenario.onActivity { it.window.decorView.jumpDrawablesToCurrentState() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    companion object {

        /** Set by the Roborazzi Gradle plugin for record, compare and verify runs. */
        private val COMPARES_OR_RECORDS_GOLDENS =
            listOf("record", "compare", "verify").any { System.getProperty("roborazzi.test.$it") == "true" }

        /**
         * Robolectric formats numbers with the host JDK (java.util.Formatter and its CLDR data), not
         * Android ICU. For ar-XB, JDK 17 and 21 give Arabic-Indic digits and JDK 25 gives Latin ones,
         * and the goldens were recorded on JDK 25 (toolchain-manifest.yaml jdk.build_runtime). On
         * another host every ar-rXB golden showing a count differs, so name the cause instead.
         */
        private fun assertHostFormatsDigitsLikeTheGoldens() {
            val digit = String.format(Locale.forLanguageTag("ar-XB"), "%d", 8)
            assertEquals(
                "screenshot goldens need host-JDK digits as recorded on JDK 25; java.version " +
                    "${System.getProperty("java.version")} formats ar-XB 8 as '$digit'. Set JAVA_HOME to JDK 25.",
                "8",
                digit,
            )
        }

        private val EIGHT_MODULE_PLAN = ConsentPlan(
            required = listOf(
                AndroidCollectionSource.USAGE_EVENTS,
                AndroidCollectionSource.DEVICE_LIFECYCLE,
                AndroidCollectionSource.USER_IDENTIFICATION,
            ),
            optional = listOf(
                AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
                AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
                AndroidCollectionSource.BATTERY,
                AndroidCollectionSource.CONNECTIVITY,
                AndroidCollectionSource.DEVICE_SETTINGS,
            ),
        )

        /** en = source text; es = Spanish; en-rXA = ~40% longer accented pseudo; ar-rXB = RTL pseudo. */
        private val LOCALES = listOf("en", "es", "en-rXA", "ar-rXB-ldrtl")

        /** Reference screenshots: every screen, but not every combination. */
        private val GOLDEN = { _: Screen, device: Device, locale: String ->
            when (device) {
                Device.COMPACT, Device.TABLET_NORMAL, Device.TABLET_MAX -> false
                Device.PHONE -> locale == "en" || locale == "ar-rXB-ldrtl"
                Device.SMALL_HUGE_FONT, Device.LANDSCAPE_LARGE_FONT, Device.TABLET, Device.TABLET_LANDSCAPE -> locale == "es"
                Device.PHONE_DARK -> locale == "en"
            }
        }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-{2}")
        fun parameters(): List<Array<Any>> =
            Screen.entries.flatMap { screen ->
                Device.entries.flatMap { device ->
                    val locales = when (device) {
                        Device.COMPACT, Device.TABLET_NORMAL, Device.TABLET_MAX -> when (screen) {
                            Screen.STUDY_DISCLOSURE, Screen.CONSENT, Screen.CONSENT_OPTIONAL, Screen.SETTINGS, Screen.USAGE_PERMISSION,
                            Screen.UPLOADS, Screen.UPLOADS_FAILED, Screen.UPLOADS_DETAILS, Screen.OVERVIEW_ATTENTION, Screen.SERVER_DETAILS,
                            Screen.DATA_SHARING, Screen.DATA_SHARING_WAITING, Screen.ENROLLMENT_WAITING, Screen.OVERVIEW -> listOf("en", "es")
                            else -> emptyList()
                        }
                        else -> LOCALES
                    }
                    locales.map { arrayOf<Any>(screen, device, it) }
                }
            }
    }
}
