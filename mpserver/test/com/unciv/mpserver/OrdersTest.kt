package com.unciv.mpserver

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.nio.file.Files

/** What a player's orders do, and what each seat gets to know about them. */
class OrdersTest {
    companion object { @BeforeClass @JvmStatic fun boot() = bootEngine() }

    private val dataDir = Files.createTempDirectory("mpserver-orders").toFile()
    private val teams = linkedMapOf("Allies" to listOf("America", "England"), "Axis" to listOf("Germany", "Japan"))

    private fun newHost(vararg seats: String) = GameHost.create("o", CreateGameRequest(mapSize = "Tiny", cityStates = 2,
        teams = teams, externalSeats = seats.toList(), seed = 3, warFromTurn = 0, randomLeaders = false), dataDir).also { host -> seats.forEach { host.touch(it) } }

    @Test fun eachSeatLearnsTheFateOfItsOwnOrdersAndNobodyElses() {
        val host = newHost("America", "Germany")
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "attack from the north"))))
        host.submitIntents(IntentBatch("Germany", listOf(Intent("note", text = "hold the line"))))
        assertFalse(host.commit(CommitRequest("America")).sealed)
        val germanReply = host.commit(CommitRequest("Germany"))

        assertEquals(setOf("Germany"), germanReply.round!!.intentResults.keys)
        assertTrue("hold the line" in germanReply.toString())
        assertFalse("attack from the north" in germanReply.toString())
        // America committed first, so its reply came before the round: the brief has to tell it
        assertTrue("Your orders last round" in host.brief("America"))
        assertFalse("Your orders last round" in host.brief("England"))
        assertFalse("attack from the north" in host.view("Germany").toString())
    }

    /** America with a city whose queue holds only what the test puts there. */
    private fun hostWithCity(vararg queue: String): GameHost {
        val host = newHost("America")
        host.autoplay(1)
        host.touch("America")
        val constructions = host.civ("America")!!.cities.single().cityConstructions
        while (!constructions.isQueueEmptyOrIdle()) constructions.removeFromQueue(0, false)
        queue.forEach { constructions.addToQueue(it) }
        return host
    }

    private fun build(host: GameHost, vararg items: String) = host.civ("America")!!.cities.single().name.let { city ->
        host.submitIntents(IntentBatch("America", items.map { Intent("build", city = city, item = it) })).results
    }

    /** Queue right after the plan ran, before end of turn completes or changes anything: the city makes too little for that in one turn. */
    private fun queueAfterRound(host: GameHost): List<String> {
        host.commit(CommitRequest("America", delegateRest = false))
        return host.civ("America")!!.cities.single().cityConstructions.constructionQueue
    }

    @Test fun buildsRunInTheOrderListedAheadOfTheOldQueue() {
        val host = hostWithCity("Worker")
        assertTrue(build(host, "Monument", "Scout", "Warrior").all { it.accepted })
        assertEquals(listOf("Monument", "Scout", "Warrior", "Worker"), queueAfterRound(host))
    }

    private fun mixedQueueAfterBuying(item: String): List<String> {
        val host = hostWithCity("Monument", "Worker")
        val america = host.civ("America")!!
        america.addGold(1000)
        val city = america.cities.single().name
        host.submitIntents(IntentBatch("America", listOf(
            Intent("build", city = city, item = "Scout"),
            Intent("buy", city = city, item = item),
            Intent("build", city = city, item = "Warrior"),
        )))
        val queue = queueAfterRound(host)
        val results = host.view("America").lastOrders
        assertEquals(3, results.size)
        assertTrue(results.toString(), results.all { it.accepted })
        return queue
    }

    @Test fun buyingANewBuildFreesItsSlotForTheNextBuild() {
        assertEquals(listOf("Warrior", "Monument", "Worker"), mixedQueueAfterBuying("Scout"))
    }

    @Test fun buyingAnOldBuildKeepsTheNewBuildsInOrder() {
        assertEquals(listOf("Scout", "Warrior", "Worker"), mixedQueueAfterBuying("Monument"))
    }

    @Test fun aQueuedBuildingCanBeMovedToTheFront() {
        val host = hostWithCity("Worker", "Monument")
        assertTrue(build(host, "Monument").single().accepted)
        assertEquals(listOf("Monument", "Worker"), queueAfterRound(host))
    }

    @Test fun queuesRemainVisibleToTheirOwnerAfterResultsExpireAndTheServerRestarts() {
        val host = hostWithCity("Warrior")
        build(host, "Worker", "Scout")
        host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = "Mining"), Intent("research", tech = "Archery"))))
        repeat(2) { host.commit(CommitRequest("America", delegateRest = false)) }
        val again = restored()
        val view = again.view("America")
        assertTrue(view.lastOrders.isEmpty())
        assertEquals("Worker", view.cities.single().producing)
        assertEquals("Mining", view.me.researching)
        val wire = Json.encodeToString(CivViewDto.serializer(), view)
        assertTrue("missing production queue", """"buildQueue":["Worker","Scout","Warrior"]""" in wire)
        assertTrue("missing research queue", """"researchQueue":["Mining","Archery"]""" in wire)
        val brief = again.brief("America")
        assertTrue("then Scout, Warrior" in brief)
        assertTrue("then Archery" in brief)
        assertFalse("then Scout, Warrior" in again.brief("Germany"))
        assertFalse("then Archery" in again.brief("Germany"))
    }

    @Test fun researchRunsInTheOrderListed() {
        val host = hostWithCity("Worker")
        host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = "Mining"), Intent("research", tech = "Archery"))))
        queueAfterRound(host)
        assertEquals(listOf("Mining", "Archery"), host.civ("America")!!.tech.techsToResearch.toList())
    }

    /** Control: a later batch is a change of mind, and ordering a unit twice means two units. */
    @Test fun aLaterBatchGoesFirstAndUnitsCanRepeat() {
        val host = hostWithCity("Scout")
        build(host, "Worker")
        build(host, "Warrior")
        host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = "Mining"))))
        host.submitIntents(IntentBatch("America", listOf(Intent("research", tech = "Archery"))))
        build(host, "Scout")
        assertEquals(listOf("Scout", "Warrior", "Worker", "Scout"), queueAfterRound(host))
        assertEquals(listOf("Archery"), host.civ("America")!!.tech.techsToResearch.toList())
    }

    // ---- Units. Orders go in as JSON, as a client sends them. ----

    private fun order(host: GameHost, civ: String, intent: String): IntentResult =
        host.submitIntents(Json.decodeFromString(IntentBatch.serializer(), """{"civ":"$civ","intents":[$intent]}""")).results.single()

    private val Json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private fun warrior(host: GameHost) = host.civ("America")!!.units.getCivUnits().first { it.name == "Warrior" }

    @Test fun aPlayerCanFoundTheFirstCityWithoutAiHelp() {
        val host = newHost("America")
        val america = host.civ("America")!!
        val settler = america.units.getCivUnits().first { it.name == "Settler" }
        val spot = settler.getTile()
        order(host, "America", """{"type":"foundCity","unit":${settler.id}}""")
        host.commit(CommitRequest("America", delegateRest = false))
        assertEquals(listOf(spot), america.cities.map { it.getCenterTile() })
    }

    @Test fun aMovedUnitStaysWhereThePlayerSentItWhenTheAiHandlesTheRest() {
        val host = newHost("America")
        val warrior = warrior(host)
        val target = warrior.movement.getReachableTilesInCurrentTurn().filter { warrior.movement.canMoveTo(it) }.last()
        assertTrue(target != warrior.getTile())
        order(host, "America", """{"type":"move","unit":${warrior.id},"x":${target.position.x},"y":${target.position.y}}""")
        host.commit(CommitRequest("America"))
        assertEquals(target, warrior.getTile())
    }

    @Test fun aLongMoveContinuesInLaterRoundsWithoutNewOrders() {
        val host = newHost("America")
        val warrior = warrior(host)
        val target = warrior.getTile().getTilesInDistance(6)
            .filter { it.aerialDistanceTo(warrior.getTile()) >= 3 && warrior.movement.canMoveTo(it) && warrior.movement.canReach(it) }.first()
        order(host, "America", """{"type":"move","unit":${warrior.id},"x":${target.position.x},"y":${target.position.y}}""")
        host.commit(CommitRequest("America"))
        assertTrue(warrior.getTile() != target)
        repeat(8) { if (warrior.getTile() != target) host.commit(CommitRequest("America")) }
        assertEquals(target, warrior.getTile())
    }

    @Test fun aUnitCanAttackAnEnemyItSees() {
        val host = newHost("America")
        val warrior = warrior(host)
        val germany = host.civ("Germany")!!
        val enemy = host.game.tileMap.placeUnitNearTile(warrior.getTile().position, host.game.ruleset.units["Warrior"]!!, germany)!!
        host.civ("America")!!.cache.updateViewableTiles()
        val at = enemy.getTile().position
        val planned = order(host, "America", """{"type":"attack","unit":${warrior.id},"x":${at.x},"y":${at.y}}""")
        assertTrue(planned.reason, planned.accepted)
        val result = host.commit(CommitRequest("America", delegateRest = false)).round!!.intentResults["America"]!!.single()
        // Germany may act first and move away or attack; the seed makes that fixed
        assertTrue(result.reason, result.accepted && "dealt" in result.reason)
        assertTrue(enemy.isDestroyed || enemy.health < 100)
    }

    /** Control: orders to someone else's unit, off the map or at an empty tile are refused, and say nothing about foreign units. */
    @Test fun impossibleUnitOrdersAreRefused() {
        val host = newHost("America")
        val foreign = host.civ("Germany")!!.units.getCivUnits().first()
        val mine = warrior(host)
        val refused = listOf("""{"type":"hold","unit":${foreign.id}}""", """{"type":"hold","unit":999999}""",
            """{"type":"move","unit":${mine.id},"x":9999,"y":9999}""", """{"type":"move","unit":${mine.id}}""",
            """{"type":"foundCity","unit":${mine.id}}""",
            """{"type":"attack","unit":${mine.id},"x":${mine.getTile().position.x},"y":${mine.getTile().position.y}}""")
            .map { order(host, "America", it) }
        assertTrue(refused.none { it.accepted })
        assertEquals(refused[0].reason.replace("${foreign.id}", "ID"), refused[1].reason.replace("999999", "ID"))
    }

    // ---- Culture and gold ----

    @Test fun aPlayerCanSpendCultureOnAPolicyAndGoldOnABuilding() {
        val host = hostWithCity("Worker")
        val america = host.civ("America")!!
        val city = america.cities.single()
        america.addGold(1000 - america.gold)
        america.policies.storedCulture = america.policies.getCultureNeededForNextPolicy()
        order(host, "America", """{"type":"policy","policy":"Tradition"}""")
        order(host, "America", """{"type":"buy","city":"${city.name}","item":"Monument"}""")
        host.commit(CommitRequest("America", delegateRest = false))
        assertTrue(america.policies.isAdopted("Tradition"))
        assertTrue(city.cityConstructions.isBuilt("Monument"))
        assertTrue("gold ${america.gold}", america.gold < 1000)
        assertTrue(america.policies.storedCulture < 10)
    }

    /** Control: what the treasury cannot pay is refused, also when an earlier order of the same plan spent the money. */
    @Test fun nobodySpendsWhatTheyDoNotHave() {
        val host = hostWithCity("Worker")
        val america = host.civ("America")!!
        val city = america.cities.single().name
        america.addGold(-america.gold)
        america.policies.storedCulture = 0
        assertFalse(order(host, "America", """{"type":"buy","city":"$city","item":"Monument"}""").accepted)
        assertFalse(order(host, "America", """{"type":"policy","policy":"Tradition"}""").accepted)
        assertFalse(order(host, "America", """{"type":"buy","city":"Berlin","item":"Monument"}""").accepted)

        val price = america.cities.single().let { host.game.ruleset.buildings["Monument"]!!.getStatBuyCost(it, com.unciv.models.stats.Stat.Gold)!! }
        america.addGold(price + 5)
        order(host, "America", """{"type":"buy","city":"$city","item":"Monument"}""")
        order(host, "America", """{"type":"buy","city":"$city","item":"Warrior"}""")
        host.commit(CommitRequest("America", delegateRest = false))
        assertTrue("gold ${america.gold}", america.gold >= 0)
        assertEquals(1, america.units.getCivUnits().count { it.name == "Warrior" })
    }

    // ---- What AI help may and may not do ----

    private fun surroundWithEnemies(host: GameHost) {
        val germany = host.civ("Germany")!!
        val at = host.civ("America")!!.cities.single().getCenterTile().position
        repeat(5) { host.game.tileMap.placeUnitNearTile(at, host.game.ruleset.units["Swordsman"]!!, germany) }
        host.civ("America")!!.cache.updateViewableTiles()
    }

    @Test fun aiHelpKeepsThePlayersBuildInAThreatenedCity() {
        val host = hostWithCity("Worker")
        surroundWithEnemies(host)
        build(host, "Monument")
        host.commit(CommitRequest("America"))
        assertEquals("Monument", host.civ("America")!!.cities.single().cityConstructions.currentConstructionName())
    }

    /** Control: a threatened city whose player ordered nothing still gets defenders from the AI. */
    @Test fun aiHelpStillDefendsACityThePlayerLeftToIt() {
        val host = hostWithCity("Worker")
        val constructions = host.civ("America")!!.cities.single().cityConstructions
        constructions.currentConstructionIsUserSet = false
        surroundWithEnemies(host)
        host.commit(CommitRequest("America"))
        assertTrue(constructions.constructionQueue.toString(),
            host.game.ruleset.units[constructions.currentConstructionName()]?.isMilitary == true)
    }

    /** America with an Archer in its city, the techs for Composite Bowmen, and 1000 gold. */
    private fun hostWithUpgradableArcher(): GameHost {
        val host = hostWithCity("Worker")
        val america = host.civ("America")!!
        america.units.getCivUnits().filter { it.isMilitary() }.toList().forEach { it.destroy() }
        host.game.tileMap.placeUnitNearTile(america.cities.single().getCenterTile().position, host.game.ruleset.units["Archer"]!!, america)
        for (tech in listOf("Archery", "Mining", "Masonry", "The Wheel", "Mathematics", "Construction"))
            if (!america.tech.isResearched(tech)) america.tech.addTechnology(tech)
        america.addGold(1000 - america.gold)
        return host
    }

    private fun armyOf(host: GameHost) = host.civ("America")!!.units.getCivUnits().filter { it.isMilitary() }.map { it.name }.toList()

    @Test fun aiHelpDoesNotSpendThePlayersGold() {
        val host = hostWithUpgradableArcher()
        host.commit(CommitRequest("America"))
        assertTrue("gold ${host.civ("America")!!.gold}, army ${armyOf(host)}", host.civ("America")!!.gold >= 990)
    }

    @Test fun aPlayerCanUpgradeAUnit() {
        val host = hostWithUpgradableArcher()
        val archer = host.civ("America")!!.units.getCivUnits().first { it.name == "Archer" }
        order(host, "America", """{"type":"upgrade","unit":${archer.id}}""")
        host.commit(CommitRequest("America", delegateRest = false))
        assertEquals(listOf("Composite Bowman"), armyOf(host))
        assertTrue(host.civ("America")!!.gold < 1000)
    }

    // ---- The open plan ----

    private fun submitJson(host: GameHost, json: String) = host.submitIntents(Json.decodeFromString(IntentBatch.serializer(), json))

    private fun restored() = GameHost.restore(java.io.File(dataDir, "o"))!!

    private fun commitJson(host: GameHost, json: String) = host.commit(Json.decodeFromString(CommitRequest.serializer(), json))

    @Test fun aStaleEditCannotDuplicateReplaceOrCommitANewerPlan() {
        val host = newHost("America", "Germany")
        fun first(turn: Int) = """{"civ":"America","expectedTurn":$turn,"expectedRevision":0,"intents":[{"type":"research","tech":"Mining"}]}"""
        submitJson(host, first(0))
        val again = restored()
        again.touch("America")
        again.touch("Germany")
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { submitJson(again, first(0)) }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            submitJson(again, """{"civ":"America","expectedTurn":0,"expectedRevision":0,"replace":true,"intents":[]}""")
        }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            commitJson(again, """{"civ":"America","expectedTurn":0,"expectedRevision":0}""")
        }
        assertEquals("Mining", again.view("America").plan.single().tech)
        assertFalse(again.view("America").committed)
        assertTrue(""""planRevision":1""" in Json.encodeToString(CivViewDto.serializer(), again.view("America")))
        val clear = """{"civ":"America","expectedTurn":0,"expectedRevision":1,"replace":true,"intents":[]}"""
        val result = submitJson(again, clear)
        assertTrue(""""planRevision":2""" in Json.encodeToString(IntentBatchResult.serializer(), result))
        assertTrue(again.view("America").plan.isEmpty())
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { submitJson(restored(), clear) }
        assertFalse(commitJson(again, """{"civ":"America","expectedTurn":0,"expectedRevision":2}""").sealed)
        assertTrue(commitJson(again, """{"civ":"Germany","expectedTurn":0,"expectedRevision":0}""").sealed)
        submitJson(again, first(1))
    }

    @Test fun revisionGuardsNeedATurnAndCountEvenLegacyBatches() {
        val host = newHost("America")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            submitJson(host, """{"civ":"America","expectedRevision":0,"intents":[]}""")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            commitJson(host, """{"civ":"America","expectedRevision":0}""")
        }
        repeat(2) { submitJson(host, """{"civ":"America","intents":[{"type":"note","text":"again"}]}""") }
        assertEquals(2, host.view("America").plan.size)
        assertTrue(commitJson(host, """{"civ":"America","expectedTurn":0,"expectedRevision":2}""").sealed)
    }

    @Test fun commitRetriesCannotSilentlyChangeWhoMovesTheUnits() {
        val host = newHost("America", "Germany")
        val manual = CommitRequest("America", delegateRest = false, expectedTurn = 0)
        assertFalse(host.commit(manual).sealed)
        val again = restored()
        again.touch("Germany")
        again.touch("America")
        assertFalse(again.commit(manual).sealed)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            again.commit(manual.copy(delegateRest = true))
        }
        val wire = Json.encodeToString(CivViewDto.serializer(), again.view("America"))
        assertTrue(""""committedDelegateRest":false""" in wire)
        assertTrue("Committed without AI help" in again.brief("America"))
        assertFalse("Committed without AI help" in again.brief("Germany"))
        assertTrue(again.commit(CommitRequest("Germany")).sealed)
        assertEquals("PLAN", again.view("America").lastMode)
        assertFalse("Committed without AI help" in again.brief("America"))
    }

    @Test fun committedAiHelpIsVisibleEvenWithoutOrders() {
        val host = newHost("America", "Germany")
        host.commit(CommitRequest("America"))
        assertTrue("Committed with AI help" in host.brief("America"))
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            host.commit(CommitRequest("America", delegateRest = false))
        }
        host.commit(CommitRequest("Germany"))
        assertEquals("PLAN+AI", host.view("America").lastMode)
    }

    @Test fun aReopenedPlanDistinguishesSeparateBuildBatchesFromOneQueue() {
        val host = hostWithCity("Monument")
        build(host, "Worker")
        build(host, "Scout")
        val again = restored()
        again.touch("America")
        val view = again.view("America")
        assertEquals(listOf("Worker", "Scout"), view.plan.map { it.item })
        val grouped = view.plan.map { listOf(it) }
        val wire = Json.encodeToString(CivViewDto.serializer(), view)
        assertTrue("missing order groups", """"planBatches":${Json.encodeToString(grouped)}""" in wire)
        assertTrue("Batch 1: build Worker" in again.brief("America"))
        assertTrue("Batch 2: build Scout" in again.brief("America"))
        assertFalse("Batch 1: build Worker" in again.brief("Germany"))
        assertEquals(listOf("Scout", "Worker"), queueAfterRound(again).take(2))
    }

    @Test fun replacingBatchesShowsOnlyAcceptedOrdersInTheirNewGroup() {
        val host = hostWithCity("Monument")
        build(host, "Warrior")
        val city = host.civ("America")!!.cities.single().name
        val orders = listOf("Worker", "Scout").map { Intent("build", city = city, item = it) }
        host.submitIntents(IntentBatch("America", orders + Intent("invalid"), replace = true))
        host.submitIntents(IntentBatch("America", listOf(Intent("invalid"))))
        val view = host.view("America")
        assertEquals(orders, view.plan)
        val wire = Json.encodeToString(CivViewDto.serializer(), view)
        assertTrue("missing single group", """"planBatches":[${Json.encodeToString(orders)}]""" in wire)
        assertEquals(listOf("Worker", "Scout"), queueAfterRound(host).take(2))
    }

    @Test fun aReopenedClientSeesItsPlanAndNobodyElseDoes() {
        val host = newHost("America", "Germany")
        submitJson(host, """{"civ":"America","intents":[{"type":"research","tech":"Mining"}]}""")
        for (h in listOf(host, restored())) {
            assertTrue("research Mining" in h.brief("America"))
            assertFalse("research Mining" in h.brief("Germany"))
        }
    }

    @Test fun aPlayerCanReplaceThePlanBeforeCommittingAlsoAcrossARestart() {
        val host = newHost("America")
        submitJson(host, """{"civ":"America","intents":[{"type":"research","tech":"Mining"},{"type":"note","text":"old"}]}""")
        submitJson(host, """{"civ":"America","replace":true,"intents":[{"type":"note","text":"new"}]}""")
        val again = restored()
        again.touch("America")
        val results = again.commit(CommitRequest("America", delegateRest = false)).round!!.intentResults["America"]!!
        assertEquals(listOf("new"), results.map { it.intent.text })
        assertTrue(again.civ("America")!!.tech.techsToResearch.isEmpty())
    }

    /** Control: without replace, batches still add up, and a committed plan is final. */
    @Test fun plansAddUpUnlessReplacedAndACommittedPlanIsFinal() {
        val host = newHost("America", "Germany")
        submitJson(host, """{"civ":"America","intents":[{"type":"note","text":"one"}]}""")
        submitJson(host, """{"civ":"America","intents":[{"type":"note","text":"two"}]}""")
        host.commit(CommitRequest("America"))
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { submitJson(host, """{"civ":"America","replace":true,"intents":[]}""") }
        host.commit(CommitRequest("Germany"))
        assertTrue(host.brief("America").let { "- note: done" in it })
        assertEquals(2, Regex("- note: done").findAll(host.brief("America")).count())
    }

    // ---- Restart ----

    @Test fun missingFinalFrameDoesNotShortenTheSavedGame() {
        val host = newHost("America")
        host.autoplay(2)
        val history = java.io.File(dataDir, "o/frames.jsonl")
        history.writeText(history.readLines().take(2).joinToString("\n") + "\n{")
        val again = restored()
        val replay = again.replay()
        assertEquals(2, again.summary().turn)
        assertEquals(listOf(0, 1), replay.frames.map { it.turn })
        assertTrue("missing saved turn", """"savedTurn":2""" in Json.encodeToString(ReplayData.serializer(), replay))
        again.autoplay(1)
        assertEquals(listOf(0, 1), replay.frames.map { it.turn })
    }

    @Test fun replayRecordsWhoPlayedEachSeatBeforeAndAfterHandoff() {
        val host = newHost("America", "Germany")
        host.leave("Germany")
        host.commit(CommitRequest("America", delegateRest = false))
        host.assignSeat("England")
        host.touch("England")
        host.commit(CommitRequest("America"))
        host.commit(CommitRequest("England"))
        val frames = restored().replay().frames
        val first = Json.encodeToString(ReplayFrame.serializer(), frames[1])
        assertTrue("missing player mode", """"America":"PLAN"""" in first)
        assertTrue("missing offline seat", """"Germany":"AI"""" in first)
        assertFalse("late joiner shown early", """"England":"AI"""" in first)
        assertTrue(frames[1].offline)
        val next = Json.encodeToString(ReplayFrame.serializer(), frames[2])
        assertTrue("missing late joiner", """"England":"PLAN+AI"""" in next)
    }

    @Test fun replayIncludesResolvedOrdersWithoutReasoningButOmitsPrivateNotes() {
        val host = newHost("America", "Germany")
        host.submitIntents(IntentBatch("America", listOf(
            Intent("research", tech = "Mining"), Intent("note", text = "private")
        )))
        host.commit(CommitRequest("America"))
        host.commit(CommitRequest("Germany"))
        val decisions = host.replay().frames.last().agentDecisions
        assertEquals(listOf("America"), decisions.map { it.civ })
        assertEquals("Mining", decisions.single().results.single().intent.tech)
        assertFalse("private" in decisions.toString())
        assertTrue(host.view("Germany").lastOrders.isEmpty())
        assertEquals(2, host.view("America").lastOrders.size)
        assertEquals(decisions, restored().replay().frames.last().agentDecisions)
    }

    @Test fun replayKeepsReasoningAloneAndSkipsAnEmptySeat() {
        val host = newHost("America", "Germany")
        host.submitIntents(IntentBatch("America", listOf(Intent("note", text = "private")), reasoning = "Wait"))
        host.commit(CommitRequest("America"))
        host.commit(CommitRequest("Germany"))
        val dispatch = host.replay().frames.last().agentDecisions.single()
        assertEquals("Wait", dispatch.reasoning)
        assertTrue(dispatch.results.isEmpty())
    }

    @Test fun aRestartKeepsTheLastResultsAndTheReplay() {
        val host = newHost("America")
        submitJson(host, """{"civ":"America","intents":[{"type":"research","tech":"Mining"}]}""")
        host.commit(CommitRequest("America"))
        host.autoplay(2)
        host.touch("America")
        submitJson(host, """{"civ":"America","intents":[{"type":"note","text":"last"}]}""")
        host.commit(CommitRequest("America"))
        // Restarts pause the clock. Compare the complete briefs with both games paused.
        assertNotNull(host.view("America").roundDeadline)
        host.leave("America")
        val again = restored()
        assertNull(again.view("America").roundDeadline)
        assertEquals(host.brief("America"), again.brief("America"))
        assertEquals(host.view("America").tiles.count { it.visible }, again.view("America").tiles.count { it.visible })
        assertTrue("- note: done" in again.brief("America"))
        assertEquals(listOf(0, 1, 2, 3, 4), again.replay().frames.map { it.turn })
        again.autoplay(1)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), restored().replay().frames.map { it.turn })
    }

    /** Control: a damaged or outdated history never keeps a game from coming back, and never shows the wrong round. */
    @Test fun aDamagedHistoryDoesNotBlockTheRestart() {
        val host = newHost("America")
        submitJson(host, """{"civ":"America","intents":[{"type":"note","text":"old"}]}""")
        host.commit(CommitRequest("America"))
        val files = java.io.File(dataDir, "o")
        val oldResult = java.io.File(files, "result.json").takeIf { it.exists() }?.readText()
        host.autoplay(1)
        java.io.File(files, "frames.jsonl").appendText("{\"turn\":3,\"own")
        oldResult?.let { java.io.File(files, "result.json").writeText(it) }
        val again = restored()
        assertEquals(2, again.game.turns)
        assertFalse("Your orders last round" in again.brief("America"))
        again.autoplay(1)
        java.io.File(files, "result.json").writeText("not json")
        assertEquals(3, restored().game.turns)
    }

    // ---- Team ----

    @Test fun aNoteAboutASettlerDoesNotTellItToHold() {
        val host = newHost("America")
        val settler = host.civ("America")!!.units.getCivUnits().single { it.name == "Settler" }
        order(host, "America", """{"type":"note","text":"expand","unit":${settler.id}}""")
        host.commit(CommitRequest("America"))
        assertEquals(listOf("Washington"), host.view("America").cities.map { it.name })
        assertEquals(Intent("note", text = "expand"), host.view("America").lastOrders.single().intent)
    }

    @Test fun onlyActionFieldsReachTeammatesAndReplaysEvenFromOldJournals() {
        val host = newHost("America", "England")
        val research = """{"type":"research","tech":"Mining","text":"private memo","unit":17,"city":"old selection"}"""
        order(host, "America", research)
        val expected = Intent("research", tech = "Mining")
        assertEquals(listOf(expected), host.view("England").teamPlans["America"])
        val journal = java.io.File(dataDir, "o/plans.jsonl")
        journal.writeText("""{"turn":0,"batch":{"civ":"America","intents":[$research]}}""" + "\n")
        val again = restored()
        assertFalse("private memo" in again.brief("England"))
        assertEquals(listOf(expected), again.view("England").teamPlans["America"])
        again.touch("America")
        again.commit(CommitRequest("America"))
        assertFalse("private memo" in again.replay().frames.last().agentDecisions.toString())
        assertEquals(expected, again.view("America").lastOrders.single().intent)
    }

    @Test fun sharedVisionShowsBothTheEscortAndSettlerButFogHidesBoth() {
        val host = newHost("America", "England")
        host.commit(CommitRequest("England", delegateRest = false))
        host.commit(CommitRequest("America", delegateRest = false))
        val england = host.civ("England")!!
        val tile = england.units.getCivUnits().first { it.name == "Settler" }.getTile()
        val at = tile.position
        assertTrue(tile.getUnits().any { it.name == "Warrior" })
        val germany = host.civ("Germany")!!
        assertFalse(tile.isVisible(germany))
        tile.setExplored(germany, true)
        fun seenBy(civ: String) = host.view(civ).tiles.single { it.x == at.x && it.y == at.y }
        val fog = seenBy("Germany")
        assertFalse(fog.visible)
        assertFalse(Json.encodeToString(TileDto.serializer(), fog).contains("Settler"))
        assertFalse(Json.encodeToString(TileDto.serializer(), fog).contains("Warrior"))

        val seen = seenBy("America")
        assertTrue(seen.visible)
        assertEquals("England", seen.unitOwner)
        assertEquals("Warrior", seen.unit)
        val brief = host.brief("America")
        assertTrue("England Warrior at (${at.x},${at.y})" in brief)
        assertTrue("missing escorted settler", "England Settler at (${at.x},${at.y})" in brief)
        assertTrue("Foreign units in sight: 2." in brief)
        val wire = Json.encodeToString(TileDto.serializer(), seen)
        assertTrue("visibleUnits" in wire && "Settler" in wire)
    }

    @Test fun teammatesSeeEachOthersPlansAndTheEnemyDoesNot() {
        val host = newHost("America", "England", "Germany")
        submitJson(host, """{"civ":"America","intents":[{"type":"research","tech":"Mining"},{"type":"note","text":"my secret"}]}""")
        assertTrue("research Mining" in host.brief("England"))
        assertFalse("my secret" in host.view("England").toString())
        assertFalse("research Mining" in host.brief("Germany"))
        assertFalse("Mining" in host.view("Germany").copy(researchable = emptyList()).toString())
    }
}
