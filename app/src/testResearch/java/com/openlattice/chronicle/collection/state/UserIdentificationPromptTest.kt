package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.IDENTIFY_USER
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Uploaded usage events always had an empty user: the "who is using this device" prompt ran only while a Settings switch
 * was on, the switch started off, and only Settings turned it on, so accepting the module asked nobody. Accepting the
 * module now turns the prompt on; the switch remains the participant's way to turn it off.
 */
@Config(sdk = [28])
class UserIdentificationPromptTest : ResearchErasureTestFixture() {
    private val module = AndroidCollectionSource.USER_IDENTIFICATION
    private val switchOn get() = EnrollmentSettings(context).isUserIdentificationSwitchOn()

    private fun decide(accepted: Set<AndroidCollectionSource>, declined: Set<AndroidCollectionSource> = emptySet()) =
        withStudyApi { method -> check(method == "reportCollectionAck"); OK() }.use {
            assertTrue(onPersistenceWorker { coordinator.applyDecisions(accepted, declined, ConsentTrigger.PARTICIPANT_TOGGLE) })
        }

    @Test fun acceptingTheModuleTurnsThePromptOnAndTheParticipantsOffStaysOff() {
        decide(emptySet(), setOf(module))
        assertFalse(switchOn)

        decide(setOf(module))
        assertTrue("accepting the module is agreeing to be asked after each unlock", switchOn)

        // The participant turns the prompt off in Settings; an acceptance that already stands does not undo that.
        prefs.edit().putBoolean(IDENTIFY_USER, false).commit()
        decide(setOf(module, AndroidCollectionSource.USAGE_EVENTS))
        assertFalse(switchOn)

        // Declining and accepting again is a new agreement, so the prompt comes back.
        decide(emptySet(), setOf(module))
        decide(setOf(module))
        assertTrue(switchOn)
    }
}
