package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class ExamplesAndHotReloadTest {
    private fun okValue(result: VmResult): RotValue =
        when (result) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> fail("Expected Ok, got ${result.error.message} at ${result.span}")
        }

    @Test fun `movement tuning script drives host position`() {
        val positions = mutableListOf<Double>()
        val host = HostRegistry()
        host.register(
            HostSignature("setPositionX", listOf(HostParameter("x", "Float")), "Unit"),
        ) { args ->
            positions += (args[0] as RotValue.FloatValue).value
            RotValue.UnitValue
        }
        val source =
            """
            // Movement tuning: edit `speed` and hot-reload.
            let speed = 6.0
            let maxX = 10.0
            var x = 0.0
            fn tick(dt: Float) -> Float {
                x = clamp(x + speed * dt, 0.0, maxX)
                setPositionX(x)
                return x
            }
            """.trimIndent()
        val module = ScriptModule(host)
        assertTrue(module.load(source) is LoadResult.Ok)
        assertEquals(RotValue.FloatValue(3.0), okValue(module.call("tick", listOf(RotValue.FloatValue(0.5)))))
        assertEquals(RotValue.FloatValue(6.0), okValue(module.call("tick", listOf(RotValue.FloatValue(0.5)))))
        assertEquals(RotValue.FloatValue(10.0), okValue(module.call("tick", listOf(RotValue.FloatValue(5.0)))))
        assertEquals(listOf(3.0, 6.0, 10.0), positions)
    }

    @Test fun `rotating pickup with trigger counter`() {
        val events = mutableListOf<String>()
        val host = HostRegistry()
        host.register(
            HostSignature("emitPickup", listOf(HostParameter("count", "Int")), "Unit"),
        ) { args ->
            events += "pickup:${(args[0] as RotValue.IntValue).value}"
            RotValue.UnitValue
        }
        val source =
            """
            let spinSpeed = 90.0
            var angle = 0.0
            var triggers = 0
            fn update(dt: Float, touching: Bool) -> Float {
                angle = (angle + spinSpeed * dt) % 360.0
                if (touching) {
                    triggers += 1
                    emitPickup(triggers)
                }
                return angle
            }
            """.trimIndent()
        val module = ScriptModule(host)
        assertTrue(module.load(source) is LoadResult.Ok)
        val half = RotValue.FloatValue(0.5)
        assertEquals(RotValue.FloatValue(45.0), okValue(module.call("update", listOf(half, RotValue.BoolValue(false)))))
        assertEquals(RotValue.FloatValue(90.0), okValue(module.call("update", listOf(half, RotValue.BoolValue(true)))))
        assertEquals(RotValue.FloatValue(135.0), okValue(module.call("update", listOf(half, RotValue.BoolValue(true)))))
        assertEquals(listOf("pickup:1", "pickup:2"), events)
        assertEquals(RotValue.IntValue(2), module.global("triggers"))
    }

    @Test fun `hud counter script`() {
        val source =
            """
            let goal = 5
            var coins = 0
            fn addCoin() -> String {
                coins = min(coins + 1, goal)
                return hud()
            }
            fn hud() -> String {
                var label = "Coins: " + str(coins) + "/" + str(goal)
                if (coins >= goal) { label += " - complete!" }
                print(label)
                return label
            }
            """.trimIndent()
        val module = ScriptModule(HostRegistry())
        assertTrue(module.load(source) is LoadResult.Ok)
        assertEquals(RotValue.StringValue("Coins: 1/5"), okValue(module.call("addCoin")))
        repeat(4) { module.call("addCoin") }
        assertEquals(RotValue.StringValue("Coins: 5/5 - complete!"), okValue(module.call("hud")))
        assertEquals("Coins: 5/5 - complete!", module.output.last())
    }

    @Test fun `hot reload changes tuning preserves var state and host`() {
        var hostCalls = 0
        val host = HostRegistry()
        host.register(HostSignature("ping", emptyList(), "Unit")) {
            hostCalls++
            RotValue.UnitValue
        }
        val v1 =
            """
            let speed = 6.0
            var distance = 0.0
            var ticks = 0
            fn tick(dt: Float) -> Float {
                ping()
                ticks += 1
                distance += speed * dt
                return distance
            }
            """.trimIndent()
        val v2 = v1.replace("let speed = 6.0", "let speed = 10.0")
        val module = ScriptModule(host)
        assertTrue(module.load(v1) is LoadResult.Ok)
        assertEquals(RotValue.FloatValue(6.0), okValue(module.call("tick", listOf(RotValue.FloatValue(1.0)))))

        // Same source: no recompilation.
        assertEquals(ReloadResult.Unchanged, module.reloadIfChanged(v1))

        // New tuning: let takes the new value, var state survives, same host.
        val reloaded = module.reloadIfChanged(v2)
        assertTrue(reloaded is ReloadResult.Reloaded, reloaded.toString())
        assertEquals(setOf("distance", "ticks"), (reloaded as ReloadResult.Reloaded).preservedGlobals.toSet())
        assertEquals(RotValue.FloatValue(10.0), module.global("speed"))
        assertEquals(RotValue.FloatValue(6.0), module.global("distance"))
        assertEquals(RotValue.FloatValue(16.0), okValue(module.call("tick", listOf(RotValue.FloatValue(1.0)))))
        assertEquals(RotValue.IntValue(2), module.global("ticks"))
        assertEquals(2, hostCalls)
    }

    @Test fun `failed reload keeps previous module running`() {
        val v1 =
            """
            let speed = 6.0
            var distance = 0.0
            fn tick(dt: Float) -> Float {
                distance += speed * dt
                return distance
            }
            """.trimIndent()
        val module = ScriptModule(HostRegistry())
        assertTrue(module.load(v1) is LoadResult.Ok)
        assertEquals(RotValue.FloatValue(6.0), okValue(module.call("tick", listOf(RotValue.FloatValue(1.0)))))

        val broken = module.reloadIfChanged("fn tick( { oops")
        assertTrue(broken is ReloadResult.CompileFailed, broken.toString())
        assertEquals(RotValue.FloatValue(12.0), okValue(module.call("tick", listOf(RotValue.FloatValue(1.0)))))

        // Initializer that fails at runtime also rolls back.
        val exploding =
            """
            let speed = 99.0
            var distance = 0.0
            let boom = 1 / 0
            fn tick(dt: Float) -> Float {
                distance += speed * dt
                return distance
            }
            """.trimIndent()
        val failed = module.reloadIfChanged(exploding)
        assertTrue(failed is ReloadResult.RuntimeFailed, failed.toString())
        assertEquals(RotValue.FloatValue(6.0), module.global("speed"))
        assertEquals(RotValue.FloatValue(18.0), okValue(module.call("tick", listOf(RotValue.FloatValue(1.0)))))
    }

    @Test fun `reload with changed var type reinitializes that global`() {
        val module = ScriptModule(HostRegistry())
        assertTrue(module.load("var state = 41\nfn get() -> Any { return state }") is LoadResult.Ok)
        val reloaded = module.reloadIfChanged("var state = \"fresh\"\nfn get() -> Any { return state }")
        assertTrue(reloaded is ReloadResult.Reloaded, reloaded.toString())
        assertEquals(emptyList(), (reloaded as ReloadResult.Reloaded).preservedGlobals)
        assertEquals(RotValue.StringValue("fresh"), okValue(module.call("get")))
    }

    @Test fun `file hot reload with injectable stamp`() {
        val dir = Files.createTempDirectory("rotlang-vm-test")
        val file = dir.resolve("tuning.rot")
        try {
            Files.writeString(
                file,
                "let speed = 2.0\nvar total = 0.0\n" +
                    "fn tick() -> Float { total += speed\nreturn total }",
            )
            var stamp = "v1"
            val module = ScriptModule(HostRegistry(), stampProvider = { stamp })
            assertTrue(module.loadFile(file) is LoadResult.Ok)
            assertEquals(RotValue.FloatValue(2.0), okValue(module.call("tick")))

            // Stamp unchanged: file is not even re-read.
            Files.writeString(
                file,
                "let speed = 5.0\nvar total = 0.0\n" +
                    "fn tick() -> Float { total += speed\nreturn total }",
            )
            assertEquals(ReloadResult.Unchanged, module.reloadIfChanged())

            stamp = "v2"
            val reloaded = module.reloadIfChanged()
            assertTrue(reloaded is ReloadResult.Reloaded, reloaded.toString())
            assertEquals(RotValue.FloatValue(7.0), okValue(module.call("tick")))

            // Touch without content change: hash check reports Unchanged.
            stamp = "v3"
            assertEquals(ReloadResult.Unchanged, module.reloadIfChanged())
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(dir)
        }
    }
}
