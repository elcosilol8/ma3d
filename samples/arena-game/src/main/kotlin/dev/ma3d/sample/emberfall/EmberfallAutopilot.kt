package dev.ma3d.sample.emberfall

import dev.ma3d.gameplay.QuestState
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Competent deterministic autopilot: plays the whole quest chain —
 * accepts quests from the Elder, gathers shards, culls creatures, channels
 * the shrine, fights the Emberlord, turns everything in. It is the driver
 * for the sample main, the E2E determinism tests and replay recording, so
 * its decisions are pure functions of game state (plus its own path cache,
 * itself derived deterministically).
 *
 * Priorities each tick: survive (potion, kite when surrounded), fight what
 * is close, then pursue the active quest objective by pathfinding.
 */
public class EmberfallAutopilot {
    private var path: List<Vec3> = emptyList()
    private var pathIndex: Int = 0
    private var pathTarget: Vec3? = null
    private var repathCooldown: Int = 0
    private var interactCooldown: Int = 0
    private var lastPosition: Vec3? = null
    private var stuckTicks: Int = 0
    private var sidestepTicks: Int = 0
    private var sidestepSign: Float = 1f

    @Suppress("CyclomaticComplexMethod") // autopilot priority decision chain
    public fun input(game: EmberfallGame): EmberfallInput {
        if (game.isFinished) return EmberfallInput.IDLE
        if (repathCooldown > 0) repathCooldown--
        if (interactCooldown > 0) interactCooldown--
        val hero = game.hero
        val nearest = game.nearestEnemy(hero.position)
        val nearestDistance = nearest?.position?.distanceTo(hero.position) ?: Float.MAX_VALUE
        val aim =
            if (nearest != null && nearestDistance < 26f) {
                val delta = nearest.position - hero.position
                Vec2(delta.x, delta.z)
            } else {
                Vec2(kotlin.math.cos(hero.transform.yawRadians), kotlin.math.sin(hero.transform.yawRadians))
            }
        val usePotion = hero.health.fraction < 0.45f && game.inventory.countOf("potion") > 0
        val surrounded =
            game.actors.count {
                it.kind.isEnemy && it.alive && it.position.distanceTo(hero.position) < 3.2f
            } >= 3

        // Combat first when something is in reach: melee, bolt at range,
        // dash out when surrounded and hurt.
        if (nearest != null && nearestDistance <= 2.7f) {
            val move =
                if (surrounded && hero.health.fraction < 0.55f) {
                    val away = hero.position - nearest.position
                    Vec2(away.x, away.z).normalizedOrZero()
                } else {
                    Vec2.ZERO
                }
            return EmberfallInput(
                move = move,
                aim = aim,
                attack = true,
                dash = surrounded && hero.health.fraction < 0.55f,
                usePotion = usePotion,
            )
        }
        if (nearest != null &&
            nearestDistance <= 15f &&
            nearest.ai.alerted &&
            game.hasLineOfSight(hero.position, nearest.position)
        ) {
            // Melee is the hero's real DPS: close in on everything except
            // brutes/boss, which get kited at bolt range while mana lasts.
            val heavy = nearest.kind == ActorKind.BRUTE || nearest.kind == ActorKind.BOSS
            val delta = nearest.position - hero.position
            val toward = Vec2(delta.x, delta.z).normalizedOrZero()
            val move =
                when {
                    heavy && nearestDistance < 5.5f && hero.combat.mana >= 12f ->
                        Vec2(-toward.x, -toward.y)
                    heavy && nearestDistance <= 7f && hero.combat.mana >= 12f -> Vec2.ZERO
                    nearestDistance > 2.2f -> toward
                    else -> Vec2.ZERO
                }
            return EmberfallInput(
                move = move,
                aim = aim,
                castBolt = hero.combat.mana >= 12f,
                attack = nearestDistance <= 3.4f,
                usePotion = usePotion,
            )
        }

        val objective = objectiveTarget(game)
        var move = moveToward(game, objective.position)
        // Stuck detection: pushing into a body/wall without progress means
        // sidestep perpendicular for a while, alternating sides.
        if (sidestepTicks > 0) {
            sidestepTicks--
            move = Vec2(-move.y * sidestepSign, move.x * sidestepSign)
            lastPosition = hero.position
            stuckTicks = 0
        } else if (move.length() > 0.1f) {
            val anchor = lastPosition
            if (anchor == null) {
                lastPosition = hero.position
                stuckTicks = 0
            } else {
                val dx = hero.position.x - anchor.x
                val dz = hero.position.z - anchor.z
                if (dx * dx + dz * dz > 0.16f) {
                    lastPosition = hero.position
                    stuckTicks = 0
                } else if (++stuckTicks >= 40) {
                    stuckTicks = 0
                    sidestepTicks = 26
                    sidestepSign = -sidestepSign
                    lastPosition = hero.position
                    path = emptyList()
                    repathCooldown = 0
                }
            }
        } else {
            lastPosition = hero.position
            stuckTicks = 0
        }
        val interact =
            objective.interact &&
                hero.position.distanceTo(objective.position) <= objective.interactRange &&
                interactCooldown == 0
        if (interact) interactCooldown = 20
        // Channeling the shrine needs sustained interact, not pulses.
        val channeling =
            game.activeQuestId() == "cleanse-shrine" &&
                hero.position.distanceTo(game.map.shrinePosition) <= 3f
        return EmberfallInput(
            move = if (channeling) Vec2.ZERO else move,
            aim = aim,
            attack = nearest != null && nearestDistance <= 3f,
            interact = interact || channeling,
            usePotion = usePotion,
        )
    }

    private data class Objective(
        val position: Vec3,
        val interact: Boolean = false,
        val interactRange: Float = 3f,
    )

    private fun objectiveTarget(game: EmberfallGame): Objective {
        val elder = game.map.elderPosition
        // Turn in anything completed before starting the next leg.
        for (questId in game.questIds) {
            if (game.questLog.stateOf(questId) == QuestState.COMPLETED) {
                return Objective(elder, interact = true, interactRange = 3.1f)
            }
        }
        return when (game.activeQuestId()) {
            null -> Objective(elder, interact = true, interactRange = 3.1f)
            "ember-shards" -> {
                val shard =
                    game.pickups
                        .filter { it.kind == PickupKind.EMBER_SHARD }
                        .minByOrNull { it.position.distanceTo(game.hero.position) }
                if (shard != null) {
                    Objective(shard.position)
                } else {
                    // Shards exhausted in the open: hunt enemies for drops.
                    huntTarget(game)
                }
            }
            "cull-the-dark" -> huntTarget(game)
            "cleanse-shrine" -> Objective(game.map.shrinePosition, interact = true, interactRange = 2.9f)
            "slay-the-emberlord" -> {
                val boss = game.bossActor()
                if (boss != null) Objective(boss.position) else Objective(game.map.bossPosition)
            }
            else -> Objective(elder, interact = true, interactRange = 3.1f)
        }
    }

    private fun huntTarget(game: EmberfallGame): Objective {
        val nearest = game.nearestEnemy(game.hero.position)
        if (nearest != null) return Objective(nearest.position)
        // No enemies alive: patrol spawn points until the director refills.
        val spawn =
            game.map.enemySpawnPoints
                .minByOrNull { it.distanceTo(game.hero.position) }
                ?: game.map.heroSpawn
        return Objective(spawn)
    }

    private fun moveToward(
        game: EmberfallGame,
        target: Vec3,
    ): Vec2 {
        val heroPosition = game.hero.position
        if (heroPosition.distanceTo(target) < 0.8f) return Vec2.ZERO
        val targetMoved = pathTarget == null || pathTarget!!.distanceTo(target) > 5f
        if ((path.isEmpty() || pathIndex >= path.size || targetMoved) && repathCooldown == 0) {
            path = game.findPath(heroPosition, target)
            pathIndex = 0
            pathTarget = target
            repathCooldown = 24
        }
        while (pathIndex < path.size && heroPosition.distanceTo(path[pathIndex]) < 1.0f) {
            pathIndex++
        }
        val waypoint = if (pathIndex < path.size) path[pathIndex] else target
        val delta = waypoint - heroPosition
        val length = sqrt(delta.x * delta.x + delta.z * delta.z)
        if (length < 0.05f) return Vec2.ZERO
        return Vec2(delta.x / length, delta.z / length)
    }

    public fun reset() {
        path = emptyList()
        pathIndex = 0
        pathTarget = null
        repathCooldown = 0
        interactCooldown = 0
        lastPosition = null
        stuckTicks = 0
        sidestepTicks = 0
    }
}

internal fun Vec2.normalizedOrZero(): Vec2 {
    val length = length()
    return if (length < 0.0001f) Vec2.ZERO else Vec2(x / length, y / length)
}

internal fun yawOf(direction: Vec2): Float = atan2(direction.y, direction.x)
