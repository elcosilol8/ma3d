package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The game host systems a Rotlang game runs on: entities, input edges,
 * AABB physics, draw list, audio events, scenes, versioned saves, timers,
 * seeded RNG streams, events, snapshots and the deterministic state hash.
 */
public class GameHostTest {
    @Test
    public fun entitiesComponentsQueriesAndDataBag() {
        val host = RotGameHost()
        val player = host.entities.spawn("player", 100.0, 100.0, 24.0, 32.0)
        val bat = host.entities.spawn("enemy", 130.0, 100.0, 20.0, 20.0)
        val brute = host.entities.spawn("enemy", 400.0, 100.0, 40.0, 40.0)
        assertTrue(player != bat && bat != brute)
        assertEquals(2, host.entities.count("enemy"))
        assertEquals(listOf(bat, brute), host.entities.ids("enemy"))
        assertEquals(bat, host.entities.nearest(100.0, 100.0, "enemy", 100.0))
        assertEquals(listOf(bat), host.entities.queryRadius(100.0, 100.0, 50.0, "enemy"))

        host.components.setMaxHealth(player, 80.0, refill = true)
        assertEquals(55.0, host.components.damage(player, 25.0), 1e-9)
        assertEquals(80.0, host.components.heal(player, 100.0), 1e-9)
        host.components.setSprite(bat, "bat")
        host.components.setTag(brute, "elite")
        assertEquals(brute, host.entities.findByTag("elite"))
        host.components.setData(bat, "state", RotValue.StringValue("chase"))
        assertEquals(RotValue.StringValue("chase"), host.components.data(bat, "state"))
        assertEquals(RotValue.NullValue, host.components.data(bat, "missing"))

        assertTrue(host.entities.despawn(bat))
        assertFalse(host.entities.alive(bat))
        assertEquals(0.0, host.components.x(bat), 1e-9)
        assertFalse(host.components.setPosition(bat, 0.0, 0.0))
        assertEquals(1, host.entities.clear("enemy"))
        assertEquals(1, host.entities.count())
    }

    @Test
    public fun inputEdgesAxesAndMouse() {
        val host = RotGameHost()
        host.beginTick(1.0 / 60.0, GameInputFrame.keys("Space", "left"))
        assertTrue(host.input.keyDown("space"))
        assertTrue(host.input.keyPressed("space"))
        assertFalse(host.input.keyReleased("space"))
        assertEquals(-1.0, host.input.axis("moveX", "left", "right"), 1e-9)

        host.beginTick(1.0 / 60.0, GameInputFrame.keys("left"))
        assertFalse(host.input.keyPressed("left"))
        assertTrue(host.input.keyReleased("space"))

        host.beginTick(
            1.0 / 60.0,
            GameInputFrame(
                axes = mapOf("moveX" to 2.0),
                mouseX = 320.0,
                mouseY = 240.0,
                mouseButtons = setOf(0),
            ),
        )
        assertEquals(1.0, host.input.axis("moveX", "left", "right"), 1e-9)
        assertEquals(320.0, host.input.mouseX, 1e-9)
        assertTrue(host.input.mousePressed(0))
        host.beginTick(1.0 / 60.0, GameInputFrame(mouseButtons = setOf(0)))
        assertFalse(host.input.mousePressed(0))
        assertTrue(host.input.mouseDown(0))
    }

    @Test
    public fun physicsGravityGroundingAndBounds() {
        val host = RotGameHost()
        host.physics.setGravity(0.0, 1000.0)
        val floor = host.entities.spawn("wall", 0.0, 200.0, 400.0, 20.0)
        host.components.setSolid(floor, true)
        val hero = host.entities.spawn("player", 0.0, 100.0, 20.0, 20.0)
        host.components.setGravityScale(hero, 1.0)
        repeat(60) { host.physics.step(1.0 / 60.0) }
        val snapshot = host.entities.snapshot(hero)!!
        assertEquals(180.0, snapshot.y, 1e-6)
        assertTrue(snapshot.grounded)
        assertEquals(0.0, snapshot.vy, 1e-9)
        assertTrue(host.physics.collidedWith(hero, "wall"))

        host.physics.setBounds(-100.0, -100.0, 200.0, 200.0)
        host.components.setPosition(hero, 500.0, 0.0)
        host.physics.step(1.0 / 60.0)
        assertEquals(90.0, host.components.x(hero), 1e-9)
    }

    @Test
    public fun physicsTriggerOverlapsAndRaycast() {
        val host = RotGameHost()
        host.physics.setGravity(0.0, 0.0)
        val player = host.entities.spawn("player", 0.0, 0.0, 20.0, 20.0)
        val coin = host.entities.spawn("pickup", 10.0, 0.0, 12.0, 12.0)
        val wall = host.entities.spawn("wall", 100.0, 0.0, 20.0, 100.0)
        host.components.setSolid(wall, true)
        host.physics.step(1.0 / 60.0)
        assertTrue(host.physics.overlaps(player, coin))
        assertTrue(host.physics.collidedWith(player, "pickup"))
        val contact = host.physics.collisions().single()
        assertFalse(contact.blocking)
        assertTrue(host.physics.pointInEntity(coin, 10.0, 0.0))

        val hit = host.physics.raycast(0.0, 0.0, 1.0, 0.0, 500.0, ignoreId = player)
        assertTrue(hit.hit)
        assertEquals(coin, hit.entityId)
        val wallHit =
            host.physics.raycast(0.0, 0.0, 1.0, 0.0, 500.0, solidsOnly = true)
        assertEquals(wall, wallHit.entityId)
        assertEquals(90.0, wallHit.distance, 1e-9)
        assertEquals(-1.0, wallHit.normalX, 1e-9)
        assertFalse(host.physics.raycast(0.0, 0.0, 0.0, -1.0, 50.0, ignoreId = player).hit)
    }

    @Test
    public fun drawListCameraAndShake() {
        val host = RotGameHost()
        host.beginTick(1.0 / 60.0)
        host.render.rect(0.0, 0.0, 800.0, 600.0, "#101018", layer = 0)
        host.render.text(40.0, 60.0, "SCORE 10", 24.0, "#FFFFFF", layer = 10)
        host.render.bar(40.0, 80.0, 200.0, 16.0, 1.5, "#5aff8a", "#222222", layer = 10)
        host.render.sprite("bat", 100.0, 100.0, 28.0, 28.0, flipX = true, layer = 5)
        val commands = host.render.commands()
        assertEquals(4, commands.size)
        assertTrue(commands[0] is DrawCommand.Rect)
        assertTrue(commands[1] is DrawCommand.Sprite)
        val bar = commands.filterIsInstance<DrawCommand.Bar>().single()
        assertEquals(1.0, bar.fraction, 1e-9)
        assertEquals("#ffffff", (commands[2] as DrawCommand.Text).color)
        assertEquals("#ff00ff", GameRender.normalizeColor("not-a-color"))

        host.render.setCamera(100.0, 100.0, 2.0)
        host.render.followCamera(200.0, 100.0, 0.5)
        assertEquals(150.0, host.render.camera.x, 1e-9)
        host.render.shake(10.0)
        val shakeBefore = host.render.camera.shake
        host.beginTick(1.0 / 60.0)
        assertTrue(host.render.camera.shake < shakeBefore)
        assertEquals(0, host.render.commandCount())
    }

    @Test
    public fun audioEventsAndMusic() {
        val host = RotGameHost()
        host.beginTick(1.0 / 60.0)
        host.audio.playSound("pickup", 2.0, 10.0, host.clock.tick)
        assertTrue(host.audio.playMusic("menu-theme", 0.5, host.clock.tick))
        assertFalse(host.audio.playMusic("menu-theme", 0.5, host.clock.tick))
        val events = host.audio.drain()
        assertEquals(2, events.size)
        assertEquals(1.0, events[0].volume, 1e-9)
        assertEquals(GameAudio.MAX_PITCH, events[0].pitch, 1e-9)
        assertEquals("menu-theme", host.audio.currentMusic)
        assertEquals(1L, host.audio.playCount("pickup"))
        assertTrue(host.audio.stopMusic(host.clock.tick))
        assertEquals("", host.audio.currentMusic)
    }

    @Test
    public fun scenesStackAndPersistentState() {
        val host = RotGameHost()
        assertTrue(host.scenes.go("menu"))
        assertFalse(host.scenes.go("menu"))
        host.scenes.persistSet("highScore", RotValue.IntValue(500))
        assertTrue(host.scenes.go("game"))
        assertEquals("menu", host.scenes.previous)
        assertEquals(
            RotValue.IntValue(500),
            host.scenes.persistGet("highScore", RotValue.IntValue(0)),
        )
        host.scenes.push("pause")
        assertEquals("pause", host.scenes.current)
        assertEquals("game", host.scenes.pop())
        assertEquals("game", host.scenes.current)
    }

    @Test
    public fun saveVersionedRoundTripAndRejection() {
        val host = RotGameHost()
        host.save.setVersion(2)
        host.save.set("score", RotValue.IntValue(1234))
        host.save.set("name", RotValue.StringValue("Ada"))
        host.save.set(
            "unlocks",
            RotValue.ListValue(listOf(RotValue.StringValue("dash"))),
        )
        val exported = host.save.export()
        assertTrue(exported.contains("\"format\":\"ma3d-save\""))
        assertTrue(exported.contains("\"version\":2"))

        val restored = RotGameHost()
        restored.save.setVersion(2)
        assertTrue(restored.save.import(exported))
        assertEquals(2, restored.save.loadedVersion)
        assertEquals(RotValue.IntValue(1234), restored.save.get("score", RotValue.NullValue))
        assertEquals(exported, restored.save.export())

        assertFalse(restored.save.import("not json"))
        assertFalse(
            restored.save.import(
                "{\"data\":{},\"format\":\"ma3d-save\",\"version\":99}",
            ),
        )
        assertEquals(RotValue.IntValue(1234), restored.save.get("score", RotValue.NullValue))
    }

    @Test
    public fun timersFireOnExactTicks() {
        val host = RotGameHost()
        host.clock.setTimer("spawn", 0.5, repeat = true)
        host.clock.setTimer("once", 0.25, repeat = false)
        repeat(15) { host.beginTick(1.0 / 60.0) }
        assertTrue(host.clock.fired("once"))
        assertFalse(host.clock.fired("spawn"))
        repeat(15) { host.beginTick(1.0 / 60.0) }
        assertTrue(host.clock.fired("spawn"))
        assertEquals(1L, host.clock.fireCount("spawn"))
        assertFalse(host.clock.active("once"))
        assertTrue(host.clock.cancel("spawn"))
        assertEquals(-1.0, host.clock.remaining("spawn"), 1e-9)
    }

    @Test
    public fun rngStreamsAreIndependentAndSeeded() {
        val first = GameRng(7L)
        val second = GameRng(7L)
        val spawnA = List(5) { first.nextFloat("spawn") }
        val lootA = List(3) { first.nextInt(100, "loot") }
        val lootB = List(3) { second.nextInt(100, "loot") }
        val spawnB = List(5) { second.nextFloat("spawn") }
        assertEquals(spawnA, spawnB)
        assertEquals(lootA, lootB)
        assertTrue(spawnA.all { it in 0.0..<1.0 })
        val rng = GameRng(1L)
        assertTrue(List(20) { rng.nextIntRange(3, 5) }.all { it in 3..5 })
        assertEquals(listOf(1, 2, 3), rng.shuffled(listOf(1, 2, 3)).sorted())
    }

    @Test
    public fun eventsQueueAndCounts() {
        val host = RotGameHost()
        host.beginTick(1.0 / 60.0)
        host.events.emit("pickup", RotValue.IntValue(10), host.clock.tick)
        host.events.emit("pickup", RotValue.IntValue(20), host.clock.tick)
        assertEquals(2, host.events.countNamed("pickup"))
        assertEquals(2L, host.events.emitCount("pickup"))
        val drained = host.events.drain()
        assertEquals(listOf(10L, 20L), drained.map { (it.value as RotValue.IntValue).value })
        assertEquals(0, host.events.count())
    }

    @Test
    public fun snapshotRestoreAndDeterministicHash() {
        fun runScripted(): RotGameHost {
            val host = RotGameHost(seed = 99L)
            host.physics.setGravity(0.0, 0.0)
            val hero = host.entities.spawn("player", 0.0, 0.0, 20.0, 20.0)
            host.components.setVelocity(hero, 60.0, 30.0)
            host.scenes.go("game")
            repeat(120) { tick ->
                host.beginTick(
                    1.0 / 60.0,
                    if (tick % 30 == 0) GameInputFrame.keys("space") else GameInputFrame.NONE,
                )
                if (host.input.keyPressed("space")) {
                    host.entities.spawn(
                        "enemy",
                        host.rng.nextRange(0.0, 800.0, "spawn"),
                        50.0,
                        20.0,
                        20.0,
                    )
                }
                host.physics.step(1.0 / 60.0)
            }
            return host
        }
        val first = runScripted()
        val second = runScripted()
        assertEquals(first.stateHash(), second.stateHash())
        assertEquals(64, first.stateHash().length)

        val snapshot = first.snapshot()
        val hashAtSnapshot = first.stateHash()
        repeat(60) {
            first.beginTick(1.0 / 60.0)
            first.physics.step(1.0 / 60.0)
        }
        assertTrue(first.stateHash() != hashAtSnapshot)
        first.restore(snapshot)
        assertEquals(hashAtSnapshot, first.stateHash())
    }

    @Test
    public fun catalogCoversEveryArea() {
        val host = RotGameHost()
        val docs = host.registerInto(HostRegistry())
        val categories = docs.map { it.category }.toSet()
        assertEquals(
            setOf(
                "entities",
                "input",
                "physics",
                "render",
                "audio",
                "scenes",
                "save",
                "time",
                "random",
                "events",
                "result",
                "net",
                "anim",
                "ui",
                "task",
                "asset",
            ),
            categories,
        )
        assertTrue(docs.size >= 90, "expected a mature host API, got ${docs.size}")
        assertTrue(docs.all { it.summary.isNotBlank() && it.signature.isNotBlank() })
    }
}
