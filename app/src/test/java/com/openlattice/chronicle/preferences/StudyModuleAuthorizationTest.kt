package com.openlattice.chronicle.preferences

import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.api.MobileEnrollmentManifest
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.storage.UploadServerEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyModuleAuthorizationTest {

    @Test
    fun currentSettingsCanEnableAnEnrollmentDisabledModuleOnlyAfterAcceptance() {
        val module = AndroidCollectionSource.USER_IDENTIFICATION
        val preview = previewWith(module, enabled = false)
        val server = server(preview)
        val current = acceptedIdentificationState(preview).copy(decision = ParticipantDecision.UNDECIDED,
            appliedVersion = preview.manifest.collectionSettings.settingsVersion + 1)
        assertFalse(configuredStudyModuleEnabled(server, preview.manifest.studyId,
            preview.manifest.participantId, module, current))
        val accepted = current.copy(decision = ParticipantDecision.ACCEPTED)
        assertTrue(configuredStudyModuleEnabled(server, preview.manifest.studyId,
            preview.manifest.participantId, module, accepted))
        assertFalse(configuredStudyModuleEnabled(server, preview.manifest.studyId,
            preview.manifest.participantId, module, accepted.copy(serverEnabled = false)))
        assertFalse(configuredStudyModuleEnabled(server, preview.manifest.studyId,
            preview.manifest.participantId, module, accepted.copy(appliedVersion = 0)))
        assertFalse(configuredStudyModuleEnabled(server, preview.manifest.studyId,
            preview.manifest.participantId, module,
            accepted.copy(appliedVersion = preview.manifest.collectionSettings.settingsVersion)))
        assertFalse(configuredStudyModuleEnabled(server.copy(participantId = "other-participant"),
            preview.manifest.studyId, preview.manifest.participantId, module, accepted))
    }

    @Test
    fun enabledManifestModuleAuthorizesOnlyItsExactEnrollmentIdentity() {
        val preview = previewWith(AndroidCollectionSource.USER_IDENTIFICATION, enabled = true)
        val server = server(preview)
        val accepted = acceptedIdentificationState(preview)
        assertFalse(configuredStudyModuleEnabled(server, preview.manifest.studyId,
            preview.manifest.participantId, AndroidCollectionSource.USER_IDENTIFICATION))

        assertTrue(
            configuredStudyModuleEnabled(
                server,
                preview.manifest.studyId,
                preview.manifest.participantId,
                AndroidCollectionSource.USER_IDENTIFICATION,
                accepted,
            ),
        )
        assertFalse(
            configuredStudyModuleEnabled(
                server.copy(participantId = "other-participant"),
                preview.manifest.studyId,
                preview.manifest.participantId,
                AndroidCollectionSource.USER_IDENTIFICATION,
                accepted,
            ),
        )
    }

    @Test
    fun disabledMissingCorruptOrIncompleteManifestFailsClosed() {
        val preview = previewWith(AndroidCollectionSource.USER_IDENTIFICATION, enabled = false)
        val server = server(preview)
        val accepted = acceptedIdentificationState(preview)

        assertFalse(
            configuredStudyModuleEnabled(
                server,
                preview.manifest.studyId,
                preview.manifest.participantId,
                AndroidCollectionSource.USER_IDENTIFICATION,
                accepted,
            ),
        )
        listOf(
            server.copy(studyDisclosureJson = null),
            server.copy(studyDisclosureJson = "not-json"),
            server.copy(enabled = false),
            server.copy(enrollmentSetupComplete = false),
            server.copy(disclosureVersion = "other-version"),
        ).forEach { invalid ->
            assertFalse(
                configuredStudyModuleEnabled(
                    invalid,
                    preview.manifest.studyId,
                    preview.manifest.participantId,
                    AndroidCollectionSource.USER_IDENTIFICATION,
                    accepted,
                ),
            )
        }
    }

    @Test
    fun androidUnsupportedModuleIsNeverAuthorizedEvenWhenExplicitlyEnabled() {
        val preview = previewWith(AndroidCollectionSource.LOCATION, enabled = true)

        assertFalse(
            configuredStudyModuleEnabled(
                server(preview),
                preview.manifest.studyId,
                preview.manifest.participantId,
                AndroidCollectionSource.LOCATION,
            ),
        )
    }

    private fun previewWith(moduleId: AndroidCollectionSource, enabled: Boolean): EnrollmentPreviewResponse {
        val previewJson = javaClass.getResource("/enrollment-preview.json")?.readText()
            ?: error("Missing enrollment-preview.json")
        val parsed = ChronicleJson.moshi.adapter(EnrollmentPreviewResponse::class.java)
            .fromJson(previewJson)!!
        return parsed.copy(
            manifest = parsed.manifest.copy(
                collectionSettings = parsed.manifest.collectionSettings.copy(
                    sources = parsed.manifest.collectionSettings.sources +
                        (moduleId to AndroidSourceSetting(enabled = enabled)),
                ),
            ),
        )
    }

    private fun acceptedIdentificationState(preview: EnrollmentPreviewResponse) =
        CollectionModuleState.initial(AndroidCollectionSource.USER_IDENTIFICATION).copy(
            serverEnabled = true, decision = ParticipantDecision.ACCEPTED,
            appliedVersion = preview.manifest.collectionSettings.settingsVersion)

    private fun server(preview: EnrollmentPreviewResponse): UploadServerEntity = UploadServerEntity(
        name = preview.manifest.studyTitle,
        url = preview.manifest.serverOrigin,
        studyId = preview.manifest.studyId.toString(),
        participantId = preview.manifest.participantId,
        sourceRandomDeviceId = "device-a",
        studyDisclosureJson = ChronicleJson.moshi
            .adapter(MobileEnrollmentManifest::class.java)
            .toJson(preview.manifest),
        disclosureVersion = preview.manifest.participantPolicy.version,
        manifestDigest = preview.manifestDigest,
        enabled = true,
        enrollmentSetupComplete = true,
    )
}
