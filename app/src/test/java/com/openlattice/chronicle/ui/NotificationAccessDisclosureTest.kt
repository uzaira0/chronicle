package com.openlattice.chronicle.ui

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.DistributionChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NotificationAccessDisclosureTest {
    /**
     * The switch is shown only when it can do something: request access for an accepted, active module, or turn off
     * access that is granted. It is never shown disabled, and Play never shows the excluded control.
     */
    @Test
    fun notificationAccessControlIsShownOnlyWhenItCanBeUsed() {
        // (build allows it, may be requested, granted now) -> shown
        val expected = mapOf(
            Triple(false, false, false) to false,
            Triple(false, false, true) to false,
            Triple(false, true, false) to false,
            Triple(false, true, true) to false,
            Triple(true, false, false) to false,
            Triple(true, false, true) to true,
            Triple(true, true, false) to true,
            Triple(true, true, true) to true,
        )
        expected.forEach { (inputs, shown) ->
            assertEquals(inputs.toString(), shown, notificationAccessControlShown(inputs.first, inputs.second, inputs.third))
        }
    }

    @Test
    fun amazonBuildRejectsNotificationAccessDisclosureForExcludedModule() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.AMAZON)
        val copy = notificationAccessDisclosure(setOf(AndroidCollectionSource.AUDIO_CONTENT))

        assertEquals("Access unavailable", copy.title)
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

        assertEquals("Access unavailable", copy.title)
        assertTrue(copy.body.contains("This release"))
    }
}
