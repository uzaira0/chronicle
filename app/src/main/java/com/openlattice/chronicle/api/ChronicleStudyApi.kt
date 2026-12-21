package com.openlattice.chronicle.api

import com.openlattice.chronicle.api.ChronicleStudyApi.Companion.API_KEY_HEADER
import com.openlattice.chronicle.api.ChronicleStudyApi.Companion.RANDOM_DEVICE_ID_HEADER
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.participantaccess.CreateParticipantFormAccessCodeRequest
import com.openlattice.chronicle.participantaccess.MobileReminderConfiguration
import com.openlattice.chronicle.participantaccess.ParticipantFormAccessCodeResponse
import com.openlattice.chronicle.services.upload.CollectedUploadBody
import com.openlattice.chronicle.services.upload.DedicatedRowReceipt
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.EnrollmentWithdrawalResponse
import com.openlattice.chronicle.study.SilenceFormAnswer
import java.util.UUID
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.HeaderMap
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

private const val SERVICE = "/chronicle"
private const val V3 = "/v3/study"
private const val V4 = "/v4/study"
private const val V3_BASE = SERVICE + V3
private const val V4_BASE = SERVICE + V4
private const val STUDY_ID = "studyId"
private const val PARTICIPANT_ID = "participantId"
private const val STUDY_ID_PATH = "/{$STUDY_ID}"
private const val PARTICIPANT_ID_PATH = "/{$PARTICIPANT_ID}"
private const val PARTICIPANT_PATH = "/participant"
private const val ENROLL_PATH = "/enroll"
private const val ENROLLMENT_PREVIEW_PATH = "/enrollment-preview"
private const val ANDROID_PATH = "/android"
private const val SENSORS_PATH = "/sensors"
private const val BATTERY_PATH = "/battery"
private const val CONNECTIVITY_STATE_PATH = "/connectivity-state"
private const val DEVICE_SETTINGS_PATH = "/device-settings"
private const val SYSTEM_EVENTS_PATH = "/system-events"
private const val IN_APP_SECTIONS_PATH = "/in-app-sections"
private const val SHARED_DEVICE_USE_PATH = "/shared-device-use"
private const val DEVICE_SHARING_PATH = "/device-sharing"
private const val SILENCE_FORM_PATH = "/silence-form"
private const val RELEASE_DIAGNOSTICS_PATH = "/release-diagnostics"
private const val UPLOAD_DIAGNOSTICS_PATH = "/upload-diagnostics"
private const val SETTINGS_PATH = "/settings"
private const val ANDROID_COLLECTION_SETTINGS_PATH = "/collection/android"
private const val PLATFORM_QUERY = "platform"
private const val COLLECTION_ACK_PATH = "/collection-ack"
private const val AVAILABILITY_PATH = "/availability"
private const val STATUS_PATH = "/status"
private const val NOTIFICATIONS_PATH = "/notifications"

interface ChronicleStudyApi : AndroidUploadsApi, ParticipantFormsApi {
    companion object {
        const val RANDOM_DEVICE_ID_HEADER = ChronicleHeaders.RANDOM_DEVICE_ID_HEADER
        const val API_KEY_HEADER = ChronicleHeaders.API_KEY_HEADER
    }

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ENROLL_PATH)
    fun enroll(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) randomDeviceId: String,
        @Body datasource: SourceDevice,
        @Header(ChronicleHeaders.ENROLLMENT_CODE_HEADER) enrollmentCode: String? = null,
        @Header(ChronicleHeaders.MANIFEST_DIGEST_HEADER) manifestDigest: String? = null,
        @Header(ChronicleHeaders.ENROLLMENT_ATTEMPT_ID_HEADER) enrollmentAttemptId: String? = null,
        @Header(ChronicleHeaders.PROPOSED_API_KEY_HEADER) proposedApiKey: String? = null,
    ): EnrollmentResponse

    @GET(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ENROLLMENT_PREVIEW_PATH)
    fun getEnrollmentPreview(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(ChronicleHeaders.ENROLLMENT_CODE_HEADER) enrollmentCode: String,
        // The manifest carries only this platform's projection of the study's collection settings.
        @Query(PLATFORM_QUERY) platform: CollectionPlatform = CollectionPlatform.android,
    ): EnrollmentPreviewResponse

    @DELETE("/chronicle/v4/mobile/enrollments/current")
    fun withdrawCurrentEnrollment(
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String,
        @Header(ChronicleHeaders.WITHDRAWAL_REQUEST_ID_HEADER) withdrawalRequestId: String,
    ): EnrollmentWithdrawalResponse

    @GET(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + STATUS_PATH)
    fun getDeviceParticipationStatus(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String,
    ): MobileParticipationStatus

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + UPLOAD_DIAGNOSTICS_PATH)
    fun uploadAndroidUploadDiagnostics(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidUploadDiagnosticEvent>,
    ): OperationalUploadReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + RELEASE_DIAGNOSTICS_PATH)
    fun uploadAndroidReleaseDiagnostics(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidReleaseDiagnostics>,
    ): OperationalUploadReceipt

    // The android section of the study's DataCollection setting as an Android device reads it: every active Android
    // source with its effective setting. The app reads nothing else (settings/type/DataCollection is researcher-only).
    @GET(V3_BASE + STUDY_ID_PATH + SETTINGS_PATH + ANDROID_COLLECTION_SETTINGS_PATH)
    fun getAndroidCollectionSettings(
        @Path(STUDY_ID) studyId: UUID,
    ): AndroidCollectionSettings

    // Reports a participant's on-device decisions on the study's Android collection sources, with the flavour that
    // took them. Auth mirrors the v4 uploads (X-Chronicle-Random-Device-Id and/or X-Api-Key; Retrofit omits null
    // headers).
    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + COLLECTION_ACK_PATH)
    fun reportCollectionAck(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String?,
        @Body acknowledgment: AndroidCollectionAcknowledgment,
        @Header(ChronicleHeaders.DECISION_RECEIPT_HEADER) receipt: String? =
            if (acknowledgment.decisionSeq != null && acknowledgment.settingsVersion != null) "v1" else null,
    ): OK

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + COLLECTION_ACK_PATH)
    @retrofit2.http.Headers(ChronicleHeaders.DECISION_RECEIPT_HEADER + ": restore-v1")
    fun restoreCollectionAck(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String,
        @Body proof: okhttp3.RequestBody,
    ): OK
}

@androidx.annotation.Keep
interface ParticipantFormsApi {
    @GET(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + "/reminders")
    fun getMobileReminderSchedule(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String,
    ): MobileReminderConfiguration

    /** Mints one form's code; unlike the reminder manifest it leaves the device's other forms' codes live. */
    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + "/form-access-codes")
    fun createParticipantFormAccessCode(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String,
        @Body request: CreateParticipantFormAccessCodeRequest,
    ): ParticipantFormAccessCodeResponse

    // Unit? keeps kotlin.Unit boxed. Retrofit rejects JVM void before sending either 204 request.
    /** A later answer to whether anyone else uses the phone (recordDeviceSharingV4, 204). */
    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + DEVICE_SHARING_PATH)
    fun recordDeviceSharing(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String?,
        @Header(ChronicleHeaders.DEVICE_MODEL_HEADER) deviceModel: String,
        @Body answer: DeviceSharingAnswer,
    ): Unit?

    /** An answer to the silence form (recordSilenceFormV4, 204). */
    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + SILENCE_FORM_PATH)
    fun recordSilenceForm(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @Header(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Header(API_KEY_HEADER) apiKey: String?,
        @Header(ChronicleHeaders.DEVICE_MODEL_HEADER) deviceModel: String,
        @Body answer: SilenceFormAnswer,
    ): Unit?
}

@androidx.annotation.Keep
interface AndroidUploadsApi {
    // Upload methods accept BOTH X-Chronicle-Random-Device-Id (used by upstream Chronicle) AND X-Api-Key
    // (used by current self-host servers). The client passes whichever matches the server auth mode;
    // Retrofit omits null headers, so each server only sees what it expects.
    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH)
    fun uploadAndroidUsageEventData(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<ChronicleSample>,
    ): UploadReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + BATTERY_PATH)
    fun uploadAndroidBatteryData(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<BatterySample>,
    ): UploadReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + CONNECTIVITY_STATE_PATH)
    fun uploadAndroidConnectivityStateData(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidConnectivityStateEvent>,
    ): DedicatedRowReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + DEVICE_SETTINGS_PATH)
    fun uploadAndroidDeviceSettingsData(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidDeviceSettingsEvent>,
    ): DedicatedRowReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SYSTEM_EVENTS_PATH)
    fun uploadAndroidSystemEvents(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidSystemEvent>,
    ): DedicatedRowReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + IN_APP_SECTIONS_PATH)
    fun uploadAndroidInAppSections(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidInAppSection>,
    ): DedicatedRowReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + NOTIFICATIONS_PATH)
    fun uploadAndroidNotifications(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidNotificationEntry>,
    ): DedicatedRowReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SHARED_DEVICE_USE_PATH)
    fun uploadAndroidSharedDeviceUse(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body data: CollectedUploadBody<AndroidSharedDeviceUseAnswer>,
    ): DedicatedRowReceipt

    @POST(V4_BASE + STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH
        + ANDROID_PATH + SENSORS_PATH + AVAILABILITY_PATH)
    fun reportAndroidSensorAvailability(
        @Path(STUDY_ID) studyId: UUID,
        @Path(PARTICIPANT_ID) participantId: String,
        @HeaderMap headers: Map<String, String>,
        @Body availability: CollectedUploadBody<AndroidDeviceSensorAvailability>,
    ): Int
}


/** Only operational routes may omit the research revision or use the legacy zero sentinel. */
@androidx.annotation.Keep
class OperationalUploadReceipt(val receipt: UploadReceipt)
