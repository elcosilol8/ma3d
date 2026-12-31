package dev.ma3d.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class TypedEventsTest {
    @Test
    public fun priorityThenSubscriptionOrder() {
        val channel = EventChannel<String>("test")
        val seen = mutableListOf<String>()
        channel.subscribe(priority = 0) { seen.add("low:$it") }
        channel.subscribe(priority = 10) { seen.add("high:$it") }
        channel.subscribe(priority = 10) { seen.add("high2:$it") }
        assertEquals(3, channel.publish("x"))
        assertEquals(listOf("high:x", "high2:x", "low:x"), seen)
        assertEquals(1L, channel.publishedCount)
        assertEquals(3L, channel.deliveredCount)
    }

    @Test
    public fun onceAndFilteredAndUnsubscribe() {
        val channel = EventChannel<Int>("ints")
        val seen = mutableListOf<Int>()
        channel.subscribeOnce { seen.add(it) }
        channel.subscribeFiltered(filter = { it % 2 == 0 }) { seen.add(it * 100) }
        val subscription = channel.subscribe { seen.add(-it) }
        channel.publish(1)
        channel.publish(2)
        subscription.unsubscribe()
        subscription.unsubscribe()
        channel.publish(4)
        assertEquals(listOf(1, -1, 200, -2, 400), seen)
        assertFalse(subscription.isActive)
    }

    @Test
    public fun replayBufferCatchesUpLateSubscribers() {
        val channel = EventChannel<Int>("replay", replayCapacity = 2)
        channel.publish(1)
        channel.publish(2)
        channel.publish(3)
        assertEquals(listOf(2, 3), channel.replaySnapshot())
        val seen = mutableListOf<Int>()
        channel.subscribeWithReplay { seen.add(it) }
        channel.publish(4)
        assertEquals(listOf(2, 3, 4), seen)
    }

    @Test
    public fun throwingHandlerDoesNotBlockOthers() {
        val channel = EventChannel<Int>("boom")
        val seen = mutableListOf<Int>()
        channel.subscribe(priority = 10) { throw IllegalStateException("handler failed") }
        channel.subscribe(priority = 0) { seen.add(it) }
        assertFailsWith<IllegalStateException> { channel.publish(7) }
        assertEquals(listOf(7), seen)
    }

    @Test
    public fun subscribeDuringDispatchAppliesNextTime() {
        val channel = EventChannel<Int>("reentrant")
        val seen = mutableListOf<String>()
        channel.subscribe {
            seen.add("first:$it")
            channel.subscribe { event -> seen.add("late:$event") }
        }
        channel.publish(1)
        channel.publish(2)
        assertEquals(listOf("first:1", "first:2", "late:2"), seen)
    }

    @Test
    public fun deferredQueuePreservesGlobalOrder() {
        val first = EventChannel<Int>("first")
        val second = EventChannel<String>("second")
        val seen = mutableListOf<String>()
        first.subscribe { seen.add("int:$it") }
        second.subscribe { seen.add("str:$it") }
        val queue = DeferredEventQueue()
        queue.enqueue(first, 1)
        queue.enqueue(second, "a")
        queue.enqueue(first, 2)
        assertEquals(3, queue.pendingCount)
        assertEquals(2, queue.dispatch(maxEvents = 2))
        assertEquals(listOf("int:1", "str:a"), seen)
        assertEquals(1, queue.dispatch())
        assertEquals(listOf("int:1", "str:a", "int:2"), seen)
        assertTrue(queue.isEmpty)
    }

    @Test
    public fun channelRegistrySharesInstances() {
        val registry = ChannelRegistry()
        val a = registry.channel<Int>("damage")
        val b = registry.channel<Int>("damage")
        assertTrue(a === b)
        a.subscribe {}
        a.publish(5)
        assertEquals(listOf("damage"), registry.names())
        assertEquals(1, registry.totalSubscribers())
        assertEquals(1L, registry.totalPublished())
        assertTrue(registry.remove("damage"))
        assertFalse(registry.has("damage"))
    }
}

public class ConfigFlagsTest {
    @Test
    public fun layeredResolutionAndSource() {
        val config = LayeredConfig()
        val volume = ConfigKey.double("audio.volume", 0.8, min = 0.0, max = 1.0)
        assertEquals(0.8, config.get(volume))
        config.set(volume, 0.5, ConfigLayer.FILE)
        assertEquals(0.5, config.get(volume))
        assertEquals(ConfigLayer.FILE, config.sourceLayer("audio.volume"))
        config.set(volume, 0.2, ConfigLayer.OVERRIDES)
        assertEquals(0.2, config.get(volume))
        config.remove("audio.volume", ConfigLayer.OVERRIDES)
        assertEquals(0.5, config.get(volume))
    }

    @Test
    public fun validationRejectsBadValues() {
        val config = LayeredConfig()
        val quality = ConfigKey.text("render.quality", "high", allowed = setOf("low", "high"))
        val threads = ConfigKey.int("jobs.threads", 4, range = 1..64)
        config.register(quality)
        config.register(threads)
        assertFailsWith<IllegalArgumentException> { config.set(quality, "ultra") }
        assertFailsWith<IllegalArgumentException> { config.set(threads, 0) }
        assertFalse(config.setRaw("jobs.threads", ConfigValue.IntValue(999), ConfigLayer.FILE))
        assertFalse(config.setRaw("jobs.threads", ConfigValue.Text("many"), ConfigLayer.FILE))
        assertEquals(4, config.get(threads))
    }

    @Test
    public fun propertiesAndEnvironmentLoading() {
        val config = LayeredConfig()
        val rejected =
            config.loadProperties(
                """
                # comment
                window.width = 1920
                [audio]
                volume = 0.5
                muted = true
                not a setting
                """.trimIndent(),
            )
        assertEquals(1, rejected.size)
        assertEquals(ConfigValue.IntValue(1920), config.effectiveRaw("window.width"))
        assertEquals(ConfigValue.DoubleValue(0.5), config.effectiveRaw("audio.volume"))
        assertEquals(ConfigValue.Bool(true), config.effectiveRaw("audio.muted"))
        val loaded = config.loadEnvironment(mapOf("MA3D_AUDIO_VOLUME" to "0.9", "OTHER" to "x"), "MA3D_")
        assertEquals(1, loaded)
        assertEquals(ConfigValue.DoubleValue(0.9), config.effectiveRaw("audio.volume"))
        assertEquals(ConfigLayer.ENVIRONMENT, config.sourceLayer("audio.volume"))
    }

    @Test
    public fun changeListenersAndDiff() {
        val config = LayeredConfig()
        val changes = mutableListOf<ConfigChange>()
        val unsubscribe = config.onChange { changes.add(it) }
        val key = ConfigKey.int("net.port", 7777)
        config.set(key, 8888, ConfigLayer.FILE)
        val before = config.snapshot()
        config.set(key, 9999, ConfigLayer.OVERRIDES)
        val after = config.snapshot()
        assertEquals(2, changes.size)
        assertEquals(ConfigValue.IntValue(7777).let { null }, changes[0].previous)
        val diff = LayeredConfig.diff(before, after)
        assertEquals(1, diff.size)
        assertEquals("net.port", diff[0].key)
        unsubscribe()
        config.set(key, 1111, ConfigLayer.OVERRIDES)
        assertEquals(2, changes.size)
        assertTrue(config.render().contains("net.port = 1111"))
    }

    @Test
    public fun configValueParsing() {
        assertEquals(ConfigValue.Bool(true), ConfigValue.parse(" true "))
        assertEquals(ConfigValue.IntValue(-42), ConfigValue.parse("-42"))
        assertEquals(ConfigValue.DoubleValue(1.5), ConfigValue.parse("1.5"))
        assertEquals(ConfigValue.Text("hello"), ConfigValue.parse("hello"))
    }

    @Test
    public fun featureFlagRolloutIsStableAndMonotonic() {
        val subjects = (0 until 1000).map { "player-$it" }
        val ten = FeatureFlag("new-ui", rolloutPercent = 10)
        val fifty = FeatureFlag("new-ui", rolloutPercent = 50)
        val enabledTen = subjects.filter { ten.isEnabledFor(it) }.toSet()
        val enabledFifty = subjects.filter { fifty.isEnabledFor(it) }.toSet()
        assertTrue(enabledTen.isNotEmpty())
        assertTrue(enabledFifty.containsAll(enabledTen))
        assertTrue(enabledFifty.size in 400..600, "rollout size ${enabledFifty.size}")
        assertEquals(enabledTen, subjects.filter { FeatureFlag("new-ui", rolloutPercent = 10).isEnabledFor(it) }.toSet())
    }

    @Test
    public fun featureFlagOverridesAndRegistry() {
        val flags = FeatureFlags()
        val flag = flags.register(FeatureFlag("beta", defaultEnabled = false, rolloutPercent = 0))
        assertFalse(flags.isEnabled("beta", "player-1"))
        flag.setOverride("player-1", true)
        assertTrue(flags.isEnabled("beta", "player-1"))
        assertFalse(flags.isEnabled("unknown", "player-1"))
        assertTrue(flags.isEnabled("unknown", "player-1", defaultValue = true))
        assertEquals(mapOf("beta" to true), flags.evaluateAll("player-1"))
        assertFailsWith<IllegalArgumentException> { flags.register(FeatureFlag("beta")) }
    }
}
