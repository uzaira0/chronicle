package com.openlattice.chronicle.services.notifications

import android.app.Application
import android.content.Context
import com.openlattice.chronicle.collection.SharedDevicePromptOutcome
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.collection.core.ModuleResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    private fun dismissed(prompt: String) = outcomes.dismiss(prompt) { ModuleResult.Ok(1) } != null

    @Test fun eachPromptEndsOnceAsAnsweredDismissedOrUnanswered() {
        val first = outcomes.shown()
        val second = outcomes.shown() // the first was still open: it ended unanswered
        outcomes.answer { ModuleResult.Ok(1) }
        outcomes.answer { ModuleResult.Ok(1) } // nothing open any more
        val third = outcomes.shown()
        assertFalse(dismissed(first))
        assertFalse(dismissed(second))
        assertTrue(dismissed(third))
        assertFalse(dismissed(third))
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

    @Test fun suppressedNotificationDoesNotReplaceAnOpenPrompt() {
        val first = outcomes.shown()
        assertFalse(outcomes.post { false })
        assertTrue(dismissed(first))
        assertEquals(listOf(first to SharedDevicePromptOutcome.SHOWN, first to SharedDevicePromptOutcome.DISMISSED), recorded)
    }

    /** Opening the question from Settings, with no prompt posted, is not a prompt outcome. */
    @Test fun anAnswerWithoutAPromptRecordsNothing() {
        outcomes.answer { ModuleResult.Ok(1) }
        assertEquals(emptyList<Pair<String, SharedDevicePromptOutcome>>(), recorded)
    }

    @Test fun sameInstantReplacementIgnoresOldSwipeAndCurrentSwipeAfterAnAnswer() {
        val older = outcomes.shown(42L)
        val current = outcomes.shown(42L)
        assertEquals(null, outcomes.dismiss(older) { error("stale reset") })
        outcomes.answer { promptedAt ->
            assertEquals(42L, promptedAt)
            ModuleResult.Ok(1)
        }
        assertEquals(null, outcomes.dismiss(current) { error("late reset") })
        assertEquals(current to SharedDevicePromptOutcome.ANSWERED, recorded.last())
    }

    @Test fun answerRacingAnAcceptedSwipeWritesAfterTheReset() {
        val prompt = outcomes.shown(42L)
        val writes = mutableListOf<String>()
        val entered = CountDownLatch(1)
        val answer = FutureTask {
            entered.countDown()
            outcomes.answer { promptedAt ->
                assertEquals(null, promptedAt)
                writes.add("answer")
                ModuleResult.Ok(1)
            }
        }
        val thread = Thread(answer)
        val result = outcomes.dismiss(prompt) {
            thread.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Prove the answer is contending for the lock before we let the reset write.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (thread.state != Thread.State.BLOCKED && !answer.isDone && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(Thread.State.BLOCKED, thread.state)
            writes.add("reset")
            ModuleResult.Ok(1)
        }
        assertTrue(result is ModuleResult.Ok)
        assertTrue(answer.get(5, TimeUnit.SECONDS) is ModuleResult.Ok)
        assertEquals(listOf("reset", "answer"), writes)
        assertEquals(listOf(prompt to SharedDevicePromptOutcome.SHOWN, prompt to SharedDevicePromptOutcome.DISMISSED), recorded)
    }
}
