package com.openlattice.chronicle

import android.content.Context
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.EnrollmentModulePartition
import java.util.UUID

internal sealed interface WizardStep {
    data object Idle : WizardStep
    class Invited(val accessCode: String) : WizardStep
    class Reviewed(val invitation: EnrollmentInvitation, val preview: EnrollmentPreviewResponse) : WizardStep {
        fun submission(context: Context, accepted: Set<AndroidCollectionSource>, declined: Set<AndroidCollectionSource>,
                       sharedDevice: Boolean? = null): EnrollmentSubmission {
            val partition = CollectionLoopCoordinator(context).availability.enrollmentModulePartitionFor(
                fetched = preview.manifest.collectionSettings, accepted = accepted, declined = declined)
            return EnrollmentSubmission(preview = preview, partition = partition,
                serverUrl = invitation.serverUrl, enrollmentAccessCode = invitation.accessCode, sharedDevice = sharedDevice)
        }
    }
}

internal class EnrollmentInvitation(
    val studyId: UUID,
    val participantId: String,
    val serverUrl: String,
    val accessCode: String,
)

internal class EnrollmentSubmission(
    val preview: EnrollmentPreviewResponse,
    val partition: EnrollmentModulePartition,
    val serverUrl: String,
    val enrollmentAccessCode: String,
    /** The participant's answer to whether anyone else uses the phone (AndroidDevice.sharedDevice). */
    val sharedDevice: Boolean? = null,
) {
    val studyId get() = preview.manifest.studyId
    val participantId get() = preview.manifest.participantId
    val fetched get() = preview.manifest.collectionSettings
}
