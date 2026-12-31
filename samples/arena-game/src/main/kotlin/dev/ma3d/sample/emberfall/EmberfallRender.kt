package dev.ma3d.sample.emberfall

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min

/**
 * Simulated render-list construction and HUD model.
 *
 * Emberfall is headless, but its frame budget needs an honest render cost,
 * so each frame builds the same draw list a renderer would: frustum/distance
 * culling against the hero's view, opaque sorting front-to-back for early-z,
 * transparent back-to-front, and material batching with instancing caps
 * (walls and pickups instance; skinned actors do not). The resulting draw
 * call count feeds the render budget; when the budget degrades, the game
 * shrinks view distance and this list genuinely gets shorter.
 *
 * The HUD model is the text form of the same state a UI would bind to:
 * health/mana bars, quest tracker, boss bar and a cropped minimap.
 */

public enum class RenderMaterial(
    public val instanceCap: Int,
    public val transparent: Boolean = false,
) {
    WALL(24),
    GROUND(1),
    SKY(1),
    ACTOR_SKINNED(1),
    PICKUP(32),
    PROJECTILE(16, transparent = true),
    SHRINE_GLOW(1, transparent = true),
    UI(1, transparent = true),
}

public data class RenderItem(
    public val material: RenderMaterial,
    public val position: Vec3,
    public val depth: Float,
    public val seq: Int,
    public val scale: Float = 1f,
)

public data class DrawBatch(
    public val material: RenderMaterial,
    public val itemCount: Int,
    public val drawCalls: Int,
)

public data class RenderList(
    public val items: List<RenderItem>,
    public val batches: List<DrawBatch>,
    public val culledCount: Int,
    public val viewDistance: Float,
) {
    public val drawCalls: Int get() = batches.sumOf { it.drawCalls }

    public fun toLine(): String =
        "render items=${items.size} culled=$culledCount batches=${batches.size} " +
            "drawCalls=$drawCalls viewDistance=${viewDistance.toInt()}"
}

public object EmberfallRenderer {
    /**
     * Builds the draw list from [viewer] facing [yawRadians]. Culling:
     * beyond [viewDistance], or behind the viewer beyond a generous
     * peripheral cone (walls behind still shadow, actors do not render).
     */
    public fun buildRenderList(
        game: EmberfallGame,
        viewer: Vec3,
        yawRadians: Float,
        viewDistance: Float,
    ): RenderList {
        require(viewDistance > 0f) { "viewDistance must be > 0" }
        val facing =
            Vec3(kotlin.math.cos(yawRadians), 0f, kotlin.math.sin(yawRadians))
        val items = mutableListOf<RenderItem>()
        var culled = 0

        fun consider(
            material: RenderMaterial,
            position: Vec3,
            seq: Int,
            scale: Float = 1f,
            alwaysRender: Boolean = false,
        ) {
            val delta = position - viewer
            val distance = kotlin.math.sqrt(delta.x * delta.x + delta.z * delta.z)
            if (!alwaysRender && distance > viewDistance) {
                culled++
                return
            }
            if (!alwaysRender && distance > 6f) {
                val dot = (delta.x * facing.x + delta.z * facing.z) / max(distance, 0.001f)
                if (dot < -0.35f) {
                    culled++
                    return
                }
            }
            items.add(RenderItem(material, position, distance, seq, scale))
        }
        consider(RenderMaterial.SKY, viewer, seq = -3, alwaysRender = true)
        consider(RenderMaterial.GROUND, viewer, seq = -2, alwaysRender = true)
        for ((index, wall) in game.map.wallBoxes.withIndex()) {
            consider(RenderMaterial.WALL, wall.center(), seq = 10_000 + index)
        }
        for (actor in game.actors) {
            if (!actor.alive) continue
            val scale = if (actor.kind == ActorKind.BOSS) 1.8f else 1f
            consider(RenderMaterial.ACTOR_SKINNED, actor.position, actor.seq, scale)
        }
        for (pickup in game.pickups) {
            consider(RenderMaterial.PICKUP, pickup.position, pickup.seq)
        }
        for (projectile in game.projectiles) {
            consider(RenderMaterial.PROJECTILE, projectile.position, projectile.seq)
        }
        if (!game.shrineCleansed) {
            consider(RenderMaterial.SHRINE_GLOW, game.map.shrinePosition, seq = -1)
        }
        consider(RenderMaterial.UI, viewer, seq = -4, alwaysRender = true)

        val opaque =
            items
                .filter { !it.material.transparent }
                .sortedWith(compareBy<RenderItem> { it.material.ordinal }.thenBy { it.depth })
        val transparent =
            items
                .filter { it.material.transparent }
                .sortedByDescending { it.depth }
        val sorted = opaque + transparent
        val batches = mutableListOf<DrawBatch>()
        for (material in RenderMaterial.entries) {
            val count = sorted.count { it.material == material }
            if (count == 0) continue
            val calls = (count + material.instanceCap - 1) / material.instanceCap
            batches.add(DrawBatch(material, count, calls))
        }
        return RenderList(sorted, batches, culled, viewDistance)
    }
}

/** Text HUD: bars, tracker and minimap a UI layer would bind to. */
public data class EmberfallHud(
    public val healthBar: String,
    public val manaBar: String,
    public val statusLine: String,
    public val questTracker: List<String>,
    public val bossBar: String?,
    public val minimap: String,
) {
    public fun render(): String {
        val lines = mutableListOf<String>()
        lines.add(statusLine)
        lines.add("HP $healthBar")
        lines.add("MP $manaBar")
        bossBar?.let { lines.add("BOSS $it") }
        lines.addAll(questTracker)
        lines.add(minimap)
        return lines.joinToString("\n")
    }
}

public object EmberfallHudBuilder {
    public fun bar(
        fraction: Float,
        width: Int = 20,
    ): String {
        require(width > 0) { "bar width must be positive" }
        val filled = (fraction.coerceIn(0f, 1f) * width).toInt()
        return "[" + "#".repeat(filled) + "-".repeat(width - filled) + "]"
    }

    public fun build(
        game: EmberfallGame,
        minimapRadiusCells: Int = 9,
    ): EmberfallHud {
        val hero = game.hero
        val xpNeeded = game.scripts.heroXpForLevel(game.heroLevel)
        val boss = game.bossActor()
        return EmberfallHud(
            healthBar =
                bar(hero.health.fraction) +
                    " ${hero.health.current.toInt()}/${hero.health.max.toInt()}",
            manaBar =
                bar(hero.combat.mana / hero.combat.maxMana) +
                    " ${hero.combat.mana.toInt()}/${hero.combat.maxMana.toInt()}",
            statusLine =
                "Emberfall night=${game.night} phase=${game.phase} " +
                    "level=${game.heroLevel} xp=${game.heroXp}/$xpNeeded gold=${game.gold} " +
                    "potions=${game.inventory.countOf("potion")} " +
                    "shards=${game.inventory.countOf("ember-shard")}",
            questTracker = game.questLog.journalLines(),
            bossBar =
                boss?.let {
                    bar(it.health.fraction, width = 30) +
                        " phase=${max(1, game.bossPhase)}"
                },
            minimap = minimap(game, minimapRadiusCells),
        )
    }

    /** Cropped ASCII minimap centred on the hero (`@`). */
    public fun minimap(
        game: EmberfallGame,
        radiusCells: Int = 9,
    ): String {
        require(radiusCells > 0) { "minimap radius must be positive" }
        val center = game.map.cellOf(game.hero.position)
        val builder = StringBuilder()
        for (y in center.y - radiusCells..center.y + radiusCells) {
            for (x in center.x - radiusCells..center.x + radiusCells) {
                val cell = dev.ma3d.gameplay.GridCell(x, y)
                val char =
                    when {
                        cell == center -> '@'
                        !game.map.grid.inBounds(cell) -> ' '
                        game.map.grid.isBlocked(cell) -> '#'
                        game.actors.any {
                            it.kind.isEnemy && it.alive && game.map.cellOf(it.position) == cell
                        } -> 'e'
                        game.pickups.any { game.map.cellOf(it.position) == cell } -> '*'
                        else -> '.'
                    }
                builder.append(char)
            }
            if (y < center.y + radiusCells) builder.append('\n')
        }
        return builder.toString()
    }

    public fun threatIndicator(game: EmberfallGame): String {
        val alerted = game.actors.count { it.kind.isEnemy && it.alive && it.ai.alerted }
        val nearest = game.nearestEnemy(game.hero.position)
        val distance = nearest?.position?.distanceTo(game.hero.position) ?: Float.MAX_VALUE
        val level =
            when {
                game.phase == EmberfallPhase.BOSS_FIGHT -> "BOSS"
                alerted >= 4 -> "HIGH"
                alerted >= 1 -> "COMBAT"
                distance < 18f -> "NEARBY"
                else -> "CALM"
            }
        return "threat=$level alerted=$alerted director=${game.director.phase} " +
            "intensity=${String.format(java.util.Locale.ROOT, "%.0f", game.director.intensity)}"
    }

    internal fun clamp01(value: Float): Float = min(1f, max(0f, value))
}
