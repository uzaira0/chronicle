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
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.Insets
import androidx.core.view.children
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.Enrollment
import com.openlattice.chronicle.LocalStoreRecoveryActivity
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.PermissionActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.StudyDisclosureActivity
import com.openlattice.chronicle.UserIdentificationActivity
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionOrientationActivity
import com.openlattice.chronicle.collection.state.ConsentPlan
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.notifications.NotificationPermissionActivity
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
    enum class Screen(val enrolled: Boolean = true) {
        OVERVIEW, UPLOADS, DATA_SHARING, SETTINGS,
        ENROLLMENT(enrolled = false), ENROLLMENT_DONE,
        STUDY_DISCLOSURE(enrolled = false), CONSENT(enrolled = false),
        USAGE_PERMISSION, NOTIFICATION_PERMISSION, USER_IDENTIFICATION,
        LOCAL_STORE_RECOVERY(enrolled = false),
    }

    /** [bars] = status/nav/cutout insets in dp (left, top, right, bottom). */
    enum class Device(val qualifiers: String, val fontScale: Float, val bars: IntArray) {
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
        val context = ApplicationProvider.getApplicationContext<Context>()
        RuntimeEnvironment.setQualifiers("$locale-${device.qualifiers}")
        RuntimeEnvironment.setFontScale(device.fontScale)
        AuditStores.install(context, screen.enrolled)
        if (screen == Screen.USAGE_PERMISSION) denyUsageAccess(context)
        if (screen == Screen.NOTIFICATION_PERMISSION) {
            shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        ActivityScenario.launch<Activity>(intent(context)).use { scenario ->
            settle()
            var issues = emptyList<String>()
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                // Before Android 15 the window keeps content clear of the bars; from 15 the app must.
                val bars = if (Build.VERSION.SDK_INT >= 35) applySystemBars(root) else Rect()
                issues = LayoutChecks.run(root, bars) + LayoutChecks.accessibility(root,
                    if (device == Device.PHONE_DARK) root.drawToBitmap() else null)
                checkScreenContent(activity, root)
                verifyGolden(root)
            }
            assertTrue(
                "$screen on $device [$locale] SDK ${Build.VERSION.SDK_INT}:\n  " + issues.joinToString("\n  "),
                issues.isEmpty(),
            )
        }
    }

    private fun checkScreenContent(activity: Activity, root: View) {
        if (screen == Screen.DATA_SHARING) checkSharingRows(root)
        if (screen == Screen.CONSENT && locale == "es") {
            val toolbar = root.findViewById<Toolbar>(androidx.appcompat.R.id.action_bar)
            val title = toolbar.children.filterIsInstance<TextView>().single { it.text == toolbar.title }
            assertEquals("Spanish collection setup title must fit", 0, title.layout.getEllipsisCount(0))
        }
        if (device == Device.TABLET_LANDSCAPE) {
            listOf(R.id.overviewContent, R.id.uploadsContent, R.id.settingsHomeContent, R.id.dataSharingContent)
                .mapNotNull { root.findViewById<View>(it) }
                .forEach { content -> assertTrue("Expanded content must stay within its readable column",
                    content.width <= activity.resources.getDimensionPixelSize(R.dimen.chronicle_content_max_width)) }
        }
    }

    private fun verifyGolden(root: View) {
        if (Build.VERSION.SDK_INT != 36 || !GOLDEN(screen, device, locale)) return
        if (COMPARES_OR_RECORDS_GOLDENS) assertHostFormatsDigitsLikeTheGoldens()
        root.captureRoboImage(
            "src/testOpen/screenshots/${screen.name.lowercase()}_${device.name.lowercase()}_$locale.png",
            // Keep native rendering comparisons exact so even a changed word fails.
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f),
            ),
        )
    }

    private fun checkSharingRows(root: View) {
        val context = root.context
        val allowed = listOf(R.string.ds_status_on, R.string.ds_status_required_collecting, R.string.ds_status_allowed)
            .map(context::getString)
        val unavailable = listOf(R.string.ds_status_device_unavailable, R.string.ds_sensor_unavailable)
            .map(context::getString)
        val rows = listOf(R.id.appUsageModuleList, R.id.sensorToggleList).flatMap { id ->
            root.findViewById<ViewGroup>(id).children.filterIsInstance<ViewGroup>().toList()
        }
        var checkedRows = 0
        val labeledRows = rows.mapNotNull { row ->
            val label = (row.getChildAt(0) as? TextView)?.text ?: return@mapNotNull null
            label.lineSequence().drop(1).firstOrNull()?.let { status -> Triple(row, label, status) }
        }
        for ((row, label, status) in labeledRows) {
            val toggle = row.children.filterIsInstance<MaterialSwitch>().singleOrNull()
            if (status in unavailable) assertTrue("Unavailable row has a switch: $label", toggle == null)
            if (toggle == null) continue
            checkedRows++
            assertEquals(label.toString(), status in allowed, toggle.isChecked)
        }
        assertTrue("Data Sharing has no collection switches to check", checkedRows > 0)
    }

    private fun intent(context: Context): Intent = when (screen) {
        Screen.OVERVIEW -> tab(context, R.id.nav_overview)
        Screen.UPLOADS -> tab(context, R.id.nav_uploads)
        Screen.DATA_SHARING -> tab(context, R.id.nav_data_sharing)
        Screen.SETTINGS -> tab(context, R.id.nav_settings)
        Screen.ENROLLMENT, Screen.ENROLLMENT_DONE -> Intent(context, Enrollment::class.java)
        // The real disclosure: every section heading and enabled-function line from resources,
        // around the study-authored policy text of the enrollment-preview fixture.
        Screen.STUDY_DISCLOSURE -> StudyDisclosureActivity.intent(context, disclosurePreview())
        Screen.CONSENT -> CollectionOrientationActivity.intent(context, EIGHT_MODULE_PLAN)
        Screen.USAGE_PERMISSION -> Intent(context, PermissionActivity::class.java)
        Screen.NOTIFICATION_PERMISSION -> Intent(context, NotificationPermissionActivity::class.java)
        Screen.USER_IDENTIFICATION -> Intent(context, UserIdentificationActivity::class.java)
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

    private fun denyUsageAccess(context: Context) {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            context.applicationInfo.uid,
            context.packageName,
            AppOpsManager.MODE_IGNORED,
        )
    }

    /** Dispatches real bar/cutout insets the way the window does on a device, then re-lays out. */
    private fun applySystemBars(root: View): Rect {
        val density = root.resources.displayMetrics.density
        val (l, t, r, b) = device.bars.map { (it * density).toInt() }
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, t, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, r, b))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(l, 0, 0, 0))
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, insets)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(root.left, root.top, root.right, root.bottom)
        return Rect(l, t, r, b)
    }

    /** Lets coroutine/IO-backed screens fill their text before measuring. */
    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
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
                AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
            ),
            optional = listOf(
                AndroidCollectionSource.USER_IDENTIFICATION,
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
                Device.PHONE -> locale == "en" || locale == "ar-rXB-ldrtl"
                Device.SMALL_HUGE_FONT, Device.LANDSCAPE_LARGE_FONT, Device.TABLET, Device.TABLET_LANDSCAPE -> locale == "es"
                Device.PHONE_DARK -> locale == "en"
            }
        }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}-{2}")
        fun parameters(): List<Array<Any>> =
            Screen.entries.flatMap { screen ->
                Device.entries.flatMap { device -> LOCALES.map { arrayOf<Any>(screen, device, it) } }
            }
    }
}
