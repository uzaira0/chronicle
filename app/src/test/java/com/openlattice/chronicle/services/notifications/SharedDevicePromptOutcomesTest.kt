package com.openlattice.chronicle.services.notifications

import android.app.Application
import android.content.Context
import com.openlattice.chronicle.collection.SharedDevicePromptOutcome
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SharedDevicePromptOutcomesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val recorded = mutableListOf<Pair<String, SharedDevicePromptOutcome>>()
    private val outcomes = SharedDevicePromptOutcomes(app, app.getSharedPreferences("prompt-test", Context.MODE_PRIVATE)) { id, outcome, _ ->
        recorded += id to outcome
    }

    @Test fun eachPromptEndsOnceAsAnsweredDismissedOrUnanswered() {
        val first = outcomes.shown()
        val second = outcomes.shown() // the first was still open: it ended unanswered
        outcomes.answered()
        outcomes.answered() // nothing open any more
        val third = outcomes.shown()
        outcomes.dismissed()
        outcomes.dismissed()
        assertNotEquals(first, second)
        assertEquals(listOf(
            first to SharedDevicePromptOutcome.SHOWN,
            first to SharedDevicePromptOutcome.UNANSWERED,
            second to SharedDevicePromptOutcome.SHOWN,
            second to SharedDevicePromptOutcome.ANSWERED,
            third to SharedDevicePromptOutcome.SHOWN,
            third to SharedDevicePromptOutcome.DISMISSED,
        ), recorded)
    }

    /** Opening the question from Settings, with no prompt posted, is not a prompt outcome. */
    @Test fun anAnswerWithoutAPromptRecordsNothing() {
        outcomes.answered()
        assertEquals(emptyList<Pair<String, SharedDevicePromptOutcome>>(), recorded)
    }
}
