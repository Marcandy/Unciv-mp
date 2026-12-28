package com.unciv.mpserver

import com.unciv.logic.city.City
import com.unciv.logic.civilization.Civilization
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.INonPerpetualConstruction
import com.unciv.models.stats.Stat

/**
 * Every intent is an authorisation question first (is it yours, is it allowed for you to know),
 * then a legality question (does the engine allow it). Humans, bots and modified clients all go
 * through the same gate.
 *
 * Plan & Commit uses it twice: [check] on submit (read-only, immediate feedback against the planning
 * snapshot) and [apply] at resolution, which re-checks because earlier civs in the order may have
 * changed the world.
 */
object IntentValidator {

    /** A client may reuse a form across order types. Only fields for the selected action
     * may influence other units or appear in shared plans and replays. */
    fun forPlan(batch: IntentBatch): IntentBatch = batch.copy(intents = batch.intents.map { order ->
        with(order) {
            when (type) {
                "research" -> Intent(type, tech = tech)
                "build", "buy" -> Intent(type, city = city, item = item)
                "policy" -> Intent(type, policy = policy)
                "move", "attack" -> Intent(type, unit = unit, x = x, y = y)
                "hold", "foundCity", "upgrade" -> Intent(type, unit = unit)
                "note" -> Intent(type, text = text)
                else -> order // unsupported types are rejected by check
            }
        }
    })

    /** Null when the intent is acceptable right now, otherwise the reason it is not. Never mutates. */
    fun check(civ: Civilization, intent: Intent): String? {
        val ruleset = civ.gameInfo.ruleset
        return when (intent.type) {
            "research" -> {
                val name = intent.tech ?: return "missing tech"
                val tech = ruleset.technologies[name] ?: return "no such tech '$name'"
                if (civ.tech.isResearched(name)) return "$name already researched"
                if (civ.tech.getRequiredTechsToDestination(tech).isEmpty()) return "$name cannot be researched"
                null
            }

            "build" -> {
                val cityName = intent.city ?: return "missing city"
                val item = intent.item ?: return "missing item"
                // Authorisation: only your own cities. A foreign city name is indistinguishable from a missing one.
                val city = civ.cities.firstOrNull { it.name == cityName } ?: return "you have no city '$cityName'"
                val construction = construction(civ, item) ?: return "no such building or unit '$item'"
                // A building already in the queue can still be moved to the front
                val movable = construction is Building && item in city.cityConstructions.constructionQueue
                if (!movable && !city.cityConstructions.canAddToQueue(construction))
                    return "$cityName cannot build $item now"
                null
            }

            "buy" -> {
                val cityName = intent.city ?: return "missing city"
                val item = intent.item ?: return "missing item"
                val city = civ.cities.firstOrNull { it.name == cityName } ?: return "you have no city '$cityName'"
                val construction = construction(civ, item) ?: return "no such building or unit '$item'"
                val price = price(city, construction) ?: return "$item cannot be bought in $cityName now"
                if (price > civ.gold) "$item costs $price gold, you have ${civ.gold}" else null
            }

            "policy" -> {
                val name = intent.policy ?: return "missing policy"
                val policy = ruleset.policies[name] ?: return "no such policy '$name'"
                if (!civ.policies.isAdoptable(policy)) return "$name cannot be adopted now"
                if (!civ.policies.canAdoptPolicy())
                    return "a policy costs ${civ.policies.getCultureNeededForNextPolicy()} culture, you have ${civ.policies.storedCulture}"
                null
            }

            "declareWar", "makePeace" -> "diplomacy is fixed in team games"

            "note" -> if ((intent.text?.length ?: 0) > MAX_NOTE) "note longer than $MAX_NOTE characters" else null

            in UnitOrders.TYPES -> UnitOrders.check(civ, intent)

            else -> "unknown intent type '${intent.type}'"
        }
    }

    /**
     * Applies a seat's whole plan. A batch is an ordered list: its first build is built first and its techs are
     * researched in turn. A later batch is a newer decision: its builds go in front and its research replaces the rest.
     */
    fun applyPlan(civ: Civilization, batches: List<List<Intent>>): List<IntentResult> = batches.flatMap { batch ->
        val done = Progress()
        batch.map { apply(civ, it, done) }
    }

    /** What earlier intents of the same batch already did. */
    private class Progress {
        val builds = HashMap<String, Int>()
        var research = false
    }

    private fun apply(civ: Civilization, intent: Intent, done: Progress): IntentResult {
        check(civ, intent)?.let { return IntentResult(intent, false, it) }
        val message = when (intent.type) {
            "research" -> {
                val path = civ.tech.getRequiredTechsToDestination(civ.gameInfo.ruleset.technologies[intent.tech]!!).map { it.name }
                if (!done.research) civ.tech.techsToResearch.clear()
                done.research = true
                val added = path.filter { it !in civ.tech.techsToResearch }
                civ.tech.techsToResearch.addAll(added)
                when {
                    intent.tech == civ.tech.techsToResearch.first() -> "researching ${intent.tech}"
                    added.size <= 1 -> "${intent.tech} queued after ${civ.tech.techsToResearch.first()}"
                    else -> "queued ${added.size} techs toward ${intent.tech}"
                }
            }
            "build" -> {
                val city = civ.cities.first { it.name == intent.city }
                val constructions = city.cityConstructions
                val item = construction(civ, intent.item!!)!!
                val position = done.builds[city.id] ?: 0
                // Buildings are unique, so a queued one moves; ordering a unit again means one more of it
                val queuedAt = if (item is Building) constructions.constructionQueue.indexOf(item.name) else -1
                if (queuedAt in 0 until position) return IntentResult(intent, false, "${item.name} is already in this plan for ${city.name}")
                if (queuedAt >= 0) constructions.moveEntryToTop(queuedAt)
                else constructions.addToQueue(item, addToTop = true)
                repeat(position) { constructions.lowerPriority(it) }
                done.builds[city.id] = position + 1
                if (position == 0) "${city.name} now building ${item.name}" else "${item.name} is number ${position + 1} in ${city.name}'s queue"
            }
            "buy" -> {
                val city = civ.cities.first { it.name == intent.city }
                val constructions = city.cityConstructions
                val queuedAt = constructions.constructionQueue.indexOf(intent.item)
                val goldBefore = civ.gold
                val bought = constructions.purchaseConstruction(construction(civ, intent.item!!)!!,
                    queuedAt, automatic = false)
                if (!bought) return IntentResult(intent, false, "${intent.item} could not be placed in ${intent.city}")
                // A purchase removes its queue entry. Only this batch's builds count toward the next slot.
                val builds = done.builds[city.id] ?: 0
                if (queuedAt in 0 until builds) done.builds[city.id] = builds - 1
                "bought ${intent.item} in ${intent.city} for ${goldBefore - civ.gold} gold"
            }
            "policy" -> {
                civ.policies.adopt(civ.gameInfo.ruleset.policies[intent.policy]!!)
                "adopted ${intent.policy}"
            }
            in UnitOrders.TYPES -> UnitOrders.apply(civ, intent)
            else -> "noted"
        }
        return IntentResult(intent, true, message)
    }

    /** Price in gold, or null when [item] cannot be bought in [city] now, whatever the treasury holds. */
    fun price(city: City, item: INonPerpetualConstruction): Int? {
        if (!item.canBePurchasedWithStat(city, Stat.Gold)) return null
        // Asked as if the item were free, so that "not enough gold" stays a separate answer
        if (!city.cityConstructions.isConstructionPurchaseAllowed(item, Stat.Gold, 0)) return null
        return item.getStatBuyCost(city, Stat.Gold)
    }

    private fun construction(civ: Civilization, item: String): INonPerpetualConstruction? =
        civ.gameInfo.ruleset.buildings[item] ?: civ.gameInfo.ruleset.units[item]

    const val MAX_NOTE = 2000
}
