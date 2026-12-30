package com.unciv.mpserver

import com.unciv.logic.civilization.diplomacy.DiplomaticStatus
import com.unciv.logic.map.HexMath
import com.unciv.models.ruleset.tile.ResourceType
import com.unciv.models.ruleset.unique.UniqueType
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Round rules on a small 2v2 so the suite stays fast; the 8v8 cost is measured by `bench`. */
class RoundTest {
    companion object {
        @BeforeClass @JvmStatic fun boot() = bootEngine()

        val teams = linkedMapOf("Allies" to listOf("America", "England"), "Axis" to listOf("Germany", "Japan"))
    }

    private val dataDir: File = Files.createTempDirectory("mpserver-test").toFile()

    private fun newHost(seats: List<String> = listOf("America", "Germany"), warFromTurn: Int = 0) = GameHost.create(
        "t", CreateGameRequest(mapSize = "Tiny", cityStates = 2, teams = teams, externalSeats = seats, seed = 3, warFromTurn = warFromTurn,
            randomLeaders = false), dataDir
    )

    @Test fun invalidAutoplayCannotDisconnectPlayersOrConsumeOrders() {
        val host = newHost()
        host.touch("America")
        host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = "Mining"))))
        val before = host.summary()
        for (turns in listOf(0, -1, 1001)) {
            assertThrows(IllegalArgumentException::class.java) { host.autoplay(turns) }
            assertEquals(before, host.summary())
            assertEquals("Mining", host.view("America").plan.single().tech)
        }
    }

    @Test fun retryingAutoplayAfterRestartPreservesTheNextPlan() {
        val host = newHost()
        assertEquals(2, host.autoplay(2, expectedTurn = 0).size)
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "next"))))
        val again = GameHost.restore(File(dataDir, "t"))!!
        again.touch("America")
        val before = again.summary()
        assertThrows(IllegalStateException::class.java) { again.autoplay(2, expectedTurn = 0) }
        assertEquals(before, again.summary())
        assertEquals("next", again.view("America").plan.single().text)
        assertEquals(2, again.autoplay(1, expectedTurn = 2).single().turn)
        assertEquals(3, again.autoplay(1).single().turn)
    }

    @Test fun autoplayPausesTheNewRoundImmediatelyUntilSomeoneReturns() {
        val host = newHost()
        host.touch("America")
        assertEquals(listOf(0, 1), host.autoplay(2).map { it.turn })
        assertEquals(2, host.summary().turn)
        assertNull(host.deadline())
        host.touch("America", 5000L)
        assertEquals(17000L, host.deadline())
    }

    @Test fun teamsArePermanentAlliesAndEnemies() {
        val host = newHost()
        val america = host.civ("America")!!
        assertEquals(DiplomaticStatus.DefensivePact, america.getDiplomacyManager(host.civ("England")!!)!!.diplomaticStatus)
        assertEquals(DiplomaticStatus.War, america.getDiplomacyManager(host.civ("Germany")!!)!!.diplomaticStatus)
        assertEquals(DiplomaticStatus.War, america.getDiplomacyManager(host.civ("Japan")!!)!!.diplomaticStatus)
        assertTrue(host.game.ruleset.modOptions.hasUnique(UniqueType.DiplomaticRelationshipsCannotChange))
    }

    @Test fun teammatesShareVision() {
        val host = newHost()
        host.autoplay(2)
        val america = host.civ("America")!!
        val england = host.civ("England")!!
        america.cache.updateViewableTiles()
        val englandSees = england.cache.ourTilesAndNeighboringTiles + england.units.getCivUnits().flatMap { it.viewableTiles }
        assertTrue(englandSees.isNotEmpty())
        assertTrue(englandSees.all { it in america.viewableTiles })
    }

    @Test fun peacePeriodEndsInWarAtTheConfiguredTurn() {
        val host = newHost(warFromTurn = 2)
        val america = host.civ("America")!!
        val germany = host.civ("Germany")!!
        assertEquals(DiplomaticStatus.Peace, america.getDiplomacyManager(germany)!!.diplomaticStatus)
        host.autoplay(1)
        assertEquals(DiplomaticStatus.Peace, america.getDiplomacyManager(germany)!!.diplomaticStatus)
        host.autoplay(1)
        assertEquals(2, host.game.turns)
        assertEquals(DiplomaticStatus.War, america.getDiplomacyManager(germany)!!.diplomaticStatus)
        assertEquals(DiplomaticStatus.DefensivePact, america.getDiplomacyManager(host.civ("England")!!)!!.diplomaticStatus)
    }

    @Test fun groupedStartsPutEachTeamOnItsOwnHalf() {
        val host = newHost()
        val starts = host.game.civilizations.filter { it.isMajorCiv() }.associate { civ ->
            civ.civName to HexMath.hex2WorldCoords(civ.units.getCivUnits().first { it.hasUnique(UniqueType.FoundCity) }.getTile().position)
        }
        val xSpread = starts.values.maxOf { it.x } - starts.values.minOf { it.x }
        val ySpread = starts.values.maxOf { it.y } - starts.values.minOf { it.y }
        val axis = { name: String -> starts[name]!!.let { if (xSpread >= ySpread) it.x else it.y } }
        val allies = teams["Allies"]!!.map(axis)
        val axisTeam = teams["Axis"]!!.map(axis)
        assertTrue("teams overlap: $allies vs $axisTeam", allies.max() <= axisTeam.min() || axisTeam.max() <= allies.min())
    }

    @Test fun randomLeadersKeepSeatsAndDifferBySeed() {
        val rosters = listOf(5L, 6L).map { seed ->
            GameHost.create("r$seed", CreateGameRequest(mapSize = "Tiny", cityStates = 0, teams = teams,
                externalSeats = listOf("America"), seed = seed), dataDir).request.teams
        }
        for (r in rosters) {
            assertTrue("America" in r["Allies"]!!)
            assertEquals(4, r.values.flatten().toSet().size)
            assertEquals(listOf(2, 2), r.values.map { it.size })
        }
        assertTrue(rosters[0] != rosters[1])
    }

    @Test fun overextendedLeaderPaysAndCapturesFromItEarnBounties() {
        val host = newHost()
        host.autoplay(2)
        val (america, england, germany, japan) = listOf("America", "England", "Germany", "Japan").map { host.civ(it)!! }
        assertTrue(listOf(america, england, germany, japan).all { it.cities.size == 1 })
        england.cities.first().moveToCiv(germany) // Axis now holds 3 of 4 cities
        val americaCity = america.cities.first()
        val before = CatchUp.owners(host.game) + (americaCity.location to "Japan") // as if America just took it from Japan
        val goldBefore = america.gold

        val log = CatchUp.apply(host.game, teams, before)

        val penalty = { civ: com.unciv.logic.civilization.Civilization -> civ.temporaryUniques.map { it.unique }.filter { it.startsWith("[-") } }
        assertEquals(listOf("[-25]% [Production] [in all cities]"), penalty(germany))
        assertEquals(1, penalty(japan).size)
        assertTrue(penalty(america).isEmpty())
        assertEquals(100 + 2 * host.game.turns, america.gold - goldBefore)
        assertTrue(america.temporaryUniques.any { it.unique == "[+20]% [Production] [in all cities]" && it.turnsLeft == 5 })
        assertTrue(england.temporaryUniques.none { it.unique.startsWith("[+20]%") }) // no cities left: out of the game
        assertEquals(3, log.size)
    }

    @Test fun cityStatesSitBetweenTheTeamsRichDefendedAndAtWarOnlyWithTeams() {
        val host = GameHost.create("cs", CreateGameRequest(mapSize = "Small", cityStates = 2, teams = teams,
            externalSeats = listOf("America", "Germany"), seed = 11, randomLeaders = false), dataDir)
        val cityStates = host.game.civilizations.filter { it.isCityState }
        assertEquals(2, cityStates.size)
        val majors = host.game.civilizations.filter { it.isMajorCiv() }
        for (cs in cityStates) {
            val city = cs.cities.single()
            for (major in majors) assertEquals(DiplomaticStatus.War, cs.getDiplomacyManager(major)!!.diplomaticStatus)
            for (other in cityStates.filter { it != cs && cs.knows(it) })
                assertTrue("${cs.civName} at war with ${other.civName}", cs.getDiplomacyManager(other)!!.diplomaticStatus != DiplomaticStatus.War)
            assertEquals(listOf("Archer", "Spearman"), cs.units.getCivUnits().filter { it.isMilitary() }.map { it.name }.sorted().toList())
            val rich = city.getCenterTile().getTilesInDistance(2).count { it.tileResource?.resourceType.let { t ->
                t == ResourceType.Luxury || t == ResourceType.Strategic } }
            assertTrue("only $rich rich tiles near ${city.name}", rich >= 3)
            // Closer to the middle than to either team's capital area: each team has a start at least as far away as the other's nearest
            val nearestByTeam = teams.mapValues { (_, names) -> majors.filter { it.civName in names }
                .minOf { it.units.getCivUnits().first().getTile().aerialDistanceTo(city.getCenterTile()) } }
            assertTrue("city-state ${city.name} not between teams: $nearestByTeam", nearestByTeam.values.all { it >= 4 })
        }
    }

    @Test fun diplomacyIntentsAreRejected() {
        val host = newHost()
        host.touch("America")
        val res = host.submitIntents(IntentBatch("America", listOf(Intent("declareWar", target = "England"))))
        assertFalse(res.results.single().accepted)
    }

    @Test fun roundSealsWhenEveryPresentSeatHasCommitted() {
        val host = newHost()
        host.touch("America"); host.touch("Germany")
        val first = host.commit(CommitRequest("America"))
        assertFalse(first.sealed)
        assertEquals(listOf("Germany"), first.waitingFor)
        assertFalse("Intents you can submit" in host.brief("America"))
        assertTrue("Intents you can submit" in host.brief("Germany"))
        val second = host.commit(CommitRequest("Germany"))
        assertTrue(second.sealed)
        assertEquals(0, second.turn)
        assertTrue(second.waitingFor.isEmpty())
        assertEquals(1, host.game.turns)
        assertEquals(mapOf("America" to "PLAN+AI", "Germany" to "PLAN+AI"), second.round!!.seatModes)
    }

    @Test fun offlineSeatNeverBlocksTheRound() {
        val host = newHost()
        host.touch("America") // Germany never connects
        val res = host.commit(CommitRequest("America"))
        assertTrue(res.sealed)
        assertTrue(res.waitingFor.isEmpty())
        assertEquals("AI", res.round!!.seatModes["Germany"])
    }

    @Test fun timerSealsTheRoundAndAiFinishesTheLateSeat() {
        val host = newHost()
        host.touch("America"); host.touch("Germany")
        host.commit(CommitRequest("America"))
        val deadline = host.deadline()!!
        assertNull(host.tick(deadline - 1))
        val round = host.tick(deadline + 1)
        assertNotNull(round)
        assertEquals("PLAN+AI", round!!.seatModes["Germany"])
    }

    @Test fun gamePausesWhenNobodyIsPresent() {
        val host = newHost()
        assertNull(host.tick(System.currentTimeMillis() + 3_600_000))
        assertNull(host.deadline())
        assertEquals(0, host.game.turns)
    }

    @Test fun planIsAppliedAtResolution() {
        val host = newHost(seats = listOf("America"))
        host.touch("America")
        val tech = host.view("America").researchable.first()
        assertTrue(host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = tech)))).results.single().accepted)
        val round = host.commit(CommitRequest("America", delegateRest = false)).round!!
        assertEquals("PLAN", round.seatModes["America"])
        assertTrue(round.intentResults["America"]!!.single().accepted)
    }

    @Test fun restartHonorsTheCommitEvenIfOnlyTheOtherSeatReturns() {
        val host = newHost()
        host.touch("America")
        host.touch("Germany")
        assertFalse(host.commit(CommitRequest("America", delegateRest = false)).sealed)

        val restored = GameHost.restore(File(dataDir, "t"))!!
        restored.touch("Germany")
        val round = restored.commit(CommitRequest("Germany")).round!!
        assertEquals("PLAN", round.seatModes["America"])
        assertTrue(restored.civ("America")!!.cities.isEmpty())

        // The commitment covers only this round. Germany need not wait for America.
        val next = restored.commit(CommitRequest("Germany")).round!!
        assertEquals("AI", next.seatModes["America"])
    }

    @Test fun restartDuringSaveRetriesKeepsResultsForTheDurableTurn() {
        val host = newHost()
        host.touch("America")
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "saved"))))
        host.commit(CommitRequest("America"))
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "pending"))))
        val dir = File(dataDir, "t")
        val blocked = File(dir, "save.txt.tmp")
        assertTrue(blocked.mkdir())
        assertThrows(java.io.IOException::class.java) { host.commit(CommitRequest("America")) }
        assertThrows(java.io.IOException::class.java) { host.tick() }

        val restored = GameHost.restore(dir)!!
        val view = restored.view("America")
        assertEquals(1, view.turn)
        assertTrue(view.committed)
        assertEquals("saved", view.lastOrders.single().intent.text)
        assertEquals("pending", view.plan.single().text)
        assertTrue(blocked.delete())
        restored.touch("America")
        assertNotNull(restored.tick())
        val next = GameHost.restore(dir)!!.view("America")
        assertEquals(2, next.turn)
        assertEquals("pending", next.lastOrders.single().intent.text)
    }

    @Test fun retryingASaveNeverPlaysTheSameCommitTwice() {
        val host = newHost()
        host.touch("America")
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "once"))))
        val dir = File(dataDir, "t")
        val blocked = File(dir, "save.txt.tmp")
        assertTrue(blocked.mkdir())
        assertThrows(java.io.IOException::class.java) { host.commit(CommitRequest("America")) }
        repeat(2) { assertThrows(java.io.IOException::class.java) { host.tick() } }
        assertEquals(1, host.game.turns)
        assertEquals(0, host.summary().turn)
        assertNull(host.deadline())
        assertThrows(java.io.IOException::class.java) { host.view("America") }
        assertThrows(java.io.IOException::class.java) { host.submitIntents(IntentBatch("Germany", emptyList())) }
        assertThrows(java.io.IOException::class.java) { host.commit(CommitRequest("Germany")) }
        assertThrows(java.io.IOException::class.java) { host.autoplay(1) }
        assertThrows(java.io.IOException::class.java) { host.assignSeat("England") }

        assertTrue(blocked.delete())
        host.leave("America") // retry must still finish with nobody connected
        assertEquals(1, host.savedTurn)
        assertEquals("once", host.view("America").lastOrders.single().intent.text)
        val again = GameHost.restore(dir)!!
        assertEquals(listOf(0, 1), again.replay().frames.map { it.turn })
        assertEquals(1, again.game.turns)
        again.touch("Germany")
        assertTrue(again.commit(CommitRequest("Germany", expectedTurn = 1)).sealed)
        assertTrue(again.view("America").lastOrders.isEmpty())
    }

    @Test fun replayWriteFailureCannotRepeatACommittedPlan() {
        val host = newHost()
        host.touch("America")
        val dir = File(dataDir, "t")
        val frames = File(dir, "frames.jsonl")
        val original = File(dir, "original")
        assertTrue(frames.renameTo(original))
        assertTrue(frames.mkdir()) // even a privileged test runner cannot append to a directory
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "once"))))
        assertTrue(host.commit(CommitRequest("America")).sealed)
        assertEquals(1, host.savedTurn)
        val view = host.view("America")
        assertTrue(view.plan.isEmpty())
        assertFalse(view.committed)
        assertEquals("once", view.lastOrders.single().intent.text)
        assertEquals(listOf(0, 1), host.replay().frames.map { it.turn })

        assertTrue(frames.delete())
        assertTrue(original.renameTo(frames))
        frames.appendText("{") // model an interrupted write before the next good frame
        assertTrue(host.commit(CommitRequest("America", expectedTurn = 1)).sealed)
        val restored = GameHost.restore(dir)!!
        assertEquals(2, restored.game.turns)
        assertTrue(restored.view("America").lastOrders.isEmpty())
        assertEquals(listOf(0, 2), restored.replay().frames.map { it.turn })
    }

    @Test fun restartKeepsAcknowledgedPlansAndCommits() {
        val host = newHost()
        host.touch("America"); host.touch("Germany")
        val tech = host.view("America").researchable.first()
        host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = tech))))
        host.commit(CommitRequest("America"))

        val restored = GameHost.restore(File(dataDir, "t"))!!
        assertEquals(0, restored.game.turns)
        restored.touch("America"); restored.touch("Germany")
        assertTrue(restored.summary().seats.first { it.civ == "America" }.committed)
        assertTrue(restored.commit(CommitRequest("Germany")).sealed)
        assertTrue("- research: done" in restored.brief("America"))
        assertEquals(1, restored.game.turns)
    }

    @Test fun staleRequestsCannotChangeTheNextRoundOrItsJournal() {
        val host = newHost(seats = listOf("America"))
        host.touch("America")
        assertTrue(host.commit(CommitRequest("America", expectedTurn = 0)).sealed)
        assertThrows(IllegalStateException::class.java) { host.commit(CommitRequest("America", expectedTurn = 0)) }
        assertThrows(IllegalStateException::class.java) {
            host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "stale")), expectedTurn = 0))
        }
        assertThrows(IllegalStateException::class.java) { host.commit(CommitRequest("America", expectedTurn = 2)) }
        assertFalse(host.summary().seats.first { it.civ == "America" }.committed)
        assertTrue(GameStore(File(dataDir, "t")).load()!!.third.isEmpty())
        assertTrue(host.submitIntents(IntentBatch("America", listOf(Intent("note")), expectedTurn = 1)).results.single().accepted)
        assertTrue(host.commit(CommitRequest("America", expectedTurn = 1)).sealed)
    }

    @Test fun invalidCreationFailsBeforeWritingFiles() {
        val invalid = listOf(
            CreateGameRequest(mapSize = "typo"),
            CreateGameRequest(difficulty = "typo"),
            CreateGameRequest(externalSeats = listOf("America", "America")),
            CreateGameRequest(turnTimer = TurnTimer(earlySeconds = 0)),
            CreateGameRequest(warFromTurn = -1),
            CreateGameRequest(teams = teams + ("Axis" to listOf("not a nation")))
        )
        invalid.forEachIndexed { index, request ->
            assertThrows(IllegalArgumentException::class.java) { GameHost.create("invalid$index", request, dataDir) }
            assertFalse(File(dataDir, "invalid$index").exists())
        }
    }

    @Test fun tornJournalTailIsRepairedBeforeNewAcknowledgedPlans() {
        val host = newHost()
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "first"))))
        val journal = File(dataDir, "t/plans.jsonl")
        journal.appendText("{\"turn\":0,\"batch\":")
        val restored = GameHost.restore(File(dataDir, "t"))!!
        restored.submitIntents(IntentBatch("America", listOf(Intent("note", text = "second"))))
        val twiceRestored = GameHost.restore(File(dataDir, "t"))!!
        twiceRestored.touch("America")
        val result = twiceRestored.commit(CommitRequest("America", delegateRest = false)).round!!
        assertEquals(listOf("first", "second"), result.intentResults["America"]!!.map { it.intent.text })
    }

    @Test fun completedCorruptJournalRecordsFailRecovery() {
        newHost()
        val journal = File(dataDir, "t/plans.jsonl")
        journal.writeText("not json\n")
        assertThrows(IllegalStateException::class.java) { GameHost.restore(File(dataDir, "t")) }
        assertEquals("not json\n", journal.readText())
    }

    @Test fun oldJournalRecordsAreNotReplayedAfterSaveAdvanced() {
        val host = newHost(seats = listOf("America"))
        host.touch("America")
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "old"))))
        val oldJournal = File(dataDir, "t/plans.jsonl").readText()
        host.commit(CommitRequest("America"))
        File(dataDir, "t/plans.jsonl").writeText(oldJournal)
        val restored = GameHost.restore(File(dataDir, "t"))!!
        restored.touch("America")
        assertTrue(restored.commit(CommitRequest("America")).round!!.intentResults["America"]!!.isEmpty())
    }

    private fun eliminate(host: GameHost, name: String) {
        host.civ(name)!!.units.getCivUnits().toList().forEach { it.destroy() }
        assertTrue(host.civ(name)!!.isDefeated())
    }

    @Test fun eliminatedSeatsCannotBlockLivingPlayers() {
        val host = newHost()
        eliminate(host, "Germany")
        host.touch("America"); host.touch("Germany")
        assertThrows(IllegalStateException::class.java) { host.commit(CommitRequest("Germany")) }
        assertThrows(IllegalStateException::class.java) { host.submitIntents(IntentBatch("Germany", listOf(Intent("note")))) }
        assertEquals("Germany", host.view("Germany").me.civ)
        assertTrue(host.view("Germany").eliminated)
        assertFalse(host.view("America").eliminated)
        assertNull(host.view("America").winningTeam)
        assertTrue("eliminated" in host.brief("Germany"))
        assertFalse("Intents you can submit" in host.brief("Germany"))
        assertTrue("Intents you can submit" in host.brief("America"))
        assertTrue(host.commit(CommitRequest("America")).sealed)
    }

    @Test fun eliminatedSpectatorsDoNotKeepAnUnattendedGameRunning() {
        val host = newHost()
        eliminate(host, "Germany")
        host.touch("Germany")
        assertNull(host.tick())
        assertNull(host.deadline())
        assertEquals(0, host.game.turns)
    }

    @Test fun heartbeatStartsTimerWithoutExtendingItAndResumeGetsFreshTimer() {
        val host = newHost()
        val now = System.currentTimeMillis()
        assertFalse("Round deadline" in host.brief("America"))
        assertNull(host.view("America").roundDeadline)
        host.touch("America", now)
        assertEquals(now + 12_000, host.deadline())
        assertTrue("Round deadline ${java.time.Instant.ofEpochMilli(now + 12_000)}" in host.brief("America"))
        host.touch("America", now + 1000)
        assertEquals(now + 12_000, host.deadline())
        assertEquals(now + 12_000, host.view("America").roundDeadline)
        assertEquals(host.summary().roundDeadline, host.view("America").roundDeadline)
        assertNull(host.tick(now + Seat.PRESENT_WINDOW_MS + 1000))
        assertNull(host.deadline())
        assertNull(host.view("America").roundDeadline)
        host.touch("America", now + Seat.PRESENT_WINDOW_MS + 2000)
        assertEquals(now + Seat.PRESENT_WINDOW_MS + 14_000, host.deadline())
        assertFalse(Seat("America", "token", "Allies").presence(1) == Presence.PRESENT)
    }

    @Test fun teamOrderInterleavesTeamsAndTheLeadRotates() {
        val host = newHost()
        val leaders = (0L until 40L).map { seed ->
            val teamSeq = RoundEngine.resolutionOrder(host.game, teams, seed).take(4).map { TeamRules.teamOf(teams, it.civName) }
            assertEquals(teamSeq[0], teamSeq[2])
            assertEquals(teamSeq[1], teamSeq[3])
            assertTrue(teamSeq[0] != teamSeq[1])
            teamSeq[0]
        }
        assertEquals(setOf("Allies", "Axis"), leaders.toSet()) // over 40 rounds both teams lead sometimes
    }
}
