package com.openlattice.chronicle.preferences

import com.openlattice.chronicle.data.ParticipationStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/** The local pause history: each participation status change with the time the phone learned it. */
class ParticipationHistoryTest {
    @Test fun changesAreKeptInOrderAndReadBack() {
        var stored: String? = null
        val changes = listOf(
            ParticipationChange(1_000, ParticipationStatus.UNKNOWN, ParticipationStatus.ENROLLED),
            ParticipationChange(2_000, ParticipationStatus.ENROLLED, ParticipationStatus.PAUSED),
            ParticipationChange(3_000, ParticipationStatus.PAUSED, ParticipationStatus.ENROLLED),
        )
        changes.forEach { stored = appendParticipationChange(stored, it) }
        assertEquals(changes, parseParticipationHistory(stored))
    }

    @Test fun onlyTheNewestChangesAreKeptAndAnUnreadableLineIsSkipped() {
        var stored: String? = "garbage line\n5 NOT_A_STATUS ENROLLED"
        repeat(PARTICIPATION_HISTORY_LIMIT + 5) {
            stored = appendParticipationChange(stored, ParticipationChange(it.toLong(), ParticipationStatus.ENROLLED, ParticipationStatus.PAUSED))
        }
        val history = parseParticipationHistory(stored)
        assertEquals(PARTICIPATION_HISTORY_LIMIT, history.size)
        assertEquals(5L, history.first().atMillis)
        assertEquals(PARTICIPATION_HISTORY_LIMIT + 4L, history.last().atMillis)
    }
}
