package com.openlattice.chronicle.ui

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ParticipantDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NotificationAccessDisclosureTest {
    @Test fun listenerControlRequiresAnEnabledStudyModuleEvenWithAnExistingAndroidGrant() {
        val state = CollectionModuleState(
            AndroidCollectionSource.NOTIFICATION_ACTIVITY, true,
            ParticipantDecision.DECLINED, 1L, false, 1)
        for (build in listOf(false, true)) for (active in listOf(false, true)) for (enabled in listOf(false, true)) {
            assertEquals(build && active && enabled,
                notificationAccessControlShown(build, active, listOf(state.copy(serverEnabled = enabled))))
        }
        assertTrue(!notificationAccessControlShown(true, true, emptyList()))
    }

    @Test
    fun amazonBuildRejectsNotificationAccessDisclosureForExcludedModule() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.AMAZON)
        val copy = notificationAccessDisclosure(setOf(AndroidCollectionSource.AUDIO_CONTENT))

        assertEquals("Access Unavailable", copy.title)
        assertTrue(copy.affordanceMessage.contains("not included"))
        assertTrue(copy.body.contains("does not request"))
    }

    @Test
    fun amazonBuildRejectsMixedNotificationAccessDisclosure() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.AMAZON)
        val copy = notificationAccessDisclosure(
            setOf(
                AndroidCollectionSource.AUDIO_ACTIVITY,
                AndroidCollectionSource.NOTIFICATION_ACTIVITY,
            ),
        )

        assertEquals("Access Unavailable", copy.title)
        assertTrue(copy.body.contains("This release"))
    }
}
