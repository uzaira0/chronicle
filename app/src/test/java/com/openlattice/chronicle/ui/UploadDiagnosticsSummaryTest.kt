package com.openlattice.chronicle.ui

import android.content.Context
import android.app.AppOpsManager
import android.content.res.Configuration
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.services.upload.AuxiliaryPendingUploadCounts
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.RECORD_ONLY_ISSUES
import com.openlattice.chronicle.services.upload.LocalUploadIssueBucket
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.PendingUploadCounts
import com.openlattice.chronicle.services.upload.RestrictedPendingUploadCounts
import com.openlattice.chronicle.services.upload.UploadDestinationIssue
import com.openlattice.chronicle.services.upload.UploadFailureIssue
import com.openlattice.chronicle.services.upload.UploadTodaySummary
import com.openlattice.chronicle.services.upload.UploadFailureCounts
import com.openlattice.chronicle.services.upload.UploadSuccessCounts
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.uploadStatDay
import com.openlattice.chronicle.utils.Utils
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import com.openlattice.chronicle.PlatformPolicyActivity
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class UploadDiagnosticsSummaryTest {
    private fun LinearLayout.words() = descendants.filterIsInstance<TextView>().map { it.text.toString() }
        .filter(String::isNotBlank).joinToString(" ")

    @Test
    fun unresolvedCutoffIsVisibleEvenWhenNoOtherCaptureIsHeld() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(context.getString(R.string.uploads_held_captures, 0, 0, 0, 1),
            renderHeldCaptures(context, mapOf("CUTOFF_UNRESOLVED" to 1)))
    }

    @get:Rule val workManagerRule = WorkManagerRule()

    private fun shown(restricted: Boolean) = buildSet {
        add(R.string.kind_usage)
        add(R.string.kind_battery)
        if (restricted) add(R.string.uploads_pending_sensors)
    }

    @Test fun eachStudySourceControlsOnlyItsOwnUploadKind() {
        val expected = run {
            mapOf(
                AndroidCollectionSource.USAGE_EVENTS to R.string.kind_usage,
                AndroidCollectionSource.DEVICE_LIFECYCLE to R.string.kind_system_events,
                AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS to R.string.kind_in_app_sections,
                AndroidCollectionSource.NOTIFICATIONS to R.string.kind_usage_notifications,
                AndroidCollectionSource.BATTERY to R.string.kind_battery,
                AndroidCollectionSource.CONNECTIVITY to R.string.kind_connectivity,
                AndroidCollectionSource.DEVICE_SETTINGS to R.string.kind_settings,
                AndroidCollectionSource.APP_NETWORK_USAGE to R.string.uploads_pending_app_network,
                AndroidCollectionSource.USER_IDENTIFICATION to R.string.local_labels,
                AndroidCollectionSource.ACCESSIBILITY_INTERACTION to R.string.kind_interactions,
                AndroidCollectionSource.AUDIO_ACTIVITY to R.string.kind_audio,
                AndroidCollectionSource.AUDIO_CONTENT to R.string.kind_media,
                AndroidCollectionSource.NOTIFICATION_ACTIVITY to R.string.kind_notifications,
                AndroidCollectionSource.SLEEP_SEGMENTS to R.string.kind_sleep,
                AndroidCollectionSource.ACTIVITY_RECOGNITION to R.string.kind_activity,
                AndroidCollectionSource.HEALTH_CONNECT to R.string.kind_health,
            )
        }
        assertTrue(studyUploadKinds(emptySet()).isEmpty())
        for ((source, kind) in expected) {
            // Each type is its own upload kind (contract 19 Dec); Shared Device Use also shows its saved answers.
            val kinds = if (source == AndroidCollectionSource.USER_IDENTIFICATION) setOf(kind, R.string.kind_shared_device_use)
                else setOf(kind)
            assertEquals(kinds, studyUploadKinds(setOf(source)))
        }
        for (sensor in SENSOR_SOURCES)
            assertEquals(setOf(R.string.uploads_pending_sensors), studyUploadKinds(setOf(sensor)))
    }

    @Test fun disabledKindsStayVisibleWhileThereAreFigures() {
        val day = UploadTodaySummary(UploadSuccessCounts(0, 0, 0), UploadFailureCounts(0, 1, 0))
        val server = UploadServerSummary(1, "Study", "https://localhost", true, "Healthy", null,
            listOf(UploadDay("2026-08-22", day)), batteryItemsUploaded = 1)
        assertEquals(setOf(R.string.kind_battery, R.string.uploads_pending_sensors),
            visibleUploadKinds(emptySet(), null, null, listOf(server)))
        assertEquals(setOf(R.string.uploads_pending_sensors), visibleUploadKinds(emptySet(), null, day, emptyList()))
        assertTrue(visibleUploadKinds(emptySet(), null, null, emptyList()).isEmpty())
    }

    @Test
    fun pendingBreakdownPreservesCountsAndDistributionVisibility() {
        val pending = PendingUploadCounts(
            usageAndLifecycle = 1,
            sensorSamples = 2,
            batterySamples = 3,
            localParticipantLabels = 4,
            auxiliary = AuxiliaryPendingUploadCounts(
                connectivityState = 5,
                appNetworkUsage = 6,
                deviceSettings = 7,
                restricted = RestrictedPendingUploadCounts(
                    interactionEvents = 8,
                    audioActivity = 9,
                    audioContent = 10,
                    notificationActivity = 11,
                    sleep = 12,
                    activityRecognition = 13,
                    healthMetrics = 14,
                ),
            ),
        )
        val panel = LinearLayout(ApplicationProvider.getApplicationContext<Context>())
        panel.pendingBreakdown(pending, emptySet())
        val text = panel.words()
        for (row in listOf("App Usage 1", "Sensors 2", "Battery 3",
            "Device-user answers kept on this device: 4.", "Connection Status 5",
            "App Network Usage 6", "Settings History 7", "Interaction Events 8")) assertTrue(text, row in text)
        val zero = PendingUploadCounts(0, 0, 0, AuxiliaryPendingUploadCounts(0, 0, 0), 0)
        panel.pendingBreakdown(zero, emptySet())
        assertTrue(panel.words().isBlank())
        panel.pendingBreakdown(zero, setOf(R.string.kind_battery, R.string.local_labels))
        assertTrue("Battery 0" in panel.words() && "Device-user answers kept on this device: 0" in panel.words())
        assertFalse("Sensors" in panel.words())
    }

    @Test
    fun recoveredFailureRemainsVisibleInCumulativeAndRecentLocalHistory() {
        val counts = UploadTodaySummary(UploadSuccessCounts(12, 9, 2), UploadFailureCounts(1, 4, 0))
        val server = UploadServerSummary(
            id = 1L, name = "Example study server", url = "https://study.example.org", enabled = true,
            healthLabel = "Healthy", lastSuccess = "Aug 22, 12:00 PM",
            history = listOf(UploadDay("2026-08-22", counts)),
            usageItemsUploaded = 120, usageFailedAttempts = 7, batteryItemsUploaded = 13,
        )
        for (restricted in listOf(false, true)) {
            val panel = LinearLayout(ApplicationProvider.getApplicationContext<Context>())
            panel.serverHistory(server, shown(restricted))
            val text = panel.words()
            assertTrue(text, "Example study server" in text && "Healthy" in text)
            assertTrue(text, "App Usage 120 Delivered Items 7 Failed Attempts" in text)
            assertTrue(text, "Battery 13 Delivered Items 0 Failed Attempts" in text)
            assertTrue(text, "App Usage Delivered Items Failed Attempts Aug 22, 2026 12 1" in text)
            assertTrue(text, "Battery Delivered Items Failed Attempts Aug 22, 2026 2 0" in text)
            assertEquals(restricted, "Sensors Delivered Items Failed Attempts Aug 22, 2026 9 4" in text)
            assertEquals(restricted, "Sensors" in text)
        }
    }

    @Test
    fun destinationDayUsesTheSelectedSpanishLocale() {
        val locale = Locale.forLanguageTag("es-CL")
        val app = ApplicationProvider.getApplicationContext<Context>()
        val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) })
        val line = renderLocalUploadIssues(listOf(diagnosticBucket), context.copyResolver(), emptySet(), emptySet(), locale)
        val date = uploadStatDay(java.time.LocalDate.of(2026, 10, 17), locale)
        assertTrue(line, "$date: Uso de aplicaciones y eventos del sistema" in line)
    }

    @Test
    fun recoveredDestinationFailureRendersOnlyClosedRedactedFields() {
        val rendered = renderLocalUploadIssues(
            listOf(
                LocalUploadIssueBucket(
                    day = "2026-08-22",
                    moduleFamily = LocalUploadModuleFamily.USAGE_LIFECYCLE.name,
                    issue = UploadDestinationIssue.DESTINATION_NONCANONICAL.name,
                    count = 2,
                ),
            ),
            ApplicationProvider.getApplicationContext<Context>().copyResolver(),
            missingNow = emptySet(), requiredNow = emptySet(),
        )

        assertTrue(rendered.contains("Aug 22, 2026: App Usage and System Events"))
        assertTrue(rendered.contains("destination address rejected (2)"))
        listOf("participant", "api-key", "https://", "Exception").forEach { forbidden ->
            assertFalse(rendered.contains(forbidden, ignoreCase = true))
        }
    }

    @Test
    fun everyModuleFamilyRendersItsResourceLabel() {
        val labels = mapOf(
            LocalUploadModuleFamily.USAGE_LIFECYCLE to R.string.kind_usage_family,
            LocalUploadModuleFamily.BATTERY to R.string.uploads_issue_family_battery,
            LocalUploadModuleFamily.DEVICE_TELEMETRY to R.string.uploads_issue_family_device,
            LocalUploadModuleFamily.SENSOR to R.string.uploads_issue_family_sensor,
            LocalUploadModuleFamily.APP_RUNTIME to R.string.uploads_issue_family_app_runtime,
            LocalUploadModuleFamily.INTERACTION to R.string.uploads_issue_family_interaction,
            LocalUploadModuleFamily.AUDIO_ACTIVITY to R.string.uploads_issue_family_audio_activity,
            LocalUploadModuleFamily.AUDIO_CONTENT to R.string.uploads_issue_family_audio_content,
            LocalUploadModuleFamily.NOTIFICATION to R.string.uploads_issue_family_notification,
            LocalUploadModuleFamily.SLEEP to R.string.uploads_issue_family_sleep,
            LocalUploadModuleFamily.ACTIVITY_RECOGNITION to R.string.uploads_issue_family_activity_recognition,
            LocalUploadModuleFamily.HEALTH to R.string.uploads_issue_family_health,
            LocalUploadModuleFamily.CONNECTIVITY to R.string.uploads_issue_family_connectivity,
            LocalUploadModuleFamily.APP_NETWORK to R.string.uploads_issue_family_app_network,
            LocalUploadModuleFamily.DEVICE_SETTINGS to R.string.uploads_issue_family_device_settings,
            LocalUploadModuleFamily.LOCAL_STORE to R.string.uploads_issue_family_local_store,
            LocalUploadModuleFamily.SHARED_DEVICE_USE to R.string.kind_shared_device_use,
        )
        assertEquals(LocalUploadModuleFamily.entries.toSet(), labels.keys)
        labels.forEach { (family, resource) ->
            assertDiagnosticLabels(diagnosticBucket.copy(moduleFamily = family.name), resource,
                R.string.uploads_issue_destination_missing)
        }
    }

    @Test
    fun everyIssueRendersItsResourceLabel() {
        val labels = mapOf<Enum<*>, Int>(
            UploadDestinationIssue.DESTINATION_MISSING to R.string.uploads_issue_destination_missing,
            UploadDestinationIssue.DESTINATION_IDENTITY_MISMATCH to R.string.uploads_issue_identity_mismatch,
            UploadDestinationIssue.DESTINATION_SOURCE_DEVICE_MISSING to R.string.uploads_issue_source_device_missing,
            UploadDestinationIssue.DESTINATION_SETUP_INCOMPLETE to R.string.uploads_issue_setup_incomplete,
            UploadDestinationIssue.DESTINATION_DISABLED to R.string.uploads_issue_disabled,
            UploadDestinationIssue.DESTINATION_NONCANONICAL to R.string.uploads_issue_noncanonical,
            UploadDestinationIssue.DESTINATION_CREDENTIAL_INCOMPLETE to R.string.uploads_issue_credential_incomplete,
            LocalOperationalIssue.APP_CRASH to R.string.uploads_issue_app_crash,
            LocalOperationalIssue.APP_CRASH_NATIVE to R.string.uploads_issue_app_crash_native,
            LocalOperationalIssue.APP_ANR to R.string.uploads_issue_app_anr,
            LocalOperationalIssue.SAMPLE_QUARANTINED to R.string.uploads_issue_sample_quarantined,
            LocalOperationalIssue.LOCAL_BUFFER_OVERFLOW to R.string.uploads_issue_local_buffer_overflow,
            LocalOperationalIssue.LOCAL_REQUEUE_OVERFLOW to R.string.uploads_issue_local_requeue_overflow,
            LocalOperationalIssue.LOCAL_WRITE_FAILED to R.string.uploads_issue_local_write_failed,
            LocalOperationalIssue.LOCAL_SHUTDOWN_DROPPED to R.string.uploads_issue_local_shutdown_dropped,
            LocalOperationalIssue.COLLECTION_GATE_DROPPED to R.string.uploads_issue_collection_gate_dropped,
            LocalOperationalIssue.MODULE_POLICY_ERASED to R.string.uploads_issue_module_policy_erased,
            LocalOperationalIssue.DIRECT_BOOT_CAPACITY_DROPPED to R.string.uploads_issue_direct_boot_capacity_dropped,
            LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD to R.string.uploads_issue_direct_boot_corrupt_record,
            LocalOperationalIssue.COLLECTION_PAUSED_STORAGE to R.string.uploads_issue_collection_paused_storage,
            LocalOperationalIssue.COLLECTION_ACCESS_MISSING to R.string.uploads_issue_collection_access_missing,
            LocalOperationalIssue.USAGE_HISTORY_EXPIRED to R.string.uploads_issue_usage_history_expired,
            UploadFailureIssue.HTTP_SERVER_ERROR to R.string.uploads_issue_http_server_error,
            UploadFailureIssue.HTTP_CLIENT_ERROR to R.string.uploads_issue_http_client_error,
            UploadFailureIssue.TIMEOUT to R.string.uploads_issue_timeout,
            UploadFailureIssue.DNS_FAILURE to R.string.uploads_issue_dns_failure,
            UploadFailureIssue.TLS_FAILURE to R.string.uploads_issue_tls_failure,
            UploadFailureIssue.CONNECTION_FAILURE to R.string.uploads_issue_connection_failure,
            UploadFailureIssue.UPLOAD_FAILURE to R.string.uploads_issue_upload_failure,
        )
        assertEquals((UploadDestinationIssue.entries + LocalOperationalIssue.entries.filter {
                it.name !in RECORD_ONLY_ISSUES } + UploadFailureIssue.entries).toSet(),
            labels.keys)
        // An access-loss line also says whether the access is missing now; accessLossLines... covers its label.
        labels.filterKeys { it != LocalOperationalIssue.COLLECTION_ACCESS_MISSING }.forEach { (issue, resource) ->
            assertDiagnosticLabels(diagnosticBucket.copy(issue = issue.name), R.string.kind_usage_family, resource)
        }
    }

    @Test
    fun unrecognizedDiagnosticsRenderUnknownResourcesWithoutExposingStoredValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (unrecognized in listOf("unrecognized-private-input", "", "usage_lifecycle", " TIMEOUT ")) {
            val bucket = diagnosticBucket.copy(moduleFamily = unrecognized, issue = unrecognized)
            assertDiagnosticLabels(bucket, R.string.uploads_issue_family_unknown, R.string.uploads_issue_unknown)
            val rendered = renderLocalUploadIssues(listOf(bucket), context.copyResolver(), missingNow = emptySet(), requiredNow = emptySet())
            if (unrecognized.isNotEmpty()) assertFalse(rendered.contains(unrecognized))
        }
    }

    private val diagnosticBucket = LocalUploadIssueBucket(
        day = "2026-10-17",
        moduleFamily = LocalUploadModuleFamily.USAGE_LIFECYCLE.name,
        issue = UploadDestinationIssue.DESTINATION_MISSING.name,
        count = 1,
    )

    private fun assertDiagnosticLabels(bucket: LocalUploadIssueBucket, familyResource: Int, issueResource: Int) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (overridesEnabled in listOf(false, true)) {
            val copy: CopyResolver = { id, args ->
                val text = context.getString(id, *args)
                if (overridesEnabled && (id == familyResource || id == issueResource)) "[$text]" else text
            }
            val rendered = renderLocalUploadIssues(listOf(bucket), copy, missingNow = emptySet(), requiredNow = emptySet())
            val family = copy(familyResource, emptyArray())
            val issue = copy(issueResource, emptyArray())
            val line = context.getString(R.string.uploads_issue_line, "Oct 17, 2026", family, issue, bucket.count)
            assertEquals(context.getString(R.string.uploads_issues_header, line), rendered)
            if (familyResource != R.string.uploads_issue_family_unknown && issueResource != R.string.uploads_issue_unknown) {
                assertFalse(rendered.contains(context.getString(R.string.uploads_issue_family_unknown)))
                assertFalse(rendered.contains(context.getString(R.string.uploads_issue_unknown)))
            }
        }
    }

    /**
     * A past access loss reads as the present state for seven days unless the line says whether the access is missing
     * now (the current PermissionStatus) or was missing earlier and is granted now, with the last time it was seen.
     */
    @Test
    fun accessLossLinesSayWhetherTheAccessIsMissingNowAndWhenItWasLastSeen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val lastSeen = "2026-10-17T15:30:00Z"
        val loss = diagnosticBucket.copy(issue = LocalOperationalIssue.COLLECTION_ACCESS_MISSING.name, count = 2,
            firstOccurredAt = "2026-10-17T08:00:00Z", lastOccurredAt = lastSeen)
        val missingNow = context.getString(R.string.uploads_access_missing_now)
        val grantedNow = context.getString(R.string.uploads_access_granted_now)
        for (missing in listOf(emptySet(), setOf(LocalUploadModuleFamily.SENSOR), setOf(LocalUploadModuleFamily.USAGE_LIFECYCLE))) {
            val rendered = renderLocalUploadIssues(listOf(loss), context.copyResolver(), missingNow = missing,
                requiredNow = setOf(LocalUploadModuleFamily.USAGE_LIFECYCLE))
            val stillMissing = LocalUploadModuleFamily.USAGE_LIFECYCLE in missing
            assertTrue(rendered, rendered.contains("App Usage and System Events"))
            assertTrue(rendered, rendered.contains(context.getString(R.string.uploads_issue_collection_access_missing) + " (2)"))
            assertTrue(rendered, rendered.contains(Utils.formatAsMediumDateTime(lastSeen)))
            assertEquals(rendered, stillMissing, rendered.contains(missingNow))
            assertEquals(rendered, !stillMissing, rendered.contains(grantedNow))
        }
    }

    @Test
    fun aPastLossForInactiveDataTypesDoesNotClaimThatAndroidGrantedTheAccess() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AuditStores.install(context, enrolled = true)
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            context.applicationInfo.uid, context.packageName, AppOpsManager.MODE_IGNORED)
        onPersistenceWorker {
            LocalUploadDiagnosticsStore.of(context).recordOperational(LocalUploadModuleFamily.USAGE_LIFECYCLE,
                LocalOperationalIssue.COLLECTION_ACCESS_MISSING)
            val modules = ChronicleDb.getInstance(context).collectionModuleStateDao()
            listOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS).forEach { module ->
                modules.upsert(checkNotNull(modules.get(module.id)).copy(serverEnabled = false))
            }
        }
        val fragment = UploadsFragment()
        withHostedFragment(fragment) {
            val view = fragment.requireView()
            view.findViewById<View>(R.id.uploadsDetailsButton).performClick()
            val history = view.findViewById<LinearLayout>(R.id.uploadsHistory)
            awaitDashboardUi { history.words().contains(context.getString(R.string.uploads_issue_collection_access_missing)) }
            assertFalse(history.words().contains(context.getString(R.string.uploads_access_granted_now)))
        }
    }

    @Test
    fun uploadsSummaryHidesZerosAndMovesPerSourceFiguresIntoDetails() {
        Robolectric.buildActivity(PlatformPolicyActivity::class.java).setup().use { host ->
            val context = host.get()
            val page = context.layoutInflater.inflate(R.layout.fragment_uploads, null)
            val last = page.findViewById<LinearLayout>(R.id.uploadsAtAGlance)
            val detail = page.findViewById<LinearLayout>(R.id.uploadsToday)
            val failed = page.findViewById<TextView>(R.id.uploadsFailed)
            val none = UploadTodaySummary(UploadSuccessCounts(0, 0, 0), UploadFailureCounts(0, 0, 0))
            val never = context.getString(R.string.upload_never)
            page.uploadSummary(never to none, shown(false))
            assertEquals("Last Upload $never", last.words())
            assertEquals(View.GONE, page.findViewById<View>(R.id.uploadsFailedCell).visibility)
            assertTrue(detail.words().startsWith("Today App Usage 0 Succeeded 0 Failed Attempts"))
            val uploadedAt = Utils.formatAsMediumDateTime("2026-10-17T15:30:00Z")
            val today = UploadTodaySummary(UploadSuccessCounts(3, 4, 5), UploadFailureCounts(1, 3, 2))
            for (restricted in listOf(false, true)) {
                page.uploadSummary(uploadedAt to today, shown(restricted))
                assertEquals("Last Upload $uploadedAt", last.words())
                assertEquals(View.VISIBLE, page.findViewById<View>(R.id.uploadsFailedCell).visibility)
                assertEquals("6", failed.text.toString())
                assertEquals(context.getColor(R.color.eq_danger), failed.currentTextColor)
                val text = detail.words()
                assertTrue(text, "App Usage 3 Succeeded 1 Failed Attempts" in text)
                assertTrue(text, "Battery 5 Succeeded 2 Failed Attempts" in text)
                assertEquals(restricted, "Sensors 4 Succeeded 3 Failed Attempts" in text)
                val failures = detail.descendants.filterIsInstance<TextView>().filter {
                    it.currentTextColor == context.getColor(R.color.eq_danger)
                }.map { it.text.toString() }.toList()
                assertEquals(if (restricted) listOf("1", "3", "2") else listOf("1", "2"), failures)
            }
        }
    }

    // Translations are supplied by study teams, never authored here: an untranslated locale must fall
    // back to the complete base variants rather than a partial or mismatched one.
    @Test fun untranslatedLocaleFallsBackToCompleteBaseVariantsAndPreservesTheHealthLabel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("sv")) }
        val localized = context.createConfigurationContext(config)
        val server = UploadServerSummary(1, "Estudio", "https://localhost", true, "Conexión Saludable", null, emptyList())
        for (restricted in listOf(false, true)) {
            val panel = LinearLayout(localized)
            panel.serverHistory(server, shown(restricted))
            val text = panel.words()
            assertTrue(text.contains("Estudio") && text.contains("Conexión Saludable"))
            assertTrue(text.contains("Recent Daily History"))
            assertTrue(text.contains("No recent uploads"))
            assertEquals(restricted, text.contains("Sensors"))
        }
    }
}
