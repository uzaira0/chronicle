package com.openlattice.chronicle.audit

import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.api.OperationalUploadReceipt
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import com.openlattice.chronicle.storage.nextDecisionSeq
import com.openlattice.chronicle.preferences.IDENTIFY_USER
import com.openlattice.chronicle.preferences.SHARED_DEVICE
import android.Manifest
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.api.MobileEnrollmentManifest
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.PARTICIPANT_ID
import com.openlattice.chronicle.preferences.PARTICIPATION_STATUS
import com.openlattice.chronicle.preferences.STUDY_ID
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.UploadServerEntity
import java.lang.reflect.Proxy
import org.robolectric.Shadows.shadowOf

/** Installs an API for the duration of one test operation, restoring a nested fixture on exit. */
internal fun <T> withStudyApi(onCall: (String) -> Any?, action: () -> T): T {
    return EnrollmentTestStores.installApi(studyApi { method, _ -> onCall(method) }).use { action() }
}

internal fun studyApi(onCall: (String, Array<out Any?>?) -> Any?): ChronicleStudyApi {
    val apiType = ChronicleStudyApi::class.java
    return Proxy.newProxyInstance(apiType.classLoader, arrayOf(apiType)) { _, method, args ->
        val result = onCall(method.name, args)
        if (method.returnType == OperationalUploadReceipt::class.java && result is UploadReceipt) {
            OperationalUploadReceipt(result)
        } else result
    } as ChronicleStudyApi
}

/**
 * Uses the shared Robolectric native-store shadows with real preferences and Room operations.
 * An enrolled device is an eight-module study: its modules enabled and accepted, and the
 * participant's device-user identification switched on, so every participant control renders.
 */
object AuditStores {
    private val EIGHT_MODULES = listOf(
        AndroidCollectionSource.USAGE_EVENTS,
        AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
        AndroidCollectionSource.DEVICE_LIFECYCLE,
        AndroidCollectionSource.USER_IDENTIFICATION,
        AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
        AndroidCollectionSource.BATTERY,
        AndroidCollectionSource.CONNECTIVITY,
        AndroidCollectionSource.DEVICE_SETTINGS,
    )

    fun install(
        context: Context,
        enrolled: Boolean,
        manifestOverrides: Map<AndroidCollectionSource, AndroidSourceSetting> = emptyMap(),
    ) {
        EnrollmentTestStores.install(context, enrolled, manifestOverrides)
    }

    /**
     * The signature permission AndroidX Core declares for private dynamic receivers, which Android grants this app at
     * install and Robolectric does not. Below Android 13 registerPrivateReceiver requires it; the sensor service's burst
     * alarm receiver is one, so a test that starts the real service there grants it first.
     */
    fun grantPrivateReceiverPermission(context: Context) = shadowOf(context.applicationContext as Application)
        .grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")

    internal fun enroll(
        context: Context,
        db: ChronicleDb,
        prefs: SharedPreferences,
        manifestOverrides: Map<AndroidCollectionSource, AndroidSourceSetting>,
    ) {
        // A participant who allowed notifications, so identification is active, not paused.
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val preview = eightModulePreview(manifestOverrides)
        val manifest = preview.manifest
        db.uploadServerDao().insert(
            UploadServerEntity(
                name = manifest.studyTitle,
                url = manifest.serverOrigin,
                studyId = manifest.studyId.toString(),
                participantId = manifest.participantId,
                sourceRandomDeviceId = "device-audit-test",
                apiKey = "synthetic-audit-key",
                studyDisclosureJson = ChronicleJson.moshi.adapter(MobileEnrollmentManifest::class.java).toJson(manifest),
                disclosureVersion = manifest.participantPolicy.version,
                manifestDigest = preview.manifestDigest,
            ),
        )
        db.recordDecisionDelivery(
            checkNotNull(db.uploadServerDao().getConfiguredServer()),
            manifest.collectionSettings.settingsVersion,
            db.nextDecisionSeq(),
        )
        db.collectionModuleStateDao().upsertAll(
            (EIGHT_MODULES + manifestOverrides.filterValues { it.enabled }.keys).distinct().map {
                CollectionModuleStateEntity(
                    moduleId = it.id,
                    serverEnabled = true,
                    decision = ParticipantDecision.ACCEPTED.name,
                    decidedAtEpochMillis = 1_760_000_000_000,
                    requiredApplied = it == AndroidCollectionSource.USAGE_EVENTS,
                    appliedVersion = manifest.collectionSettings.settingsVersion,
                )
            },
        )
        prefs.edit()
            .putString(STUDY_ID, manifest.studyId.toString())
            .putString(PARTICIPANT_ID, manifest.participantId)
            .putString(PARTICIPATION_STATUS, ParticipationStatus.ENROLLED.name)
            .putBoolean(IDENTIFY_USER, true)
            .putBoolean(SHARED_DEVICE, true)
            .commit()
    }

    /** The shared unit-test enrollment fixture with the eight modules switched on. */
    private fun eightModulePreview(
        overrides: Map<AndroidCollectionSource, AndroidSourceSetting>,
    ): EnrollmentPreviewResponse {
        val json = AuditStores::class.java.getResource("/enrollment-preview.json")!!.readText()
        val parsed = ChronicleJson.moshi.adapter(EnrollmentPreviewResponse::class.java).fromJson(json)!!
        return parsed.copy(
            manifest = parsed.manifest.copy(
                serverOrigin = "https://localhost",
                collectionSettings = parsed.manifest.collectionSettings.copy(
                    sources = parsed.manifest.collectionSettings.sources +
                        EIGHT_MODULES.associateWith { AndroidSourceSetting(enabled = true) } + overrides,
                ),
            ),
        )
    }

}

internal fun citedRevision(args: Array<out Any?>): Int =
    (args[2] as Map<*, *>)[CollectionUploadEvidence.SETTINGS_VERSION_HEADER].toString().toInt()
