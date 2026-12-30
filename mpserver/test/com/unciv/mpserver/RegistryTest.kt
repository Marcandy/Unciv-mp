package com.unciv.mpserver

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** One game at a time per process, and which one a restart picks up. */
class RegistryTest {
    companion object { @BeforeClass @JvmStatic fun boot() = bootEngine() }

    private val dir = Files.createTempDirectory("mpserver-registry").toFile()
    private val request = CreateGameRequest(mapSize = "Tiny", cityStates = 0, teams = linkedMapOf("A" to listOf("America"), "B" to listOf("Germany")),
        externalSeats = listOf("America"), seed = 3, warFromTurn = 0, randomLeaders = false)

    @After fun reset() { GameRegistry.host = null }

    @Test fun aRunningGameIsNotReplacedByAccident() {
        val host = GameRegistry.create(request, dir)
        assertThrows(IllegalStateException::class.java) { GameRegistry.create(request, dir) }
        assertEquals(host, GameRegistry.host)
    }

    @Test fun aWonGameMakesRoomForTheNextOne() {
        val first = GameRegistry.create(request, dir)
        first.civ("Germany")!!.units.getCivUnits().toList().forEach { it.destroy() }
        first.autoplay(1)
        assertEquals("A", first.winningTeam)
        val restored = GameRegistry.restoreLatest(dir)!!
        assertEquals("A", restored.winningTeam)
        for (host in listOf(first, restored)) {
            assertEquals("A", host.view("America").winningTeam)
            assertNull(host.view("America").roundDeadline)
            assertFalse(host.view("America").eliminated)
            assertTrue("Game over. Team A won." in host.brief("America"))
            assertFalse("Intents you can submit" in host.brief("America"))
        }
        runBlocking {
            withTimeout(2000) {
                first.awaitTurnAfter(first.savedTurn)
                restored.awaitTurnAfter(restored.savedTurn)
            }
        }
        val second = GameRegistry.create(request, dir)
        second.touch("America")
        assertTrue(second.commit(CommitRequest("America")).sealed)
    }

    @Test fun pollsFollowSavedTurnsAndOnlySuccessfulClosure() = runBlocking {
        val host = GameRegistry.create(request, dir)
        host.touch("America")
        val advance = async(start = CoroutineStart.UNDISPATCHED) { host.awaitTurnAfter(0) }
        assertFalse(advance.isCompleted)
        host.commit(CommitRequest("America"))
        withTimeout(2000) { advance.await() }

        val end = async(start = CoroutineStart.UNDISPATCHED) { host.awaitTurnAfter(1) }
        val blocked = File(dir, "${host.gameId}/closed.tmp")
        assertTrue(blocked.mkdir())
        assertThrows(java.io.IOException::class.java) { GameRegistry.close() }
        assertFalse(host.summary().closed)
        assertNotNull(host.deadline())
        assertFalse(end.isCompleted)
        assertTrue(blocked.delete())
        GameRegistry.close()
        withTimeout(2000) { end.await() }
        assertTrue(host.summary().closed)
        assertEquals(1, host.summary().turn)
    }

    @Test fun aClosedGameIsNotRestoredAndTakesNoMoreOrders() {
        val first = GameRegistry.create(request, dir)
        first.touch("America")
        assertNotNull(GameRegistry.restoreLatest(dir))
        GameRegistry.close()
        assertNull(first.summary().roundDeadline)
        assertNull(GameRegistry.restoreLatest(dir))
        assertThrows(IllegalStateException::class.java) { first.commit(CommitRequest("America")) }
        assertNull(first.tick())
        assertTrue(File(dir, "${first.gameId}/save.txt").exists())
        val second = GameRegistry.create(request, dir)
        assertEquals(second.gameId, GameRegistry.restoreLatest(dir)!!.gameId)
    }

    @Test fun aLateJoinerTakesAnAiCivAlsoAcrossARestart() {
        val host = GameRegistry.create(request, dir)
        host.touch("America")
        val token = host.assignSeat("Germany").token
        for (h in listOf(host, GameRegistry.restoreLatest(dir)!!)) {
            assertEquals(token, h.seats["Germany"]!!.token)
            h.touch("America"); h.touch("Germany")
            val tech = h.view("Germany").researchable.first()
            h.submitIntents(IntentBatch("Germany", listOf(Intent("research", tech = tech)), replace = true))
            assertEquals(listOf("Germany"), h.commit(CommitRequest("America")).waitingFor)
            assertTrue(h.commit(CommitRequest("Germany")).sealed)
            assertEquals(tech, h.civ("Germany")!!.tech.currentTechnologyName())
        }
    }

    @Test fun queuedSeatRequestsMustStillMatchTheCurrentGameAndSeat() {
        val host = GameRegistry.create(request, dir)
        val old = host.seats.getValue("America").token
        val seat = host.assignSeat("America")
        assertFalse(GameRegistry.authorizeSeat(host, "America", old))
        assertFalse(GameRegistry.authorizeSeat(host, "America", null))
        assertEquals(0L, seat.lastSeen)
        assertTrue(GameRegistry.authorizeSeat(host, "America", seat.token))
        assertTrue(seat.lastSeen > 0)
        GameRegistry.close()
        assertFalse(GameRegistry.authorizeSeat(host, "America", seat.token))
    }

    @Test fun aReissuedSeatKeepsItsPlanAndDropsTheOldToken() {
        val host = GameRegistry.create(request, dir)
        val old = host.seats["America"]!!.token
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "mine"))))
        val new = host.assignSeat("America").token
        assertTrue(old != new)
        for (h in listOf(host, GameRegistry.restoreLatest(dir)!!)) {
            assertEquals(new, h.seats["America"]!!.token)
            assertEquals(listOf("mine"), h.view("America").plan.map { it.text })
        }
        assertThrows(IllegalArgumentException::class.java) { host.assignSeat("Atlantis") }
    }
}
