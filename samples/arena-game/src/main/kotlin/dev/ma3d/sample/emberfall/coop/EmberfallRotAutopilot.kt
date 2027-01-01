package dev.ma3d.sample.emberfall.coop

import dev.ma3d.rotlang.stdlib.EntitySnapshot
import dev.ma3d.sample.emberfall.rot.EmberfallRotHost
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Deterministic autopilot for Emberfall (Rotlang edition): plays both
 * heroes through the quest chain by emitting the same key sets a human
 * pair would. It reads only public host state (entities + script summary
 * accessors), so it doubles as an integration test driver: if the script
 * changes its controls or quest flow, the autopilot run breaks loudly.
 *
 * Priorities per hero, every tick:
 * 1. Menu/victory/defeat: confirm (hero 1 only, so inputs stay distinct).
 * 2. Partner downed: go to them and hold interact to channel the revive.
 * 3. Hurt: potion below 35% when the shared stock allows.
 * 4. Combat: nearest enemy — bolt at mid range, melee in reach, kite
 *    brutes and the boss, dash out when surrounded and hurt.
 * 5. Objective: Elder (accept/turn in), shrine channel, else hunt.
 *
 * Decisions are pure functions of game state plus a stuck detector whose
 * state is itself derived deterministically, so autopilot runs replay
 * bit-for-bit and can seed golden-hash tests.
 */
public class EmberfallRotAutopilot {
    private class HeroBrain {
        var lastX: Double = 0.0
        var lastY: Double = 0.0
        var stuckTicks: Int = 0
        var sidestepTicks: Int = 0
        var sidestepSign: Double = 1.0
        var interactCooldown: Int = 0
    }

    private val brains: Map<Int, HeroBrain> = mapOf(1 to HeroBrain(), 2 to HeroBrain())

    /** Keys hero [player] holds this tick. */
    public fun keysFor(
        game: EmberfallRotHost,
        player: Int,
    ): Set<String> {
        val keys = keysForPlayer(game, player)
        return keys
    }

    /** Both heroes' inputs for one tick, ready for a [CoopSession]. */
    public fun inputs(game: EmberfallRotHost): Pair<PlayerInput, PlayerInput> =
        PlayerInput(keysFor(game, 1)) to PlayerInput(keysFor(game, 2))

    /** Drives [game] directly (no session) for [ticks] autopilot ticks. */
    public fun run(
        game: EmberfallRotHost,
        ticks: Int,
    ) {
        repeat(ticks) {
            val (first, second) = inputs(game)
            game.tickKeys(first.keys + second.keys)
        }
    }

    @Suppress("CyclomaticComplexMethod") // autopilot priority decision chain
    private fun keysForPlayer(
        game: EmberfallRotHost,
        player: Int,
    ): Set<String> {
        val brain = brains.getValue(player)
        if (brain.interactCooldown > 0) brain.interactCooldown--
        when (game.scene()) {
            "menu" -> return if (player == 1) setOf("enter") else emptySet()
            "victory", "defeat" -> return emptySet()
            "pause", "help" -> return if (player == 1) setOf("escape") else emptySet()
        }
        val hero = game.entity(game.heroId(player)) ?: return emptySet()
        if (game.isDowned(player)) return emptySet()
        val partner = 3 - player
        val keys = mutableSetOf<String>()

        // Potion first: a dead hero helps nobody.
        if (hero.healthFraction < POTION_THRESHOLD && game.potions() > 0) {
            keys += potionKey(player)
        }

        // Revive outranks combat and objectives.
        if (game.isDowned(partner)) {
            val partnerEntity = game.entity(game.heroId(partner))
            if (partnerEntity != null) {
                val distance = distance(hero, partnerEntity)
                if (distance <= INTERACT_RANGE) {
                    keys += interactKey(player)
                    return keys
                }
                keys += moveKeys(player, hero, partnerEntity.x, partnerEntity.y, brain)
                return keys
            }
        }

        // Quest beats at the Elder outrank mid-range combat: without this
        // the pair fights forever and never accepts the quest chain.
        if (game.questState() == 0L || game.questState() == 2L) {
            val elder = game.entitiesOfKind("elder").firstOrNull()
            val nearestEnemyDistance =
                game.entitiesOfKind("enemy").minOfOrNull { distance(hero, it) }
                    ?: Double.MAX_VALUE
            if (elder != null &&
                distance(hero, elder) <= ELDER_PRIORITY_RANGE &&
                nearestEnemyDistance > MELEE_RANGE + 40.0
            ) {
                if (distance(hero, elder) <= INTERACT_RANGE) {
                    if (brain.interactCooldown == 0) {
                        keys += interactKey(player)
                        brain.interactCooldown = 24
                    }
                    return keys
                }
                keys += moveKeys(player, hero, elder.x, elder.y, brain)
                return keys
            }
        }

        val enemies = game.entitiesOfKind("enemy")
        val nearest = enemies.minByOrNull { distance(hero, it) }
        val nearestDistance = nearest?.let { distance(hero, it) } ?: Double.MAX_VALUE
        val surrounded =
            enemies.count { distance(hero, it) < SURROUNDED_RADIUS } >= 3

        if (nearest != null && nearestDistance <= MELEE_RANGE) {
            keys += attackKey(player)
            keys += boltKey(player)
            // Keep stepping toward the foe: movement sets facing, and the
            // melee arc needs facing; standing still whiffs and soaks hits.
            if (nearestDistance > 52.0) {
                keys += moveKeys(player, hero, nearest.x, nearest.y, brain)
            }
            if (surrounded && hero.healthFraction < 0.55) {
                keys += dashKey(player)
                keys +=
                    moveKeys(
                        player,
                        hero,
                        hero.x + (hero.x - nearest.x),
                        hero.y + (hero.y - nearest.y),
                        brain,
                    )
            }
            return keys
        }
        if (nearest != null && nearestDistance <= COMBAT_RANGE) {
            val heavy =
                nearest.tag == "boss" ||
                    nearest.data["kind"]?.let {
                        (it as? dev.ma3d.rotlang.RotValue.StringValue)?.value == "BRUTE"
                    } == true
            keys += boltKey(player)
            when {
                heavy && nearestDistance < KITE_RANGE ->
                    keys +=
                        moveKeys(
                            player,
                            hero,
                            hero.x + (hero.x - nearest.x),
                            hero.y + (hero.y - nearest.y),
                            brain,
                        )
                nearestDistance > MELEE_RANGE + 30.0 ->
                    keys += moveKeys(player, hero, nearest.x, nearest.y, brain)
            }
            return keys
        }

        // Objective leg of the quest chain.
        val objective = objectiveTarget(game, player, hero)
        if (objective != null) {
            val (targetX, targetY, interact) = objective
            val distance = hypot(targetX - hero.x, targetY - hero.y)
            if (interact && distance <= INTERACT_RANGE) {
                if (game.questIndex() == 2L && game.questState() == 1L) {
                    // Shrine: hold interact to channel.
                    keys += interactKey(player)
                } else if (brain.interactCooldown == 0) {
                    keys += interactKey(player)
                    brain.interactCooldown = 24
                }
                return keys
            }
            keys += moveKeys(player, hero, targetX, targetY, brain)
            return keys
        }
        return keys
    }

    /** (x, y, interactThere) for the current quest beat, or null to idle. */
    private fun objectiveTarget(
        game: EmberfallRotHost,
        player: Int,
        hero: EntitySnapshot,
    ): Triple<Double, Double, Boolean>? {
        val elder = game.entitiesOfKind("elder").firstOrNull()
        val shrine = game.entitiesOfKind("shrine").firstOrNull()
        return when {
            game.questState() == 0L || game.questState() == 2L ->
                elder?.let { Triple(it.x, it.y, true) }
            game.questIndex() == 2L ->
                shrine?.let { Triple(it.x, it.y, true) }
            game.questIndex() == 3L -> {
                val boss = game.entitiesOfKind("enemy").firstOrNull { it.tag == "boss" }
                if (boss != null) {
                    Triple(boss.x, boss.y, false)
                } else {
                    Triple(BOSS_VAULT_X, BOSS_VAULT_Y, false)
                }
            }
            else -> {
                // Shards/cull: hunt the nearest enemy, else sweep the court.
                val nearest =
                    game.entitiesOfKind("enemy").minByOrNull { distance(hero, it) }
                if (nearest != null) {
                    Triple(nearest.x, nearest.y, false)
                } else if (player == 1) {
                    Triple(COURT_X, COURT_Y - 160.0, false)
                } else {
                    Triple(COURT_X, COURT_Y + 160.0, false)
                }
            }
        }
    }

    /**
     * Movement keys toward a point, with a stuck detector: pushing into a
     * wall without progress triggers a perpendicular sidestep, alternating
     * sides. Doorways are the usual culprit; this keeps the pair flowing.
     */
    private fun moveKeys(
        player: Int,
        hero: EntitySnapshot,
        targetX: Double,
        targetY: Double,
        brain: HeroBrain,
    ): Set<String> {
        var dx = targetX - hero.x
        var dy = targetY - hero.y
        if (hypot(dx, dy) < ARRIVE_RADIUS) return emptySet()

        if (brain.sidestepTicks > 0) {
            brain.sidestepTicks--
            val perpendicularX = -dy * brain.sidestepSign
            val perpendicularY = dx * brain.sidestepSign
            dx = perpendicularX
            dy = perpendicularY
            brain.lastX = hero.x
            brain.lastY = hero.y
            brain.stuckTicks = 0
        } else {
            val moved = hypot(hero.x - brain.lastX, hero.y - brain.lastY)
            if (moved > 2.0) {
                brain.lastX = hero.x
                brain.lastY = hero.y
                brain.stuckTicks = 0
            } else if (++brain.stuckTicks >= STUCK_TICKS) {
                brain.stuckTicks = 0
                brain.sidestepTicks = SIDESTEP_TICKS
                brain.sidestepSign = -brain.sidestepSign
                brain.lastX = hero.x
                brain.lastY = hero.y
            }
        }

        val keys = mutableSetOf<String>()
        if (abs(dx) > DEAD_ZONE) keys += if (dx > 0) rightKey(player) else leftKey(player)
        if (abs(dy) > DEAD_ZONE) keys += if (dy > 0) downKey(player) else upKey(player)
        return keys
    }

    private fun distance(
        a: EntitySnapshot,
        b: EntitySnapshot,
    ): Double = hypot(a.x - b.x, a.y - b.y)

    private fun upKey(player: Int): String = if (player == 1) "w" else "up"

    private fun downKey(player: Int): String = if (player == 1) "s" else "down"

    private fun leftKey(player: Int): String = if (player == 1) "a" else "left"

    private fun rightKey(player: Int): String = if (player == 1) "d" else "right"

    private fun attackKey(player: Int): String = if (player == 1) "f" else "k"

    private fun boltKey(player: Int): String = if (player == 1) "g" else "l"

    private fun dashKey(player: Int): String = if (player == 1) "shift" else "j"

    private fun potionKey(player: Int): String = if (player == 1) "q" else "u"

    private fun interactKey(player: Int): String = if (player == 1) "e" else "i"

    public fun reset() {
        for (brain in brains.values) {
            brain.lastX = 0.0
            brain.lastY = 0.0
            brain.stuckTicks = 0
            brain.sidestepTicks = 0
            brain.sidestepSign = 1.0
            brain.interactCooldown = 0
        }
    }

    private companion object {
        const val POTION_THRESHOLD: Double = 0.45
        const val INTERACT_RANGE: Double = 78.0
        const val ELDER_PRIORITY_RANGE: Double = 300.0
        const val MELEE_RANGE: Double = 74.0
        const val COMBAT_RANGE: Double = 430.0
        const val KITE_RANGE: Double = 190.0
        const val SURROUNDED_RADIUS: Double = 120.0
        const val ARRIVE_RADIUS: Double = 18.0
        const val DEAD_ZONE: Double = 10.0
        const val STUCK_TICKS: Int = 36
        const val SIDESTEP_TICKS: Int = 24
        const val COURT_X: Double = 640.0
        const val COURT_Y: Double = 400.0
        const val BOSS_VAULT_X: Double = 1100.0
        const val BOSS_VAULT_Y: Double = 400.0
    }
}
