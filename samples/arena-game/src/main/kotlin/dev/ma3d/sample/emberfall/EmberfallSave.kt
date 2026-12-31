package dev.ma3d.sample.emberfall

import dev.ma3d.gameplay.Inventory
import dev.ma3d.gameplay.SaveDocument
import dev.ma3d.gameplay.SaveMigration
import dev.ma3d.gameplay.SaveMigrator
import dev.ma3d.gameplay.SaveValue
import dev.ma3d.math.Vec3

/**
 * Versioned Emberfall saves on top of the gameplay [SaveDocument] format
 * (sorted keys, FNV checksum, stepwise migrations).
 *
 * Schema history:
 * - v1 (launch): seed, tick, hero level/gold/hp, inventory string.
 * - v2: + hero xp/mana, quest log, night, phase.
 * - v3 (current): + full actor/projectile/pickup state, RNG state, spawn
 *   director and boss/shrine flags — enough to continue bit-identically.
 *
 * The map is not stored: it regenerates from the seed. Presentation state
 * (animation poses, audio voices, replica) is not stored either; it
 * resyncs from simulation state after load, which is why it is excluded
 * from the state hash.
 */
public object EmberfallSave {
    public const val CURRENT_VERSION: Int = 3

    public fun migrator(): SaveMigrator =
        SaveMigrator(CURRENT_VERSION)
            .register(1, SaveMigration { document -> migrateV1ToV2(document) })
            .register(2, SaveMigration { document -> migrateV2ToV3(document) })

    private fun migrateV1ToV2(document: SaveDocument) {
        if (document.get("hero", "xp") == null) document.putInt("hero", "xp", 0)
        if (document.get("hero", "mana") == null) document.putFloat("hero", "mana", 50f)
        if (document.get("quests", "serialized") == null) {
            document.putString("quests", "serialized", "")
        }
        if (document.get("meta", "night") == null) document.putInt("meta", "night", 1)
        if (document.get("meta", "phase") == null) {
            document.putString("meta", "phase", EmberfallPhase.EXPLORING.name)
        }
    }

    private fun migrateV2ToV3(document: SaveDocument) {
        val seed = document.getLong("meta", "seed", 42L)
        if (document.get("meta", "rngState") == null) {
            document.putLong("meta", "rngState", seed xor 0x5EED_1234L)
        }
        if (document.get("meta", "nextSeq") == null) document.putInt("meta", "nextSeq", 1000)
        if (document.get("meta", "spawnQueue") == null) document.putInt("meta", "spawnQueue", 0)
        if (document.get("meta", "bossSpawned") == null) document.putBool("meta", "bossSpawned", false)
        if (document.get("meta", "bossPhase") == null) document.putInt("meta", "bossPhase", 0)
        if (document.get("meta", "shrineCleansed") == null) {
            document.putBool("meta", "shrineCleansed", false)
        }
        if (document.get("meta", "shrineChannelTicks") == null) {
            document.putInt("meta", "shrineChannelTicks", 0)
        }
        if (document.get("world", "actors") == null) {
            document.put("world", "actors", SaveValue.StringListValue(emptyList()))
        }
        if (document.get("world", "projectiles") == null) {
            document.put("world", "projectiles", SaveValue.StringListValue(emptyList()))
        }
        if (document.get("world", "pickups") == null) {
            document.put("world", "pickups", SaveValue.StringListValue(emptyList()))
        }
        if (document.get("hero", "x") == null) {
            // Pre-v3 saves had no hero position: respawn at the dungeon entry.
            val map = EmberfallMap.generate(seed)
            document.putFloat("hero", "x", map.heroSpawn.x)
            document.putFloat("hero", "y", map.heroSpawn.y)
            document.putFloat("hero", "z", map.heroSpawn.z)
            document.putFloat("hero", "vx", 0f)
            document.putFloat("hero", "vy", 0f)
            document.putFloat("hero", "vz", 0f)
            document.putFloat("hero", "yaw", 0f)
        }
        if (document.get("stats", "kills") == null) document.putInt("stats", "kills", 0)
        if (document.get("stats", "questsCompleted") == null) {
            document.putInt("stats", "questsCompleted", 0)
        }
    }

    /** Serializes [game] to the current save version. */
    @Suppress("LongMethod") // flat field-by-field save document
    public fun save(game: EmberfallGame): String {
        val document = SaveDocument(CURRENT_VERSION)
        document.putLong("meta", "seed", game.seed)
        document.putLong("meta", "tick", game.tick)
        document.putString("meta", "phase", game.phase.name)
        document.putInt("meta", "night", game.night)
        document.putInt("meta", "spawnQueue", game.spawnQueue)
        document.putInt("meta", "spawnTimerTicks", game.spawnTimerTicks)
        document.putString("meta", "scriptDifficulty", game.scripts.difficulty().toString())
        document.putLong("meta", "bossEnrages", game.scripts.bossEnrages())
        document.putBool("meta", "bossSpawned", game.bossSpawned)
        document.putInt("meta", "bossPhase", game.bossPhase)
        document.putBool("meta", "shrineCleansed", game.shrineCleansed)
        document.putInt("meta", "shrineChannelTicks", game.shrineChannelTicks)
        document.putLong("meta", "rngState", game.rng.stateSnapshot())
        document.putInt("meta", "nextSeq", game.nextSeq)
        val hero = game.hero
        document.putFloat("hero", "x", hero.position.x)
        document.putFloat("hero", "y", hero.position.y)
        document.putFloat("hero", "z", hero.position.z)
        document.putFloat("hero", "vx", hero.body.velocity.x)
        document.putFloat("hero", "vy", hero.body.velocity.y)
        document.putFloat("hero", "vz", hero.body.velocity.z)
        document.putFloat("hero", "yaw", hero.transform.yawRadians)
        document.putFloat("hero", "hp", hero.health.current)
        document.putFloat("hero", "mana", hero.combat.mana)
        document.putInt("hero", "attackCooldownTicks", hero.combat.attackCooldownTicks)
        document.putInt("hero", "dashCooldownTicks", hero.combat.dashCooldownTicks)
        document.putInt("hero", "dashTicks", hero.combat.dashTicks)
        document.putInt("hero", "invulnerableTicks", hero.combat.invulnerableTicks)
        document.putInt("hero", "stunTicks", hero.combat.stunTicks)
        document.putInt("hero", "comboCount", hero.combat.comboCount)
        document.putInt("hero", "comboWindowTicks", hero.combat.comboWindowTicks)
        document.putLong("hero", "lastDamageTick", hero.lastDamageTick)
        document.putInt("hero", "level", game.heroLevel)
        document.putInt("hero", "xp", game.heroXp)
        document.putInt("hero", "gold", game.gold)
        document.putString("hero", "inventory", game.inventory.serialize())
        document.putString(
            "hero",
            "equipped",
            game.inventory
                .equippedItems()
                .values
                .joinToString(",") { it.itemId },
        )
        document.putString("quests", "serialized", game.questLog.serialize())
        val actorLines =
            game.actors
                .filter { it.kind.isEnemy && it.alive }
                .sortedBy { it.seq }
                .map { actor ->
                    listOf(
                        actor.seq.toString(),
                        actor.kind.ordinal.toString(),
                        actor.level.toString(),
                        actor.position.x.toString(),
                        actor.position.y.toString(),
                        actor.position.z.toString(),
                        actor.body.velocity.x
                            .toString(),
                        actor.body.velocity.y
                            .toString(),
                        actor.body.velocity.z
                            .toString(),
                        actor.health.current.toString(),
                        actor.ai.state.ordinal
                            .toString(),
                        actor.ai.alerted.toString(),
                        actor.ai.homePosition.x
                            .toString(),
                        actor.ai.homePosition.z
                            .toString(),
                        actor.ai.attackCooldownTicks.toString(),
                        actor.ai.stateTicks.toString(),
                        actor.ai.repathCooldownTicks.toString(),
                        actor.ai.strafeSign.toString(),
                        actor.ai.patrolTarget.x
                            .toString(),
                        actor.ai.patrolTarget.z
                            .toString(),
                        actor.combat.stunTicks.toString(),
                        actor.combat.invulnerableTicks.toString(),
                        actor.lastDamageTick.toString(),
                        actor.damageDealtToHero.toString(),
                        actor.pathIndex.toString(),
                        actor.path.joinToString(";") { waypoint -> "${waypoint.x}:${waypoint.y}:${waypoint.z}" },
                        actor.transform.yawRadians.toString(),
                        actor.damage.toString(),
                        actor.speed.toString(),
                        actor.armor.toString(),
                        actor.health.max.toString(),
                        actor.ai.patrolTarget.y
                            .toString(),
                    ).joinToString(",")
                }
        document.put("world", "actors", SaveValue.StringListValue(actorLines))
        val projectileLines =
            game.projectiles.sortedBy { it.seq }.map { projectile ->
                listOf(
                    projectile.seq.toString(),
                    projectile.position.x.toString(),
                    projectile.position.y.toString(),
                    projectile.position.z.toString(),
                    projectile.velocity.x.toString(),
                    projectile.velocity.y.toString(),
                    projectile.velocity.z.toString(),
                    projectile.damage.toString(),
                    projectile.fromHero.toString(),
                    projectile.lifeTicks.toString(),
                ).joinToString(",")
            }
        document.put("world", "projectiles", SaveValue.StringListValue(projectileLines))
        val pickupLines =
            game.pickups.sortedBy { it.seq }.map { pickup ->
                listOf(
                    pickup.seq.toString(),
                    pickup.kind.ordinal.toString(),
                    pickup.position.x.toString(),
                    pickup.position.y.toString(),
                    pickup.position.z.toString(),
                    pickup.amount.toString(),
                    pickup.lifeTicks.toString(),
                ).joinToString(",")
            }
        document.put("world", "pickups", SaveValue.StringListValue(pickupLines))
        document.putString("director", "phase", game.director.phase.name)
        document.putFloat("director", "intensity", game.director.intensity)
        document.putFloat("director", "skillEstimate", game.director.skillEstimate)
        document.putFloat("director", "phaseTimer", game.director.phaseTimerSeconds())
        document.putInt("stats", "kills", game.stats.kills)
        document.putInt("stats", "questsCompleted", game.stats.questsCompleted)
        return document.serialize()
    }

    /**
     * Loads a save of any supported version, migrating stepwise to current.
     * Throws on corruption (checksum) or a newer-than-supported version.
     */
    public fun load(
        text: String,
        config: EmberfallConfig = EmberfallConfig(),
    ): EmberfallGame {
        val document = SaveDocument.parse(text)
        migrator().migrateToCurrent(document)
        val seed = document.getLong("meta", "seed", 42L)
        val game = EmberfallGame(seed = seed, config = config)
        restore(game, document)
        return game
    }

    /** Migrates save text to the current version without loading the game. */
    public fun migrateToCurrentText(text: String): String {
        val document = SaveDocument.parse(text)
        migrator().migrateToCurrent(document)
        return document.serialize()
    }

    private fun stringList(
        document: SaveDocument,
        section: String,
        key: String,
    ): List<String> = (document.get(section, key) as? SaveValue.StringListValue)?.value ?: emptyList()

    @Suppress("LongMethod") // flat field-by-field restore, mirrors save
    private fun restore(
        game: EmberfallGame,
        document: SaveDocument,
    ) {
        // Clear the freshly generated population; the save is authoritative.
        val enemies = game.actors.filter { it.kind.isEnemy }
        for (actor in enemies) {
            game.physics.removeBody(actor.body)
            game.ecs.destroyEntity(actor.entity)
            game.animScheduler.unregister(actor.seq)
            game.actors.remove(actor)
        }
        game.pickups.clear()
        game.projectiles.clear()

        game.tick = document.getLong("meta", "tick", 0L)
        game.phase =
            runCatching {
                EmberfallPhase.valueOf(document.getString("meta", "phase", "EXPLORING"))
            }.getOrDefault(EmberfallPhase.EXPLORING)
        game.night = document.getInt("meta", "night", 1)
        game.spawnQueue = document.getInt("meta", "spawnQueue", 0)
        game.spawnTimerTicks = document.getInt("meta", "spawnTimerTicks", 0)
        document.getString("meta", "scriptDifficulty", "").toDoubleOrNull()?.let {
            game.scripts.setDifficulty(it)
        }
        game.scripts.setBossEnrages(document.getLong("meta", "bossEnrages", 0L))
        game.bossSpawned = document.getBool("meta", "bossSpawned", false)
        game.bossPhase = document.getInt("meta", "bossPhase", 0)
        game.shrineCleansed = document.getBool("meta", "shrineCleansed", false)
        game.shrineChannelTicks = document.getInt("meta", "shrineChannelTicks", 0)
        game.rng.restoreState(document.getLong("meta", "rngState", game.seed))
        game.heroLevel = document.getInt("hero", "level", 1)
        game.heroXp = document.getInt("hero", "xp", 0)
        game.gold = document.getInt("hero", "gold", 0)
        game.director.restoreState(
            phaseName = document.getString("director", "phase", "BUILDUP"),
            intensity = document.getFloat("director", "intensity", 0f),
            skillEstimate = document.getFloat("director", "skillEstimate", 1f),
            phaseTimerSeconds = document.getFloat("director", "phaseTimer", 0f),
        )
        game.stats.kills = document.getInt("stats", "kills", 0)
        game.stats.questsCompleted = document.getInt("stats", "questsCompleted", 0)

        val hero = game.hero
        hero.body.position =
            Vec3(
                document.getFloat("hero", "x", game.map.heroSpawn.x),
                document.getFloat("hero", "y", game.config.heroRadius),
                document.getFloat("hero", "z", game.map.heroSpawn.z),
            )
        hero.body.velocity =
            Vec3(
                document.getFloat("hero", "vx", 0f),
                document.getFloat("hero", "vy", 0f),
                document.getFloat("hero", "vz", 0f),
            )
        hero.transform.position = hero.body.position
        hero.transform.yawRadians = document.getFloat("hero", "yaw", 0f)
        hero.health.current =
            document.getFloat("hero", "hp", hero.health.max).coerceIn(0f, hero.health.max)
        hero.combat.mana = document.getFloat("hero", "mana", hero.combat.maxMana)
        hero.combat.attackCooldownTicks = document.getInt("hero", "attackCooldownTicks", 0)
        hero.combat.dashCooldownTicks = document.getInt("hero", "dashCooldownTicks", 0)
        hero.combat.dashTicks = document.getInt("hero", "dashTicks", 0)
        hero.combat.invulnerableTicks = document.getInt("hero", "invulnerableTicks", 0)
        hero.combat.stunTicks = document.getInt("hero", "stunTicks", 0)
        hero.combat.comboCount = document.getInt("hero", "comboCount", 0)
        hero.combat.comboWindowTicks = document.getInt("hero", "comboWindowTicks", 0)
        hero.lastDamageTick = document.getLong("hero", "lastDamageTick", -10_000L)

        game.inventory.clear()
        val inventoryText = document.getString("hero", "inventory", "")
        if (inventoryText.isNotBlank()) {
            val restored =
                Inventory.deserialize(
                    game.itemDatabase,
                    inventoryText,
                    slotCapacity = 24,
                )
            for (stack in restored.stacks()) {
                game.inventory.add(stack.itemId, stack.count)
            }
        }
        val equippedText = document.getString("hero", "equipped", "")
        if (equippedText.isNotBlank()) {
            for (itemId in equippedText.split(",")) {
                if (itemId.isNotBlank()) {
                    // Equipped items are not part of the bag serialization:
                    // re-add, then equip, for a net-identical inventory.
                    game.inventory.add(itemId, 1)
                    game.inventory.equip(itemId)
                }
            }
        }
        val questText = document.getString("quests", "serialized", "")
        if (questText.isNotBlank()) {
            game.questLog.deserialize(questText)
        }

        for (line in stringList(document, "world", "actors")) {
            val parts = line.split(",")
            require(parts.size == 15 || parts.size == 32) { "bad actor save line: $line" }
            val seq = parts[0].toInt()
            val kind = ActorKind.entries[parts[1].toInt()]
            val level = parts[2].toInt()
            game.nextSeq = seq
            val actor =
                game.spawnActor(
                    kind = kind,
                    position = Vec3(parts[3].toFloat(), parts[4].toFloat(), parts[5].toFloat()),
                    level = level,
                )
            actor.body.position = Vec3(parts[3].toFloat(), parts[4].toFloat(), parts[5].toFloat())
            actor.body.velocity = Vec3(parts[6].toFloat(), parts[7].toFloat(), parts[8].toFloat())
            actor.transform.position = actor.body.position
            actor.health.current = parts[9].toFloat().coerceIn(0.01f, actor.health.max)
            actor.ai.state = AiState.entries[parts[10].toInt()]
            actor.ai.alerted = parts[11].toBooleanStrict()
            actor.ai.homePosition = Vec3(parts[12].toFloat(), actor.position.y, parts[13].toFloat())
            actor.ai.patrolTarget = actor.ai.homePosition
            actor.ai.attackCooldownTicks = parts[14].toInt()
            if (parts.size >= 26) {
                actor.ai.stateTicks = parts[15].toInt()
                actor.ai.repathCooldownTicks = parts[16].toInt()
                actor.ai.strafeSign = parts[17].toFloat()
                actor.ai.patrolTarget =
                    Vec3(parts[18].toFloat(), actor.position.y, parts[19].toFloat())
                actor.combat.stunTicks = parts[20].toInt()
                actor.combat.invulnerableTicks = parts[21].toInt()
                actor.lastDamageTick = parts[22].toLong()
                actor.damageDealtToHero = parts[23].toFloat()
                actor.pathIndex = parts[24].toInt()
                actor.path =
                    if (parts[25].isEmpty()) {
                        emptyList()
                    } else {
                        parts[25].split(";").map { waypoint ->
                            val xyz = waypoint.split(":")
                            if (xyz.size == 3) {
                                Vec3(xyz[0].toFloat(), xyz[1].toFloat(), xyz[2].toFloat())
                            } else {
                                Vec3(xyz[0].toFloat(), actor.position.y, xyz[1].toFloat())
                            }
                        }
                    }
                if (parts.size == 32) {
                    actor.transform.yawRadians = parts[26].toFloat()
                    actor.damage = parts[27].toFloat()
                    actor.speed = parts[28].toFloat()
                    actor.armor = parts[29].toFloat()
                    // CHealth.max is a val set at spawn from the script; the
                    // saved max only differs after a tuning hot reload, in
                    // which case current health was already clamped above.
                    actor.ai.patrolTarget =
                        Vec3(actor.ai.patrolTarget.x, parts[31].toFloat(), actor.ai.patrolTarget.z)
                }
            }
        }
        for (line in stringList(document, "world", "projectiles")) {
            val parts = line.split(",")
            require(parts.size == 10) { "bad projectile save line: $line" }
            game.projectiles.add(
                Projectile(
                    seq = parts[0].toInt(),
                    position = Vec3(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat()),
                    velocity = Vec3(parts[4].toFloat(), parts[5].toFloat(), parts[6].toFloat()),
                    damage = parts[7].toFloat(),
                    fromHero = parts[8].toBooleanStrict(),
                    lifeTicks = parts[9].toInt(),
                ),
            )
        }
        for (line in stringList(document, "world", "pickups")) {
            val parts = line.split(",")
            require(parts.size == 7) { "bad pickup save line: $line" }
            val pickup =
                Pickup(
                    seq = parts[0].toInt(),
                    kind = PickupKind.entries[parts[1].toInt()],
                    position = Vec3(parts[2].toFloat(), parts[3].toFloat(), parts[4].toFloat()),
                    amount = parts[5].toInt(),
                    lifeTicks = parts[6].toInt(),
                )
            game.pickups.add(pickup)
        }
        game.nextSeq = document.getInt("meta", "nextSeq", game.nextSeq)
    }
}
