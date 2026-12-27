package com.unciv.mpserver

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.UpgradeAvailability
import com.unciv.models.UnitActionType
import com.unciv.view.AttackableTileView
import com.unciv.view.GameView
import com.unciv.view.MapUnitView
import com.unciv.view.TileView

/**
 * Orders to single units: move, attack, foundCity, upgrade, hold. Built on upstream's View layer, so an order can only
 * use what the seat sees. Called through [IntentValidator], like every other intent.
 */
object UnitOrders {
    val TYPES = setOf("move", "attack", "foundCity", "upgrade", "hold")

    /** Null when the order is possible right now, otherwise the reason it is not. Never mutates. */
    fun check(civ: Civilization, intent: Intent): String? {
        val id = intent.unit ?: return "missing unit"
        // Authorisation: only your own units. A foreign unit is indistinguishable from a missing one.
        val unit = civ.units.getUnitById(id) ?: return "you have no unit $id"
        if (intent.type == "hold") return null
        if (!unit.hasMovement()) return "${unit.name} $id has no movement left"
        val view = view(unit)
        if (intent.type == "foundCity")
            return if (view.canInvokeUnitAction(UnitActionType.FoundCity)) null else "${unit.name} $id cannot found a city here"

        if (intent.type == "upgrade") {
            val upgrade = upgradeOf(unit) ?: return "${unit.name} $id has no upgrade now"
            return when {
                upgrade.goldCostOfUpgrade > civ.gold -> "${upgrade.upgradedUnit.name} costs ${upgrade.goldCostOfUpgrade} gold, you have ${civ.gold}"
                !view.canUpgradeTo(upgrade.upgradedUnit) -> "${unit.name} $id can only upgrade on land in your own territory"
                else -> null
            }
        }

        val target = target(civ, intent) ?: return "no tile at (${intent.x},${intent.y})"
        return when {
            intent.type == "attack" -> if (attackOn(view, target) == null) "${unit.name} $id cannot attack ${intent.at()} now" else null
            target == view.getTile() -> "${unit.name} $id is already at ${intent.at()}"
            !view.canReach(target) -> "${unit.name} $id cannot reach ${intent.at()}"
            else -> null
        }
    }

    /** Only after [check] passed. */
    fun apply(civ: Civilization, intent: Intent): String {
        val unit = civ.units.getUnitById(intent.unit!!)!!
        val view = view(unit)
        val name = "${unit.name} ${unit.id}"
        unit.action = null // a new order replaces the old one
        return when (intent.type) {
            "foundCity" -> {
                view.tryInvokeUnitAction(UnitActionType.FoundCity)
                "founded ${civ.cities.last().name}"
            }
            "upgrade" -> {
                val upgrade = upgradeOf(unit)!!
                view.tryUpgradeTo(upgrade.upgradedUnit)
                "$name upgraded to ${upgrade.upgradedUnit.name} for ${upgrade.goldCostOfUpgrade} gold"
            }
            "attack" -> {
                val attack = attackOn(view, target(civ, intent)!!)!!
                if (!view.tryMovePreparingAttack(attack)) return "$name moved, but could not attack ${intent.at()} any more"
                val (dealt, taken) = view.attackOrNuke(attack)
                "$name attacked ${intent.at()}: dealt $dealt, took $taken damage"
            }
            "move" -> {
                val target = target(civ, intent)!!
                view.tryHeadTowards(target)
                if (view.getTile() == target) return "$name arrived at ${intent.at()}"
                view.trySetMoveToAction(target)
                val at = unit.getTile().position
                "$name at (${at.x},${at.y}), on its way to ${intent.at()}"
            }
            else -> {
                view.tryFortifyIfCan()
                "$name holds"
            }
        }
    }

    /**
     * Units still on the way from an earlier round walk on, unless this round's plan ([ordered]) says otherwise;
     * like in the normal game they stop when an enemy comes near. Returns every unit that has had its orders.
     */
    fun continueMoves(civ: Civilization, ordered: Set<Int>): Set<Int> {
        val moving = civ.units.getCivUnits().filter { it.isMoving() && it.id !in ordered }.toList()
        return ordered + moving.filter { unit ->
            val start = unit.getTile()
            unit.doAction()
            unit.isMoving() || unit.getTile() != start
        }.map { it.id }
    }

    /** Keeps the AI steward from moving on units the player gave orders to. */
    fun finish(civ: Civilization, ordered: Set<Int>) =
        civ.units.getCivUnits().filter { it.id in ordered }.forEach { it.currentMovement = 0f }

    /** The AI takes over the seat: half-finished moves must not resume when the player returns. */
    fun cancelMoves(civ: Civilization) = civ.units.getCivUnits().filter { it.isMoving() }.forEach { it.action = null }

    fun describe(gameView: GameView, unit: MapUnit): UnitDto {
        val view = gameView.getMapUnitView(unit)
        val at = unit.getTile().position
        val upgrade = upgradeOf(unit)
        return UnitDto(
            unit.id, unit.name, at.x, at.y, unit.health, unit.currentMovement,
            canFoundCity = view.canInvokeUnitAction(UnitActionType.FoundCity),
            attackTargets = if (!unit.canAttack()) emptyList()
                else view.getAttackableEnemies().map { it.getTileToAttack().position() }.distinct().map { PositionDto(it.x, it.y) },
            movingTo = if (unit.isMoving()) unit.getMovementDestination().position.let { PositionDto(it.x, it.y) } else null,
            upgradeTo = upgrade?.upgradedUnit?.name,
            upgradeCost = upgrade?.goldCostOfUpgrade,
        )
    }

    /** The cheapest upgrade the civ has the tech and resources for, whatever it costs. */
    private fun upgradeOf(unit: MapUnit) = unit.upgrade.getUpgradesOfKind(isSpecial = false)
        .filter { it.availability == UpgradeAvailability.Available }.minByOrNull { it.goldCostOfUpgrade }

    private fun view(unit: MapUnit): MapUnitView = GameView(unit.civ.gameInfo, unit.civ).getMapUnitView(unit)

    private fun target(civ: Civilization, intent: Intent): TileView? {
        val tile = civ.gameInfo.tileMap.getOrNull(intent.x ?: return null, intent.y ?: return null) ?: return null
        return GameView(civ.gameInfo, civ).getTile(tile)
    }

    private fun attackOn(unit: MapUnitView, target: TileView): AttackableTileView? =
        if (!unit.getUnit().canAttack()) null else unit.getAttackableEnemies().firstOrNull { it.getTileToAttack() == target }

    private fun Intent.at() = "($x,$y)"
}
