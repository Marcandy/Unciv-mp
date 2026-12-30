package com.unciv.mpserver

import com.unciv.logic.GameInfo
import com.unciv.logic.civilization.Civilization
import com.unciv.ui.screens.victoryscreen.RankingType
import com.unciv.view.GameView
import java.time.Instant

/**
 * Builds what one civ is allowed to know, on top of upstream's com.unciv.view layer
 * (GameView / TileView), which already encodes "legal access to known data".
 *
 * This replaces the v3 GameInfoMasker (clone + strip a whole GameInfo). Because the output is a
 * purpose-built view model, unexplored tiles are simply absent: no terrain leak (v3 A1), no
 * deep clone per recipient (v3 A7), and nothing a client could deserialize into hidden state.
 */
object MaskedView {

    fun build(game: GameInfo, civ: Civilization, teamOf: (String) -> String? = { null }): CivViewDto {
        val gv = GameView(game, civ)
        val ruleset = game.ruleset

        val tiles = game.tileMap.tileList.mapNotNull { tile ->
            val tv = gv.getTile(tile)
            if (!tv.isExplored()) return@mapNotNull null
            val visible = tv.isVisible()
            val units = if (visible) tv.getVisibleUnits().map { VisibleUnitDto(it.name, it.civName) } else emptyList()
            TileDto(
                x = tile.position.x, y = tile.position.y,
                terrain = tv.baseTerrain,
                features = tv.terrainFeatures.toList(),
                visible = visible,
                owner = tv.getOwner()?.civName,
                city = if (tv.isCityCenter()) tv.getCity()?.name else null,
                unit = units.firstOrNull()?.name,
                unitOwner = units.firstOrNull()?.owner,
                visibleUnits = units,
                resource = tv.getViewableResource(gv.civView)?.name,
                improvement = tv.getShownImprovement(),
            )
        }

        val cities = civ.cities.map { city ->
            val cc = city.cityConstructions
            val current = cc.currentConstructionName()
            CityDto(
                city.name, city.location.x, city.location.y, city.population.population, current,
                runCatching { cc.turnsToConstruction(current) }.getOrNull()?.takeIf { it in 0..999 },
                city.isCapital(),
                buildQueue = cc.constructionQueue.toList(),
            )
        }

        val known = game.civilizations
            .filter { it != civ && !it.isBarbarian && !it.isSpectator() && civ.knows(it) }
            .map { other ->
                KnownCivDto(
                    other.civName,
                    civ.getDiplomacyManager(other)?.diplomaticStatus?.name ?: "Unknown",
                    other.isCityState,
                    other.getStatForRanking(RankingType.Score),
                    teamOf(other.civName),
                )
            }

        val researchable = ruleset.technologies.values
            .filter { civ.tech.canBeResearched(it.name) }
            .sortedBy { it.cost }
            .map { it.name }

        val buildOptions = civ.cities.associate { city ->
            val cc = city.cityConstructions
            val buildings = ruleset.buildings.values.filter { it.isBuildable(cc) }.sortedBy { it.cost }.map { it.name }
            val units = ruleset.units.values.filter { it.isBuildable(cc) }.sortedBy { it.cost }.map { it.name }
            city.name to (buildings.take(15) + units.take(10))
        }

        val buyOptions = civ.cities.associate { city ->
            city.name to (ruleset.buildings.values + ruleset.units.values).mapNotNull { item ->
                IntentValidator.price(city, item)?.takeIf { it <= civ.gold }?.let { item.name to it }
            }.sortedBy { it.second }.toMap()
        }.filterValues { it.isNotEmpty() }

        val stats = civ.stats.statsForNextTurn
        val me = OwnCivDto(
            civ = civ.civName,
            gold = civ.gold,
            goldPerTurn = stats.gold.toInt(),
            sciencePerTurn = stats.science.toInt(),
            culturePerTurn = stats.culture.toInt(),
            happiness = civ.getHappiness(),
            researching = civ.tech.currentTechnologyName(),
            researchQueue = civ.tech.techsToResearch.toList(),
            researchTurns = civ.tech.currentTechnologyName()?.let { runCatching { civ.tech.turnsToTech(it) }.getOrNull() },
            techsKnown = civ.tech.techsResearched.size,
            units = civ.units.getCivUnits().groupingBy { it.name }.eachCount(),
            score = civ.getStatForRanking(RankingType.Score),
            team = teamOf(civ.civName),
            culture = civ.policies.storedCulture,
            nextPolicyCost = civ.policies.getCultureNeededForNextPolicy(),
            policies = civ.policies.getAdoptedPolicies().toList(),
            adoptablePolicies = if (!civ.policies.canAdoptPolicy()) emptyList()
                else ruleset.policies.values.filter { civ.policies.isAdoptable(it) }.map { it.name },
        )

        return CivViewDto(
            turn = game.turns, me = me, cities = cities, knownCivs = known,
            researchable = researchable, buildOptions = buildOptions,
            notifications = civ.notifications.map { it.text }.take(20),
            tiles = tiles,
            units = civ.units.getCivUnits().map { UnitOrders.describe(gv, it) }.toList(),
            buyOptions = buyOptions,
        )
    }

    /** Narrated text for LLM seats (lesson from civ6-mcp: models reason better over prose than raw state). */
    fun brief(v: CivViewDto, recentEvents: List<String>): String = buildString {
        val m = v.me
        val canPlan = v.winningTeam == null && !v.eliminated && !v.committed
        appendLine("Turn ${v.turn}. You lead ${m.civ}${m.team?.let { " ($it)" } ?: ""}. Score ${m.score}.")
        v.winningTeam?.let { appendLine("Game over. Team $it won.") }
        if (v.eliminated) appendLine("Your civilization has been eliminated. You can only spectate.")
        v.roundDeadline?.let { appendLine("Round deadline ${Instant.ofEpochMilli(it)}.") }
        appendLine("Plan revision ${v.planRevision}.")
        appendLine("Economy: ${m.gold} gold (${signed(m.goldPerTurn)}/turn), science +${m.sciencePerTurn}, culture +${m.culturePerTurn}, happiness ${m.happiness}.")
        appendLine("Research: ${m.researching ?: "nothing"}${m.researchTurns?.let { " ($it turns)" } ?: ""}${queuedAfter(m.researchQueue)}. Techs known: ${m.techsKnown}.")
        appendLine("Army and workers: " + m.units.entries.joinToString { "${it.value} ${it.key}" }.ifEmpty { "none" } + ".")
        v.units.take(30).forEach { u ->
            appendLine("- ${u.name} ${u.id} at (${u.x},${u.y})" + (if (canPlan && u.canFoundCity) ", can found a city here" else "") +
                (u.movingTo?.let { ", moving to (${it.x},${it.y})" } ?: "") +
                (u.upgradeTo?.takeIf { canPlan }?.let { ", can become $it (${u.upgradeCost} gold)" } ?: "") +
                if (!canPlan || u.attackTargets.isEmpty()) "" else ", can attack " + u.attackTargets.joinToString(" ") { "(${it.x},${it.y})" })
        }
        appendLine("Cities:")
        v.cities.forEach { city ->
            appendLine("- ${city.name}${if (city.isCapital) " (capital)" else ""}: pop ${city.population}, " +
                "building ${city.producing}${city.turnsLeft?.let { " ($it turns)" } ?: ""}${queuedAfter(city.buildQueue)}")
        }
        if (v.knownCivs.isEmpty()) appendLine("You have not met anyone yet.")
        else {
            appendLine("Known civilizations:")
            v.knownCivs.forEach { appendLine("- ${it.civ}${if (it.isCityState) " (city-state)" else ""}${it.team?.let { t -> " [$t]" } ?: ""}: ${it.status}, score ${it.score}") }
        }
        val explored = v.tiles.size
        val foreignUnits = v.tiles.filter { it.visible }.flatMap { tile ->
            tile.visibleUnits.filter { it.owner != m.civ }.map { it to tile }
        }
        appendLine("Map: $explored tiles explored. Foreign units in sight: ${foreignUnits.size}.")
        foreignUnits.take(5).forEach { (unit, tile) -> appendLine("- ${unit.owner} ${unit.name} at (${tile.x},${tile.y})") }
        if (canPlan) {
            appendLine("Researchable now: " + v.researchable.take(8).joinToString())
            v.buildOptions.forEach { (city, opts) -> appendLine("$city can build: " + opts.take(10).joinToString()) }
            v.buyOptions.forEach { (city, opts) -> appendLine("$city can buy: " + opts.entries.take(10).joinToString { "${it.key} (${it.value} gold)" }) }
        }
        appendLine("Culture: ${m.culture} of ${m.nextPolicyCost} for the next policy." +
            if (!canPlan || m.adoptablePolicies.isEmpty()) "" else " You can adopt: " + m.adoptablePolicies.joinToString())
        if (v.planBatches.size > 1) {
            appendLine("Already planned this round. Later batches put builds first and replace earlier research when they specify research.")
            v.planBatches.forEachIndexed { index, orders ->
                appendLine("Batch ${index + 1}: " + orders.joinToString("; ") { it.describe() })
            }
        } else if (v.plan.isNotEmpty()) {
            appendLine("Already planned this round: " + v.plan.joinToString("; ") { it.describe() })
        }
        if (v.committed) appendLine(when (v.committedDelegateRest) {
            true -> "Committed with AI help."
            false -> "Committed without AI help."
            null -> "Committed."
        })
        v.teamPlans.forEach { (civ, plan) -> appendLine("Your teammate $civ plans: " + plan.take(20).joinToString("; ") { it.describe() }) }
        if (v.lastOrders.isNotEmpty()) {
            appendLine("Your orders last round:")
            v.lastOrders.forEach { appendLine("- ${it.intent.type}: ${if (it.accepted) "done" else "NOT done"}, ${it.reason}") }
        }
        if (recentEvents.isNotEmpty()) {
            appendLine("Since your last turn:")
            recentEvents.take(10).forEach { appendLine("- $it") }
        }
        if (canPlan) appendLine("Intents you can submit: research {tech}, build {city,item}, buy {city,item}, policy {policy}, move {unit,x,y}, attack {unit,x,y}, foundCity {unit}, upgrade {unit}, hold {unit}, note {text}. Diplomacy is fixed by team.")
    }

    private fun Intent.describe() = listOfNotNull(type, tech, policy, item, city?.let { "in $it" }, unit?.toString(),
        if (x != null && y != null) "to ($x,$y)" else null, text).joinToString(" ")

    private fun queuedAfter(queue: List<String>) = if (queue.size < 2) "" else ", then " + queue.drop(1).joinToString()

    private fun signed(n: Int) = if (n >= 0) "+$n" else "$n"
}
