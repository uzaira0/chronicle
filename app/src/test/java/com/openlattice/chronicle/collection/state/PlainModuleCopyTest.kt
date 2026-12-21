package com.openlattice.chronicle.collection.state

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.AndroidCollectionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The core data-choice steps use names a participant would use, and the device-state step says how that state is
 * recorded (sampled now and then, not watched by a running service) without the word "supplemental".
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PlainModuleCopyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun participantStringsAvoidInternalNames() = checkTerms("usage/lifecycle", "minimal release", "User identification")

    @Test @Config(qualifiers = "es-rCL")
    fun participantStringsUseConsistentSpanish() = checkTerms("tipo de dato ", "uso/ciclo de vida", "Acceso de uso")

    private fun checkTerms(vararg terms: String) {
        for (field in R.string::class.java.fields) {
            val text = context.getString(field.getInt(null))
            terms.forEach { assertFalse(field.name, text.contains(it, ignoreCase = true)) }
        }
    }

    @Test fun enrollingCopyEnglish() {
        assertEquals("Enrolling This Device", context.getString(R.string.enrolling_title))
        assertEquals("Chronicle is enrolling this device with your study server. Keep the app open until it finishes.",
            context.getString(R.string.enrolling_message))
    }

    @Test @Config(qualifiers = "es-rCL") fun enrollingCopySpanish() {
        assertEquals("Registrando este dispositivo", context.getString(R.string.enrolling_title))
        assertEquals("Chronicle está registrando este dispositivo en el servidor del estudio. Mantenga la aplicación abierta hasta que termine.",
            context.getString(R.string.enrolling_message))
    }

    @Test fun enabledFunctionsStartWithCapitals() = checkFunctionBodies()

    @Test @Config(qualifiers = "es-rCL")
    fun enabledFunctionsStartWithCapitalsInSpanish() = checkFunctionBodies()

    private fun checkFunctionBodies() {
        val functions = R.string::class.java.fields.filter { it.name.startsWith("disclosure_function_") }
        assertTrue(functions.isNotEmpty())
        for (field in functions) {
            val line = context.getString(field.getInt(null))
            val body = line.substringAfter(if ('—' in line) '—' else ':', "").trimStart()
            assertTrue(line, body.firstOrNull()?.isUpperCase() == true)
        }
    }

    @Test fun uploadStatesStartWithCapitals() = checkUploadStates()

    @Test @Config(qualifiers = "es-rCL")
    fun uploadStatesStartWithCapitalsInSpanish() = checkUploadStates()

    private fun checkUploadStates() {
        val states = R.string::class.java.fields.filter { it.name.startsWith("summary_uploads_") }
        assertTrue(states.isNotEmpty())
        for (field in states) {
            val value = context.getString(field.getInt(null))
            assertTrue(value, value.firstOrNull()?.isUpperCase() == true)
        }
    }

    @Test fun englishControlsAndFactLabelsUseTitleCase() {
        val small = setOf("a", "an", "the", "and", "or", "for", "of", "to", "in", "at", "by", "from", "with", "on")
        val labels = listOf(
            R.string.cancel_pending_enrollment, R.string.enrollment_retry, R.string.last_upload_header,
            R.string.identify_user_channel_name, R.string.unlock_monitoring_channel_name, R.string.open_settings,
            R.string.oem_background_guidance_title, R.string.oem_background_guidance_open_settings,
            R.string.interactivity_monitoring_notification_title,
            R.string.user_study_participant_label, R.string.user_someone_else_label, R.string.user_unassigned_label,
            R.string.settings_oem_access_unverified, R.string.notification_access, R.string.action_identify_after_reboot,
            R.string.settings_open_source_licenses, R.string.recovery_title, R.string.recovery_reset_action,
            R.string.server_delete, R.string.server_delete_confirm_action, R.string.orientation_collects_header,
            R.string.orientation_not_collects_header, R.string.dont_allow, R.string.disclosure_before_you_join,
            R.string.disclosure_privacy_policy, R.string.disclosure_full_consent, R.string.disclosure_agree,
            R.string.disclosure_cancel, R.string.settings_study_server_details, R.string.settings_active_privacy_policy,
            R.string.recovery_reset_confirm, R.string.notification_rationale_not_now, R.string.settings_open_notification_settings,
            R.string.notif_required_title, R.string.notif_action_needed, R.string.notif_collection_updated,
            R.string.orientation_action_title, R.string.orientation_required_title, R.string.orientation_stop_enrolling,
            R.string.orientation_go_back, R.string.ds_review_access, R.string.ds_grant_access,
            R.string.ds_open_settings, R.string.ds_hc_review_title, R.string.ds_hc_accept_scope,
            R.string.disclosure_expected_duration, R.string.disclosure_what_happens, R.string.disclosure_enabled_functions,
            R.string.disclosure_risks, R.string.disclosure_benefits, R.string.disclosure_use_sharing,
            R.string.disclosure_retention, R.string.settings_pause_uploads, R.string.settings_enable_uploads,
            R.string.summary_header, R.string.nad_unavailable_title, R.string.cap_sleep_collection,
            R.string.cap_activity_recognition, R.string.ds_open_app_settings, R.string.platform_policy_title,
            R.string.study_withdrawal_options, R.string.reminder_timing_review, R.string.settings_survey_notifications,
            R.string.usage_access_disclosure_title, R.string.overview_collection_status, R.string.collection_active,
            R.string.collection_waiting, R.string.collection_disabled, R.string.overview_latest_timestamp,
            R.string.overview_server_health, R.string.uploads_remaining, R.string.uploads_today,
            R.string.succeeded_label, R.string.failures_label, R.string.delivered_label,
            R.string.uploads_breakdown, R.string.uploads_history, R.string.daily_label,
            R.string.kind_usage, R.string.kind_battery, R.string.kind_settings,
            R.string.kind_connectivity, R.string.uploads_pending_app_network, R.string.kind_interactions,
            R.string.kind_audio, R.string.kind_media, R.string.kind_notifications,
            R.string.kind_activity, R.string.kind_health, R.string.summary_study_id,
            R.string.summary_participant, R.string.summary_server, R.string.uploads_server_update_header,
            R.string.summary_origin, R.string.summary_institution, R.string.summary_contact,
            R.string.summary_disclosure_version, R.string.summary_uploads, R.string.summary_connection,
            R.string.disclosure_responsible_institution, R.string.disclosure_server_operator, R.string.disclosure_research_contact,
            R.string.disclosure_data_destination, R.string.disclosure_version, R.string.study_policy_effective_at,
            R.string.overview_collection_status_review, R.string.uploads_deleted_at_stop, R.string.terminal_deleted_count,
            R.string.collection_build_unavailable_count, R.string.settings_android, R.string.settings_about,
            R.string.server_delete_confirm_title, R.string.recovery_preserve_title, R.string.recovery_reset_title,
            R.string.notification_rationale_title, R.string.orientation_decline_title, R.string.identify_user_disclosure_title,
            R.string.health_connect_disclosure_title, R.string.uploads_issues_header, R.string.failed_attempts_today,
        )
        labels.forEach { key ->
            val text = context.getString(key).substringBefore('%').substringBefore('\n')
            val words = Regex("[A-Za-z]+(?:'[a-z]+)?").findAll(text).map { it.value }.toList()
            words.forEachIndexed { i, word ->
                assertTrue(text, word.first().isUpperCase() || (i > 0 && i < words.lastIndex && word in small))
            }
        }
        assertEquals("Turn On Usage Access", context.getString(R.string.usage_access_disclosure_title))
    }

    @Test fun englishConsentLabelsUseTitleCase() {
        val small = setOf("a", "an", "the", "and", "or", "of", "to", "in", "on", "for", "with")
        val labels = R.string::class.java.fields.filter {
            it.name == "device_user_heading" || it.name.startsWith("consent_") && it.name.endsWith("_label")
        }
        assertTrue(labels.isNotEmpty())
        labels.forEach { field ->
            val label = context.getString(field.getInt(null))
            assertTrue(label, label.split(' ', '-').all { it in small || it.first().isUpperCase() })
        }
    }

    @Test fun coreStepsUseParticipantNames() = assertTitles(
        "App Usage", "System Events", "Shared Device Use")

    @Test @Config(qualifiers = "es-rCL")
    fun coreStepsUseParticipantNamesInSpanish() = assertTitles(
        "Uso de aplicaciones", "Eventos del sistema", "Uso compartido del dispositivo")

    @Test fun deviceStateSaysWhenItIsRecorded() {
        val collects = CollectionConsentCopy.template(context, AndroidCollectionSource.DEVICE_LIFECYCLE).whatItCollects
        val text = collects.joinToString("\n")
        assertFalse(text, text.contains("upplemental"))
        listOf("when the device starts", "when you open Chronicle", "about every 15 minutes").forEach {
            assertTrue("device state must say '$it': $text", it in text)
        }
    }

    @Test @Config(qualifiers = "es-rCL")
    fun deviceStateSaysWhenItIsRecordedInSpanish() {
        val text = CollectionConsentCopy.template(context, AndroidCollectionSource.DEVICE_LIFECYCLE).whatItCollects.joinToString("\n")
        assertFalse(text, text.contains("omplementari"))
        listOf("al encender el dispositivo", "al abrir Chronicle", "cada 15 minutos").forEach {
            assertTrue("device state must say '$it': $text", it in text)
        }
    }

    @Test fun consentSeparatesDeviceFactsAndNotificationContent() {
        for (spanish in listOf(false, true)) {
            val config = android.content.res.Configuration(context.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(if (spanish) "es-CL" else "en"))
            val resources = context.createConfigurationContext(config).resources
            assertEquals(if (spanish) "Pendientes de envío" else "Remaining to Upload", resources.getString(R.string.uploads_remaining))
            assertEquals(if (spanish) "Historial de envíos (últimos 7 días)" else "Upload History (Last 7 Days)",
                resources.getString(R.string.server_upload_history))
            assertEquals(if (spanish) "Respuestas de usuario del dispositivo guardadas en este dispositivo: 3."
                else "Device-user answers kept on this device: 3.",
                resources.getString(R.string.local_labels, 3))
            assertFalse(resources.getString(R.string.platform_privacy_policy_full).contains(
                if (spanish) "no registra qué aplicaciones envían notificaciones" else "does not record which apps send notifications"))
            val state = resources.getStringArray(R.array.consent_device_lifecycle_collects)
            val battery = resources.getStringArray(R.array.consent_battery_telemetry_collects)
            val activity = resources.getStringArray(R.array.consent_in_app_activity_class_collects)
            val excluded = resources.getStringArray(R.array.consent_in_app_activity_class_not_collects)
            assertEquals(3, state.size)
            assertTrue(state[1].contains(if (spanish) "poca memoria" else "low on memory"))
            assertFalse(state[1].contains(if (spanish) "batería" else "battery"))
            assertTrue(battery[1].contains(if (spanish) "la batería queda baja" else "the battery becomes low"))
            assertTrue(battery[1].contains(if (spanish) "en el momento en que ocurre" else "as it happens"))
            assertEquals(if (spanish) "Cuándo se abre y se cierra cada sección" else "When each section opens and closes", activity[1])
            // In-App Sections names the section only; notifications are their own type now.
            assertEquals(2, activity.size)
            assertTrue(excluded[0].contains(if (spanish) "nunca su texto" else "never its text"))
        }
    }

    private fun assertTitles(usage: String, lifecycle: String, identification: String) {
        assertEquals(usage, CollectionConsentCopy.label(context, AndroidCollectionSource.USAGE_EVENTS))
        assertEquals(lifecycle, CollectionConsentCopy.label(context, AndroidCollectionSource.DEVICE_LIFECYCLE))
        assertEquals(identification, CollectionConsentCopy.label(context, AndroidCollectionSource.USER_IDENTIFICATION))
    }
}
