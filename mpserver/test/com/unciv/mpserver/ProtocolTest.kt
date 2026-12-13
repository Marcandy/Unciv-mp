package com.unciv.mpserver

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun validatesTimersAndUsesOverflowSafeInterpolation() {
        assertTrue(CreateGameRequest().problems().isEmpty())
        assertTrue(TurnTimer(lateSeconds = -1).problems().isNotEmpty())
        assertTrue(TurnTimer(rampFromTurn = -1).problems().isNotEmpty())
        assertTrue(TurnTimer(rampFromTurn = 50, rampToTurn = 50).problems().isNotEmpty())
        assertTrue(TurnTimer(rampFromTurn = 51, rampToTurn = 50).problems().isNotEmpty())
        val timer = TurnTimer(1, Int.MAX_VALUE, 0, Int.MAX_VALUE)
        assertEquals(1, timer.secondsFor(0))
        assertEquals(1_000_000_000, timer.secondsFor(1_000_000_000))
        assertEquals(Int.MAX_VALUE, timer.secondsFor(Int.MAX_VALUE))
        assertEquals(24, TurnTimer().secondsFor(75))
    }

    @Test fun legacyRequestsRemainReadableAndTurnGuardsRoundTrip() {
        assertNull(Json.decodeFromString(CommitRequest.serializer(), """{"civ":"America"}""").expectedTurn)
        assertNull(Json.decodeFromString(IntentBatch.serializer(), """{"civ":"America","intents":[]}""").expectedTurn)
        val commit = CommitRequest("America", expectedTurn = 17)
        assertEquals(commit, Json.decodeFromString(CommitRequest.serializer(), Json.encodeToString(CommitRequest.serializer(), commit)))
    }
}
