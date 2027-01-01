package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ReloadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A complete mini-game written in Rotlang against the host API, proving
 * the one-path model: gameplay in Rotlang, systems in Kotlin. Also covers
 * hot reload preserving host + script state and save/load from script.
 */
public class GameHostScriptTest {
    private val gameScript =
        """
        enum class Kind(val score: Int) { BAT(10), BRUTE(50) }

        archetype bat { hp = 20.0; speed = 60.0; sprite = "bat" }

        var playerId = -1
        var score = 0
        var spawnTimer = 0.0

        fun spawnEnemy(x: Float, y: Float, build: Int.() -> Any): Int {
            val id = spawnEntity("enemy", x, y, 24.0, 24.0)
            val tuning = archetype("bat")
            setMaxHealth(id, tuning.hp, true)
            setSprite(id, tuning.sprite)
            build(id)
            return id
        }

        fun Int.tune(hp: Float, tag: String) {
            setMaxHealth(this, hp, true)
            setTag(this, tag)
        }

        scene game {
            enter {
                setGravity(0.0, 0.0)
                setWorldBounds(0.0, 0.0, 800.0, 600.0)
                playerId = spawnEntity("player", 100.0, 300.0, 24.0, 24.0)
                setMaxHealth(playerId, 100.0, true)
                setSprite(playerId, "hero")
                playMusic("game-theme", 0.6)
            }
            tick {
                val moveX = axis("moveX", "left", "right")
                val moveY = axis("moveY", "up", "down")
                setVelocity(playerId, moveX * 180.0, moveY * 180.0)
                spawnTimer -= dt
                if (spawnTimer <= 0.0) {
                    spawnTimer = 1.0
                    val x = rngRange(600.0, 760.0, "spawn")
                    spawnEnemy(x, rngRange(60.0, 540.0, "spawn")) {
                        it.tune(20.0, "wave")
                    }
                }
                for (enemy in queryEntities("enemy")) {
                    val dx = entityX(playerId) - entityX(enemy)
                    val dy = entityY(playerId) - entityY(enemy)
                    val dist = max(1.0, sqrt(dx * dx + dy * dy))
                    setVelocity(enemy, dx / dist * 60.0, dy / dist * 60.0)
                }
                physicsStep(dt)
                if (keyPressed("space")) {
                    val hit = raycast(
                        entityX(playerId), entityY(playerId), 1.0, 0.0,
                        500.0, playerId, "enemy",
                    )
                    if (hit.hit) {
                        val remaining = damageEntity(hit.entity, 20.0)
                        playSound("hit", 0.8, 1.0)
                        if (remaining <= 0.0) {
                            despawnEntity(hit.entity)
                            score += Kind.BAT.score
                            emitEvent("kill", score)
                        }
                    }
                }
                for (contact in contactsOf(playerId)) {
                    if (entityKind(contact) == "enemy") {
                        damageEntity(playerId, 5.0)
                        despawnEntity(contact)
                        screenShake(4.0)
                    }
                }
            }
            draw {
                drawRect(0.0, 0.0, 800.0, 600.0, "#101018", 0)
                drawEntities(5)
                drawBar(20.0, 20.0, 200.0, 14.0,
                    entityHealth(playerId) / entityMaxHealth(playerId),
                    "#5aff8a", "#222233", 10)
                drawText(20.0, 56.0, "SCORE ${'$'}score", 20.0, "#ffffff", 10)
            }
        }

        fun startGame() {
            sceneGo("game")
            sceneEnter("game")
        }

        fun onTick(dt: Float) {
            sceneTick(sceneName(), dt)
            sceneDraw(sceneName())
        }

        fun saveGame(): String {
            saveSetVersion(1)
            saveSet("score", score)
            saveSet("playerHp", entityHealth(playerId))
            return saveExport()
        }

        fun loadGame(text: String): Bool {
            if (!saveImport(text)) { return false }
            score = int(saveGet("score", 0))
            return true
        }
        """.trimIndent()

    private fun newGame(seed: Long = 42L): Pair<RotGameHost, ScriptModule> {
        val host = RotGameHost(seed)
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry, randomSeed = seed)
        host.registerInto(registry)
        val module = ScriptModule(registry)
        when (val loaded = module.load(gameScript)) {
            is LoadResult.Ok -> Unit
            is LoadResult.CompileFailed ->
                error("game script failed: ${loaded.errors.map { it.message }}")
            is LoadResult.RuntimeFailed -> error("game init failed: ${loaded.error.message}")
        }
        return host to module
    }

    private fun call(
        module: ScriptModule,
        name: String,
        vararg args: RotValue,
    ): RotValue =
        when (val result = module.call(name, args.toList())) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> error("call $name failed: ${result.error.message}")
        }

    private fun tick(
        host: RotGameHost,
        module: ScriptModule,
        frame: GameInputFrame = GameInputFrame.NONE,
    ) {
        host.beginTick(1.0 / 60.0, frame)
        call(module, "onTick", RotValue.FloatValue(1.0 / 60.0))
    }

    @Test
    public fun rotlangGameRunsDeterministically() {
        fun run(): Pair<String, Long> {
            val (host, module) = newGame()
            call(module, "startGame")
            repeat(600) { index ->
                val frame =
                    when {
                        index % 90 == 0 -> GameInputFrame.keys("space")
                        index % 3 == 0 -> GameInputFrame.keys("right")
                        else -> GameInputFrame.NONE
                    }
                tick(host, module, frame)
            }
            assertTrue(host.render.commandCount() > 0)
            assertEquals("game-theme", host.audio.currentMusic)
            return host.stateHash() to host.clock.tick
        }
        val first = run()
        val second = run()
        assertEquals(first, second)
        assertEquals(600L, first.second)
    }

    @Test
    public fun hotReloadPreservesHostAndScriptState() {
        val (host, module) = newGame()
        call(module, "startGame")
        repeat(180) { tick(host, module, GameInputFrame.keys("right")) }
        val hashBefore = host.stateHash()
        val enemiesBefore = host.entities.count("enemy")
        assertTrue(enemiesBefore > 0)

        val tuned = gameScript.replace("moveX * 180.0", "moveX * 240.0")
        val result = module.reloadIfChanged(tuned)
        assertTrue(result is ReloadResult.Reloaded, "reload failed: $result")
        assertTrue("score" in (result as ReloadResult.Reloaded).preservedGlobals)
        assertEquals(hashBefore, host.stateHash())
        assertEquals(enemiesBefore, host.entities.count("enemy"))

        repeat(60) { tick(host, module, GameInputFrame.keys("right")) }
        assertEquals(240L, host.clock.tick)
    }

    @Test
    public fun saveLoadRoundTripFromScript() {
        val (host, module) = newGame()
        call(module, "startGame")
        repeat(240) { index ->
            tick(
                host,
                module,
                if (index % 60 == 0) {
                    GameInputFrame.keys("space")
                } else {
                    GameInputFrame.NONE
                },
            )
        }
        val exported = (call(module, "saveGame") as RotValue.StringValue).value
        assertTrue(exported.contains("ma3d-save"))

        val (host2, module2) = newGame()
        call(module2, "startGame")
        assertEquals(
            RotValue.BoolValue(true),
            call(module2, "loadGame", RotValue.StringValue(exported)),
        )
        assertEquals(
            host.save.get("score", RotValue.NullValue),
            host2.save.get("score", RotValue.NullValue),
        )
        assertEquals(
            RotValue.BoolValue(false),
            call(module2, "loadGame", RotValue.StringValue("garbage")),
        )
    }

    @Test
    public fun scriptUsesHostApiAcrossAreas() {
        val used =
            listOf(
                "spawnEntity",
                "despawnEntity",
                "queryEntities",
                "setVelocity",
                "axis",
                "keyPressed",
                "physicsStep",
                "raycast",
                "contactsOf",
                "drawRect",
                "drawEntities",
                "drawBar",
                "drawText",
                "screenShake",
                "playSound",
                "playMusic",
                "sceneGo",
                "sceneName",
                "saveExport",
                "saveImport",
                "rngRange",
                "emitEvent",
                "setWorldBounds",
            )
        for (name in used) {
            assertTrue(name in gameScript, "script should use $name")
        }
    }
}
