package com.unciv.mpserver

import com.unciv.Constants
import com.unciv.UncivGame
import com.unciv.logic.GameInfo
import com.unciv.logic.GameStarter
import com.unciv.logic.automation.civilization.NextTurnAutomation
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.PlayerType
import com.unciv.logic.civilization.managers.TurnManager
import com.unciv.logic.map.MapParameters
import com.unciv.logic.map.MapSize
import com.unciv.models.metadata.BaseRuleset
import com.unciv.models.metadata.GameParameters
import com.unciv.models.metadata.GameSetupInfo
import com.unciv.models.metadata.Player
import com.unciv.models.ruleset.RulesetCache
import com.unciv.ui.screens.victoryscreen.RankingType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.util.UUID

enum class Presence { PRESENT, OFFLINE }

class Seat(val civ: String, val token: String, val team: String?) {
    /** Last authenticated request. A seat is PRESENT while this is recent; 0 = explicitly left. */
    @Volatile var lastSeen: Long = 0

    fun presence(now: Long): Presence = if (lastSeen != 0L && now - lastSeen < PRESENT_WINDOW_MS) Presence.PRESENT else Presence.OFFLINE

    companion object { const val PRESENT_WINDOW_MS = 120_000L }
}

/**
 * One authoritative game, Plan & Commit. Every method must run on the single game thread
 * ([gameThread]): Unciv's engine is not thread-safe and reaches through UncivGame.Current.
 *
 * Round lifecycle:
 * 1. Planning: PRESENT seats submit intents (checked, buffered, logged) and commit.
 * 2. Sealing: when every PRESENT seat has committed, or the turn timer runs out. With nobody present the
 *    game pauses; it never waits for a seat that is not there.
 * 3. Resolution ([RoundEngine]): plans applied in a seeded, team-interleaved order. A seat that did not
 *    commit in time, or asked for it, gets AI stewardship for the rest. Full AI covers uncommitted OFFLINE seats.
 */
class GameHost private constructor(
    val gameId: String,
    val request: CreateGameRequest,
    private val store: GameStore,
    seats: Map<String, Seat>,
) {
    var seats: Map<String, Seat> = seats
        private set
    lateinit var game: GameInfo
        private set
    /** Accepted intents per seat, one list per submitted batch: order matters within a batch (see [IntentValidator.applyPlan]). */
    private val plans = HashMap<String, MutableList<List<Intent>>>()
    private val planRevisions = HashMap<String, Int>()
    private val reasoning = HashMap<String, String>()
    private val commits = HashMap<String, CommitRequest>()
    private var roundOpenedAt = System.currentTimeMillis()
    private var paused = true
    private var events: Map<String, List<String>> = emptyMap()
    /** Every overextension and bounty applied so far (not persisted; for benches and logs). */
    val catchUpLog = ArrayList<String>()
    private val frames = ArrayList<ReplayFrame>()
    private var lastResult: LastRound? = null
    private data class PendingSave(val result: LastRound, val seatMs: Long, val aiMs: Long, val turnMs: Long)
    private var pendingSave: PendingSave? = null
    var winningTeam: String? = null
        private set

    private var closed = false

    private data class PublishedRound(val turn: Int, val ended: Boolean = false)
    private val published = MutableStateFlow(PublishedRound(0))
    val savedTurn: Int get() = published.value.turn

    /** Polls can wait off the game thread, including when a game ends without advancing the turn. */
    suspend fun awaitTurnAfter(after: Int) {
        published.first { it.ended || it.turn > after }
    }

    companion object {
        const val MAX_PLAN = 500

        fun create(gameId: String, requested: CreateGameRequest, dataDir: File): GameHost {
            val problems = requested.problems()
            val ruleset = RulesetCache[BaseRuleset.Civ_V_GnK.fullName]!!
            require(problems.isEmpty()) { problems.joinToString("; ") }
            require(requested.mapSize in MapSize.names()) { "unknown mapSize: ${requested.mapSize}" }
            require(requested.difficulty in ruleset.difficulties) { "unknown difficulty: ${requested.difficulty}" }
            require(requested.teams.values.flatten().all { ruleset.nations[it]?.isMajorCiv == true }) {
                "teams must contain major nations from Gods & Kings"
            }
            val request = if (!requested.randomLeaders) requested else requested.copy(teams = TeamRules.randomizeTeams(
                requested.teams, requested.externalSeats,
                RulesetCache[BaseRuleset.Civ_V_GnK.fullName]!!.nations.values.filter { it.isMajorCiv }.map { it.name }, requested.seed))
            val seats = request.externalSeats.associateWith { Seat(it, UUID.randomUUID().toString(), TeamRules.teamOf(request.teams, it)) }
            val host = GameHost(gameId, request, GameStore(File(dataDir, gameId)), seats)
            host.game = host.startGame()
            host.store.writeMeta(GameMeta(gameId, request, seats.mapValues { it.value.token }))
            host.store.writeSave(host.game)
            host.recordFrame()
            return host
        }

        /** Rebuilds a game from disk after a restart: last round boundary + acknowledged plans. */
        fun restore(dir: File): GameHost? {
            val store = GameStore(dir)
            val (meta, game, planLog) = store.load() ?: return null
            val seats = meta.seatTokens.mapValues { (civ, token) -> Seat(civ, token, TeamRules.teamOf(meta.request.teams, civ)) }
            val host = GameHost(meta.gameId, meta.request, store, seats)
            host.game = game
            UncivGame.Current.gameInfo = game
            // Loading computes sight civ by civ, before teammates' units have any: shared vision needs a second pass
            game.civilizations.filter { it.isMajorCiv() && it.isAlive() }.forEach { it.cache.updateViewableTiles() }
            host.lastResult = store.readResult(game.turns)
            host.frames += store.readFrames(game.turns)
            if (game.turns > 0) host.updateEvents()
            for (entry in planLog) {
                entry.batch?.let { host.bufferBatch(IntentValidator.forPlan(it)) }
                entry.commit?.let { host.commits[it.civ] = it }
            }
            // A seat given out after the last save is still an AI civ in that save
            for (civ in seats.keys) host.civ(civ)?.playerType = PlayerType.Human
            host.winningTeam = TeamRules.winningTeam(game, meta.request.teams)
            host.published.value = PublishedRound(game.turns, host.winningTeam != null)
            return host
        }
    }

    private fun startGame(): GameInfo {
        val nations = request.teams.values.flatten()
        val unknown = nations.filter { RulesetCache[BaseRuleset.Civ_V_GnK.fullName]!!.nations[it]?.isMajorCiv != true }
        require(unknown.isEmpty()) { "not major nations in Gods & Kings: $unknown" }
        val params = GameParameters().apply {
            difficulty = request.difficulty
            numberOfCityStates = request.cityStates
            noBarbarians = false
            players = ArrayList(nations.map { Player(it, if (it in seats) PlayerType.Human else PlayerType.AI) })
            // Unciv needs one human player; an all-AI game (bench) gets a spectator, which never acts
            if (seats.isEmpty()) players.add(Player(Constants.spectator, PlayerType.Human))
            baseRuleset = BaseRuleset.Civ_V_GnK.fullName
            if (request.fixedTeams) mods = linkedSetOf(TeamRules.MOD_NAME)
            victoryTypes = ArrayList(RulesetCache.getComplexRuleset(this).victories.keys)
        }
        val mapParams = MapParameters().apply {
            mapSize = MapSize(request.mapSize)
            seed = request.seed
            noRuins = false
        }
        val game = GameStarter.startNewGame(GameSetupInfo(params, mapParams))
        UncivGame.Current.gameInfo = game
        if (request.groupedStarts) TeamRules.groupStarts(game, request.teams, request.seed)
        if (request.contestedCityStates) TeamRules.placeContestedCityStates(game, request.teams, request.seed)
        if (request.fixedTeams) TeamRules.applyAtStart(game, request.teams, atWar = request.warFromTurn <= 0)
        return game
    }

    // ---------------- Views ----------------

    fun civ(name: String): Civilization? = game.civilizations.firstOrNull { it.civName == name }

    fun touch(civName: String, now: Long = System.currentTimeMillis()) {
        val seat = seats[civName] ?: return
        seat.lastSeen = now
        if (paused && winningTeam == null && civ(civName)?.isAlive() == true) {
            paused = false
            roundOpenedAt = now
        }
    }

    private fun presentPlayers(now: Long) = seats.values.filter {
        it.presence(now) == Presence.PRESENT && civ(it.civ)?.isAlive() == true
    }

    /** The engine may be one turn ahead of the last durable, published state. */
    private fun requireSaved() {
        if (pendingSave != null) throw IOException("Waiting for the resolved round to be saved")
    }

    private fun checkTurn(expectedTurn: Int?) {
        requireSaved()
        check(expectedTurn == null || expectedTurn == game.turns) {
            "expected turn $expectedTurn but current turn is ${game.turns}; refresh your view"
        }
    }

    private fun revision(seat: String) = planRevisions[seat] ?: 0

    private fun checkRevision(seat: String, turn: Int?, expected: Int?) {
        if (expected == null) return
        require(turn != null) { "expectedRevision requires expectedTurn" }
        check(expected == revision(seat)) { "plan changed this turn, refresh your view" }
    }

    fun view(civName: String): CivViewDto {
        requireSaved()
        val batches = plans[civName].orEmpty().toList()
        val player = civ(civName) ?: error("Unknown civ $civName")
        return MaskedView.build(game, player) { TeamRules.teamOf(request.teams, it) }
            .copy(lastOrders = lastResult?.intentResults?.get(civName).orEmpty(), lastMode = lastResult?.seatModes?.get(civName),
                plan = batches.flatten(), planBatches = batches, committed = civName in commits,
                teamPlans = teamPlans(civName), planRevision = revision(civName),
                committedDelegateRest = commits[civName]?.delegateRest,
                winningTeam = winningTeam, eliminated = !player.isAlive(), roundDeadline = deadline())
    }

    private fun teamPlans(civName: String): Map<String, List<Intent>> {
        val team = TeamRules.teamOf(request.teams, civName)
        if (!request.fixedTeams || team == null) return emptyMap()
        return seats.values.filter { it.civ != civName && it.team == team }
            .associate { seat -> seat.civ to plans[seat.civ].orEmpty().flatten().filter { it.type != "note" } }
            .filterValues { it.isNotEmpty() }
    }

    fun brief(civName: String): String = MaskedView.brief(view(civName), events[civName].orEmpty())

    fun deadline(): Long? = if (closed || paused || winningTeam != null || pendingSave != null) null
        else roundOpenedAt + request.turnTimer.secondsFor(game.turns) * 1000L

    fun summary(now: Long = System.currentTimeMillis()) = GameSummary(
        gameId, savedTurn,
        seats.values.map { SeatInfo(it.civ, it.team, "external", it.presence(now).name, it.civ in commits) } +
            game.civilizations.filter { it.isMajorCiv() && it.civName !in seats }
                .map { SeatInfo(it.civName, TeamRules.teamOf(request.teams, it.civName), "unciv-ai", Presence.PRESENT.name) },
        deadline(),
        winningTeam,
        closed,
    )

    // ---------------- Planning ----------------

    fun submitIntents(batch: IntentBatch): IntentBatchResult {
        checkTurn(batch.expectedTurn)
        val civ = civ(batch.civ) ?: error("Unknown civ ${batch.civ}")
        require(batch.civ in seats) { "${batch.civ} is not an external seat" }
        check(winningTeam == null && !closed) { "game is over" }
        check(civ.isAlive()) { "${batch.civ} is eliminated" }
        check(batch.civ !in commits) { "${batch.civ} already committed turn ${game.turns}" }
        checkRevision(batch.civ, batch.expectedTurn, batch.expectedRevision)
        val kept = if (batch.replace) 0 else plans[batch.civ].orEmpty().sumOf { it.size }
        require(batch.intents.size + kept <= MAX_PLAN) { "plan larger than $MAX_PLAN intents" }
        // Durable before acknowledged: a crash re-applies it on restore.
        val plan = IntentValidator.forPlan(batch)
        store.appendPlan(PlanLogEntry(game.turns, batch = plan))
        val results = bufferBatch(plan, civ)
        return IntentBatchResult(game.turns, results, revision(batch.civ))
    }

    private fun bufferBatch(batch: IntentBatch, civ: Civilization = civ(batch.civ)!!): List<IntentResult> {
        val results = batch.intents.map { intent ->
            val problem = IntentValidator.check(civ, intent)
            IntentResult(intent, problem == null, problem ?: "planned for turn ${game.turns}")
        }
        if (batch.replace) { plans.remove(batch.civ); reasoning.remove(batch.civ) }
        val accepted = results.filter { it.accepted }.map { it.intent }
        if (accepted.isNotEmpty()) plans.getOrPut(batch.civ) { ArrayList() }.add(accepted)
        batch.reasoning?.let { reasoning[batch.civ] = it.take(IntentValidator.MAX_NOTE) }
        // Restore also calls bufferBatch. Replacing a plan must never make an old revision valid again.
        planRevisions[batch.civ] = revision(batch.civ) + 1
        return results
    }

    fun commit(req: CommitRequest): CommitResult {
        checkTurn(req.expectedTurn)
        require(req.civ in seats) { "${req.civ} is not an external seat" }
        check(winningTeam == null && !closed) { "game is over" }
        check(civ(req.civ)?.isAlive() == true) { "${req.civ} is eliminated" }
        checkRevision(req.civ, req.expectedTurn, req.expectedRevision)
        val previous = commits[req.civ]
        if (previous == null) {
            store.appendPlan(PlanLogEntry(game.turns, commit = req))
            commits[req.civ] = req
        } else {
            check(previous.delegateRest == req.delegateRest) {
                "already committed with delegateRest=${previous.delegateRest} for turn ${game.turns}"
            }
        }
        val turnBefore = game.turns
        val result = tick()
        // Other seats' orders are secret, above all from the enemy: they read their own in the view
        val ownResult = result?.copy(intentResults = result.intentResults.filterKeys { it == req.civ })
        return CommitResult(turnBefore, result != null, if (result == null) waitingFor() else emptyList(), ownResult)
    }

    /**
     * Gives out [civName] with a new token: a lost or leaked token stops working, an AI civ becomes a player's seat.
     * Its open plan stays. The AI keeps playing it until the new player shows up.
     */
    fun assignSeat(civName: String): Seat {
        requireSaved()
        check(winningTeam == null && !closed) { "game is over" }
        val team = requireNotNull(TeamRules.teamOf(request.teams, civName)) { "$civName is not on any team" }
        val civ = civ(civName)!!
        check(civ.isAlive()) { "$civName is eliminated" }
        val seat = Seat(civName, UUID.randomUUID().toString(), team)
        val updated = seats + (civName to seat)
        store.writeMeta(GameMeta(gameId, request, updated.mapValues { it.value.token }))
        civ.playerType = PlayerType.Human
        seats = updated
        return seat
    }

    /** Seat leaves: from now on its civ is played by the AI and no round waits for it. */
    fun leave(civName: String) {
        seats[civName]?.lastSeen = 0
        tick()
    }

    /** Ends the game without a winner. A request that already holds this host must not touch the engine any more. */
    fun close() {
        store.markClosed()
        closed = true
        published.value = PublishedRound(savedTurn, ended = true)
    }

    private fun waitingFor(now: Long = System.currentTimeMillis()) =
        presentPlayers(now).filter { it.civ !in commits }.map { it.civ }

    /** Seals and resolves the round when it is due. Called on every commit and once a second by the scheduler. */
    fun tick(now: Long = System.currentTimeMillis()): RoundResult? {
        if (winningTeam != null || closed) return null
        pendingSave?.let { return saveRound(it) }
        val present = presentPlayers(now)
        if (present.isEmpty()) {
            // Nobody to wait for, and nobody to play for: pause rather than let the world run unattended.
            paused = true
            return null
        }
        if (paused) { paused = false; roundOpenedAt = now }
        val allCommitted = present.all { it.civ in commits }
        if (!allCommitted && now < deadline()!!) return null
        return resolveRound(now)
    }

    // ---------------- Resolution ----------------

    private fun resolveRound(now: Long = System.currentTimeMillis()): RoundResult {
        val turnAtStart = game.turns
        val order = RoundEngine.resolutionOrder(game, request.teams, request.seed * 1_000_003 + turnAtStart)
        val modes = HashMap<String, String>()
        val results = HashMap<String, List<IntentResult>>()
        var seatMs = 0L
        var aiMs = 0L

        val ownersBefore = CatchUp.owners(game)
        val totalMs = timed {
            RoundEngine.resolve(game, order) { civ ->
                val seat = seats[civ.civName]
                if (seat == null) {
                    aiMs += timed { TurnManager(civ).automateTurn() }
                    return@resolve
                }
                seatMs += timed {
                    val planned = IntentValidator.applyPlan(civ, plans[civ.civName].orEmpty())
                    results[civ.civName] = planned
                    val commit = commits[civ.civName]
                    // A restart resets presence, but a durable commit still governs this round.
                    val fullAI = commit == null && seat.presence(now) == Presence.OFFLINE
                    if (fullAI) UnitOrders.cancelMoves(civ)
                    val ordered = UnitOrders.continueMoves(civ, planned.filter { it.accepted }.mapNotNull { it.intent.unit }.toSet())
                    UnitOrders.finish(civ, ordered)
                    modes[civ.civName] = when {
                        fullAI -> {
                            NextTurnAutomation.automateCivMoves(civ); "AI"
                        }
                        commit == null || commit.delegateRest -> {
                            // Stewardship: units and empty queues, no diplomacy or spending
                            steward(civ); "PLAN+AI"
                        }
                        else -> "PLAN"
                    }
                }
            }
            if (request.fixedTeams && game.turns == request.warFromTurn) TeamRules.startWar(game, request.teams)
            if (request.fixedTeams && request.catchUp && game.turns > request.warFromTurn)
                catchUpLog += CatchUp.apply(game, request.teams, ownersBefore)
        }

        val pending = PendingSave(LastRound(turnAtStart, modes, results), seatMs, aiMs, totalMs - seatMs - aiMs)
        pendingSave = pending
        return saveRound(pending)
    }

    /** Retried by tick on storage failure. Never re-run the engine for a resolved round. */
    private fun saveRound(pending: PendingSave): RoundResult {
        val (turnAtStart, modes, results) = pending.result
        store.writeResult(pending.result)
        var saveBytes = 0
        val saveMs = timed { saveBytes = store.writeSave(game) }
        store.clearPlans()
        lastResult = pending.result

        winningTeam = TeamRules.winningTeam(game, request.teams)
        updateEvents()
        val timings = TurnTimings(turnAtStart, pending.seatMs, pending.aiMs, pending.turnMs, saveMs, saveBytes)
        val result = RoundResult(turnAtStart, timings, modes, results, winningTeam)
        recordFrame(timings, modes)

        plans.clear()
        planRevisions.clear()
        reasoning.clear()
        commits.clear()
        pendingSave = null
        roundOpenedAt = System.currentTimeMillis()
        published.value = PublishedRound(game.turns, winningTeam != null)
        return result
    }

    /**
     * AI help for a seat that is still in the game. The engine's version may replace the current build of a threatened
     * city and pay for unit upgrades; both are the player's to decide, so builds they set and their gold are put back.
     */
    private fun steward(civ: Civilization) {
        val queues = civ.cities.map { it.cityConstructions }
            .filter { it.currentConstructionIsUserSet && !it.isQueueEmptyOrIdle() }
            .associateWith { it.constructionQueue.toList() }
        val treasury = civ.gold.coerceAtLeast(0)
        civ.addGold(-treasury)
        try {
            NextTurnAutomation.automateCivMoves(civ, tradeAndChangeState = false)
        } finally {
            civ.addGold(treasury)
        }
        for ((constructions, queue) in queues) if (constructions.constructionQueue != queue)
            constructions.editQueue { clear(); addAll(queue) }
    }

    /** Notifications are part of the save, so this also works after a restart. */
    private fun updateEvents() {
        events = seats.keys.associateWith { s -> civ(s)?.notifications?.map { it.text }?.take(30).orEmpty() }
    }

    /** Admin/bench: every seat leaves and the world runs [turns] rounds with no one waiting. */
    fun autoplay(turns: Int, expectedTurn: Int? = null): List<RoundResult> {
        require(expectedTurn == null || expectedTurn >= 0) { "expectedTurn must be non-negative" }
        checkTurn(expectedTurn)
        require(turns in 1..1000) { "turns must be 1-1000" }
        check(!closed && winningTeam == null) { "game is over" }
        seats.values.forEach { it.lastSeen = 0 }
        paused = true
        val out = ArrayList<RoundResult>()
        repeat(turns) { if (winningTeam == null) out += resolveRound() }
        return out
    }

    // ---------------- Replay (admin only: it shows the whole map) ----------------

    private val civOrder: List<Civilization> by lazy { game.civilizations.filter { !it.isSpectator() } }

    private fun recordFrame(timings: TurnTimings? = null, modes: Map<String, String> = emptyMap()) {
        val index = civOrder.withIndex().associate { it.value.civName to it.index }
        val frame = ReplayFrame(
            turn = game.turns,
            owners = game.tileMap.tileList.map { t -> t.getOwner()?.let { index[it.civName] } ?: -1 },
            cities = civOrder.flatMap { c -> c.cities.map { CityMarker(it.location.x, it.location.y, it.name, index[c.civName]!!, it.population.population) } },
            units = civOrder.flatMap { c -> c.units.getCivUnits().map { UnitMarker(it.getTile().position.x, it.getTile().position.y, index[c.civName]!!, it.isMilitary()) } },
            scores = civOrder.filter { it.isMajorCiv() }.associate { it.civName to it.getStatForRanking(RankingType.Score) },
            timings = timings,
            agentDecisions = seats.keys.mapNotNull { civ ->
                val orders = lastResult?.intentResults?.get(civ).orEmpty().filterNot { it.intent.type == "note" }
                val why = reasoning[civ]?.takeIf { it.isNotBlank() }
                if (orders.isEmpty() && why == null) null else AgentDecision(civ, why, orders)
            },
            events = events.flatMap { (civ, list) -> list.map { "$civ: $it" } }.take(30),
            offline = modes.values.any { it == "AI" },
            seatModes = seats.keys.associateWith { modes[it] },
        )
        frames += frame
        store.appendFrame(frame)
    }

    fun replay(): ReplayData = ReplayData(
        gameId, request.mapSize,
        game.tileMap.tileList.map { ReplayTile(it.position.x, it.position.y, it.baseTerrain, it.terrainFeatures.toList()) },
        civOrder.map { c ->
            val outer = runCatching { c.nation.getOuterColor() }.getOrNull()
            val inner = runCatching { c.nation.getInnerColor() }.getOrNull()
            CivColor(c.civName, outer?.let { "#" + it.toString().take(6) } ?: "#888888",
                inner?.let { "#" + it.toString().take(6) } ?: "#222222", c.isCityState)
        },
        seats.keys.toList(),
        frames.toList(),
        savedTurn = savedTurn,
    )
}

inline fun timed(block: () -> Unit): Long {
    val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000
}
