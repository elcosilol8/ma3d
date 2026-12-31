package dev.ma3d.core

import dev.ma3d.ecs.Entity
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SceneBinaryTest {
    @Test fun `scene round trip preserves hierarchy transforms entities`() {
        val scene = Scene("Level1")
        val parent =
            scene.root.addChild(
                SceneNode(
                    "Parent",
                    Transform(position = Vec3(1f, 2f, 3f)),
                    Entity(7, 2),
                ),
            )
        parent.addChild(
            SceneNode(
                "Child",
                Transform(
                    position = Vec3(0f, 1f, 0f),
                    rotation = Quat.axisAngle(Vec3.UNIT_Y, 0.5f),
                    scale = Vec3(2f, 2f, 2f),
                ),
                Entity(8, 0),
            ),
        )
        scene.root.addChild(SceneNode("Sibling"))
        val bytes = SceneBinary.serialize(scene)
        val restored = SceneBinary.deserialize(bytes)
        assertEquals("Level1", restored.name)
        assertEquals(scene.nodeCount(), restored.nodeCount())
        val restoredParent = restored.root.findByName("Parent")!!
        assertEquals(Vec3(1f, 2f, 3f), restoredParent.localTransform.position)
        assertEquals(Entity(7, 2), restoredParent.entity)
        val restoredChild = restored.root.findByName("Child")!!
        assertEquals(Vec3(2f, 2f, 2f), restoredChild.localTransform.scale)
        assertEquals(Entity(8, 0), restoredChild.entity)
        assertEquals(SceneBinary.fingerprint(scene), SceneBinary.fingerprint(restored))
    }

    @Test fun `corrupted scene bytes rejected`() {
        val scene = Scene("X")
        val bytes = SceneBinary.serialize(scene)
        val corrupted = bytes.copyOf()
        corrupted[corrupted.size - 6] = (corrupted[corrupted.size - 6].toInt() xor 1).toByte()
        assertFailsWith<CoreFormatException> { SceneBinary.deserialize(corrupted) }
        assertFailsWith<CoreFormatException> { SceneBinary.deserialize(byteArrayOf(1, 2, 3)) }
    }
}

class SystemsTest {
    @Test fun `event bus typed and wildcard`() {
        val bus = EventBus()
        val received = mutableListOf<String>()
        val subscription = bus.subscribe<String> { received.add("string:$it") }
        bus.subscribeAll { received.add("all:$it") }
        bus.publish("hello")
        bus.publish(42)
        assertEquals(listOf("string:hello", "all:hello", "all:42"), received)
        subscription.unsubscribe()
        bus.publish("again")
        assertEquals("all:again", received[received.size - 1])
        val queue = EventQueue(bus)
        queue.enqueue("queued")
        assertEquals(1, queue.pendingCount)
        assertEquals(1, queue.dispatchAll())
    }

    @Test fun `state machine transitions and guards`() {
        val machine = StateMachine("idle")
        var entered = 0
        machine.defineState("idle")
        machine.defineState("run", onEnter = { entered++ })
        machine.addTransition("idle", "start", "run")
        machine.addTransition("run", "stop", "idle") { false }
        assertTrue(machine.fire("start"))
        assertEquals("run", machine.currentState)
        assertEquals(1, entered)
        assertTrue(!machine.fire("stop"))
        assertEquals("run", machine.currentState)
        machine.update(0.5)
        assertEquals(0.5, machine.timeInState)
    }

    @Test fun `behavior tree sequence selector inverter`() {
        var counter = 0
        val tree =
            BehaviorSequence(
                listOf(
                    BehaviorCondition { true },
                    BehaviorAction {
                        counter++
                        if (counter < 3) BehaviorStatus.RUNNING else BehaviorStatus.SUCCESS
                    },
                ),
            )
        assertEquals(BehaviorStatus.RUNNING, tree.tick(0.1))
        assertEquals(BehaviorStatus.RUNNING, tree.tick(0.1))
        assertEquals(BehaviorStatus.SUCCESS, tree.tick(0.1))
        val selector =
            BehaviorSelector(
                listOf(
                    BehaviorCondition { false },
                    BehaviorCondition { true },
                ),
            )
        assertEquals(BehaviorStatus.SUCCESS, selector.tick(0.1))
        assertEquals(
            BehaviorStatus.SUCCESS,
            BehaviorInverter(BehaviorCondition { false }).tick(0.1),
        )
        val wait = BehaviorWait(0.25)
        assertEquals(BehaviorStatus.RUNNING, wait.tick(0.1))
        assertEquals(BehaviorStatus.RUNNING, wait.tick(0.1))
        assertEquals(BehaviorStatus.SUCCESS, wait.tick(0.1))
    }

    @Test fun `command stack undo redo transaction`() {
        val stack = CommandStack()
        var value = 0
        stack.execute("inc", { value++ }, { value-- })
        stack.execute("inc", { value++ }, { value-- })
        assertEquals(2, value)
        assertTrue(stack.undo())
        assertEquals(1, value)
        assertTrue(stack.redo())
        assertEquals(2, value)
        stack.beginTransaction("double")
        stack.execute("inc", { value++ }, { value-- })
        stack.execute("inc", { value++ }, { value-- })
        stack.endTransaction()
        assertEquals(4, value)
        assertTrue(stack.undo())
        assertEquals(2, value)
    }

    @Test fun `timer scheduler and task scheduler`() {
        val timers = TimerScheduler()
        var fired = 0
        timers.after(1.0) { fired++ }
        timers.every(0.5) { fired += 10 }
        timers.update(0.6)
        assertEquals(10, fired)
        timers.update(0.6)
        assertEquals(21, fired)
        val tasks = TaskScheduler()
        var steps = 0
        val task =
            tasks.start("counter") {
                repeat(3) {
                    steps++
                    yield(Unit)
                }
            }
        tasks.update()
        tasks.update()
        assertEquals(2, steps)
        tasks.update()
        tasks.update()
        assertEquals(TaskScheduler.TaskStatus.COMPLETED, task.status)
    }

    @Test fun `blackboard typed values`() {
        val board = Blackboard()
        board.set("target", 42)
        board.set("name", "hero")
        assertEquals(42, board.get<Int>("target"))
        assertEquals("hero", board.get<String>("name"))
        assertTrue(board.has("target"))
        board.remove("target")
        assertTrue(!board.has("target"))
    }
}

class CollectionsTest {
    @Test fun `ring buffer overwrites oldest`() {
        val ring = RingBuffer<Int>(3)
        ring.push(1)
        ring.push(2)
        ring.push(3)
        assertEquals(1, ring.push(4))
        assertEquals(listOf(2, 3, 4), ring.toList())
        assertEquals(2, ring.popOldest())
        assertEquals(listOf(3, 4), ring.toList())
    }

    @Test fun `object pool limits and resets`() {
        var resets = 0
        val pool =
            ObjectPool(2, factory = { StringBuilder() }, reset = {
                it.clear()
                resets++
            })
        val a = pool.acquire()!!
        val b = pool.acquire()!!
        assertTrue(pool.acquire() == null)
        a.append("x")
        pool.release(a)
        assertEquals(1, resets)
        val c = pool.acquire()!!
        assertEquals("", c.toString())
        pool.release(b)
        pool.release(c)
        assertEquals(0, pool.inUseCount)
    }

    @Test fun `sparse set and map`() {
        val set = SparseSet()
        set.add(10)
        set.add(20)
        set.add(30)
        assertTrue(20 in set)
        set.remove(20)
        assertTrue(20 !in set)
        assertEquals(2, set.size)
        val map = SparseMap<String>()
        map.put(5, "five")
        map.put(9, "nine")
        assertEquals("five", map[5])
        map.remove(5)
        assertTrue(map[5] == null)
        assertEquals("nine", map[9])
    }

    @Test fun `bit set algebra`() {
        val a = BitSet()
        a.set(1)
        a.set(5)
        a.set(100)
        val b = BitSet()
        b.set(5)
        b.set(7)
        assertEquals(listOf(5), a.and(b).toList())
        assertEquals(listOf(1, 5, 7, 100), a.or(b).toList())
        assertEquals(listOf(1, 100), a.andNot(b).toList())
        assertTrue(a.intersects(b))
        assertEquals(5, a.nextSetBit(2))
        assertEquals(3, a.size)
    }

    @Test fun `priority queue orders by priority then fifo`() {
        val queue = PriorityQueue<String>()
        queue.push("low", 10.0)
        queue.push("high", 1.0)
        queue.push("mid", 5.0)
        queue.push("high2", 1.0)
        assertEquals("high", queue.pop())
        assertEquals("high2", queue.pop())
        assertEquals("mid", queue.pop())
        assertEquals("low", queue.pop())
        assertTrue(queue.pop() == null)
    }

    @Test fun `slot allocator generations`() {
        val allocator = SlotAllocator()
        val first = allocator.allocate()
        assertTrue(allocator.isAlive(first))
        assertTrue(allocator.release(first))
        assertTrue(!allocator.isAlive(first))
        val second = allocator.allocate()
        assertEquals(first.index, second.index)
        assertTrue(second.generation > first.generation)
        assertTrue(!allocator.release(first))
    }
}

class RuntimeTest {
    @Test fun `profiler statistics`() {
        val profiler = FrameProfiler()
        profiler.recordFrameMillis(16f)
        profiler.recordFrameMillis(17f)
        profiler.recordFrameMillis(33f)
        assertEquals(3, profiler.frameCount)
        assertTrue(profiler.averageFrameMillis() in 21f..23f)
        assertEquals(33f, profiler.worstFrameMillis())
        profiler.section("update") { }
        assertEquals(1L, profiler.sectionStats("update")!!.callCount)
    }

    @Test fun `logger levels and ring sink`() {
        val sink = RingLogSink(10)
        val logger = Logger("game").addSink(sink)
        logger.minimumLevel = LogLevel.WARN
        logger.info("ignored")
        logger.error("boom")
        assertEquals(1, sink.records().size)
        assertEquals("[ERROR] game: boom", sink.formatted()[0])
    }

    @Test fun `config typed values and text round trip`() {
        val config = Config()
        config.loadFromText(
            """
            # comment
            [video]
            width=1920
            fullscreen=true
            scale=1.5
            title="My Game"
            """.trimIndent(),
        )
        assertEquals(1920, config.getInt("video.width"))
        assertTrue(config.getBoolean("video.fullscreen"))
        assertEquals(1.5, config.getDouble("video.scale"))
        assertEquals("My Game", config.getString("video.title"))
        var changes = 0
        config.onChange("video.width") { _, _ -> changes++ }
        config.setInt("video.width", 1280)
        assertEquals(1, changes)
        val restored = Config()
        restored.loadFromText(config.saveToText())
        assertEquals(1280, restored.getInt("video.width"))
    }

    @Test fun `input map actions axes deadzone`() {
        val input = InputMap()
        input.bindButton("jump", 0)
        input.bindButton("jump", 1)
        input.bindAxis("moveX", 0)
        input.setButton(0, true)
        assertTrue(input.isPressed("jump"))
        assertTrue(input.justPressed("jump"))
        input.endFrame()
        assertTrue(!input.justPressed("jump"))
        input.setButton(0, false)
        assertTrue(input.justReleased("jump"))
        input.setAxis(0, 0.1f)
        assertEquals(0f, input.axisValue("moveX", deadzone = 0.15f))
        input.setAxis(0, 1f)
        assertEquals(1f, input.axisValue("moveX", deadzone = 0.15f))
    }

    @Test fun `input recording and save slots round trip`() {
        val recording = InputRecording()
        recording.record(InputFrame(0, 1, 0.5f, -0.5f))
        recording.record(InputFrame(10, 3, 0f, 1f))
        val restored = InputRecording.deserialize(recording.serialize())
        assertEquals(2, restored.frameCount)
        assertEquals(3, restored.frameAt(10)!!.buttons)
        assertEquals(recording.fingerprint(), restored.fingerprint())
        val store = SaveSlotStore()
        store.save(SaveSlot(1, 1000L, 3600L, "progress".encodeToByteArray()))
        val loaded = store.load(1)!!
        assertEquals("progress", loaded.payload.decodeToString())
        assertEquals(3600L, loaded.playtimeSeconds)
        assertEquals(listOf(1), store.occupiedSlots())
    }
}
