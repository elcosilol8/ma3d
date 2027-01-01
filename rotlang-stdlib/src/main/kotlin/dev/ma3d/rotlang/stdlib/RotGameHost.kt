package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult
import java.security.MessageDigest

/**
 * The Rotlang game host: every engine system a script needs to write a
 * complete game in Rotlang, owned by Kotlin and exposed as flat host
 * functions via [registerInto].
 *
 * The Ma3d split (Emanuel's design direction): **a game is written in
 * Rotlang** — gameplay, AI, HUD, scenes, scoring — while Kotlin provides
 * the heavy reusable systems: entity storage ([entities]/[components]),
 * AABB physics ([physics]), the draw list ([render]), audio events
 * ([audio]), scenes + persistent state ([scenes]), versioned saves
 * ([save]), clock/timers ([clock]), seeded RNG streams ([rng]), input
 * ([input]) and gameplay events ([events]). Kotlin extensions remain
 * possible for performance-critical systems, but nothing in a normal game
 * requires them.
 *
 * Frame contract with the Kotlin shell:
 * ```
 * host.beginTick(dt, inputFrame)   // edges, timers, draw list cleared
 * script.call("onTick", [dt])      // the whole game, in Rotlang
 * val frame = host.render.commands()
 * val sounds = host.audio.drain()
 * ```
 * Host state lives outside the script module, so hot-reloading the script
 * preserves the world by construction; [snapshot]/[restore] and
 * [stateHash] exist for checkpoints, replays and deterministic tests.
 */
public class RotGameHost(
    seed: Long = GameRng.DEFAULT_SEED,
) {
    public val entities: GameEntities = GameEntities()
    public val components: GameComponents = GameComponents(entities)
    public val input: GameInput = GameInput()
    public val physics: GamePhysics = GamePhysics(entities)
    public val render: GameRender = GameRender()
    public val audio: GameAudio = GameAudio()
    public val scenes: GameScenes = GameScenes()
    public val save: GameSave = GameSave()
    public val clock: GameClock = GameClock()
    public val rng: GameRng = GameRng(seed)
    public val events: GameEvents = GameEvents()

    // Wave 5: multiplayer, animation, UI, structured coroutines and
    // asset streaming. All deterministic, all driven from Rotlang
    // through the host API, all empty until a script declares them.
    public val net: GameNet = GameNet(seed)
    public val animation: GameAnimation = GameAnimation()
    public val ui: GameUi = GameUi()
    public val tasks: GameTasks = GameTasks()
    public val assets: GameAssets = GameAssets()

    private val initialSeed: Long = seed
    private var lastSceneForTasks: String = ""

    /**
     * Calls a script function by name, as a typed outcome. Wired by
     * [bindScript]; task steps, RPC dispatch and UI callbacks use it.
     */
    public var scriptInvoker: ((String, List<RotValue>) -> RotOutcome<RotValue>)? = null
        private set

    /** Binds the game script module so tasks/RPC/UI can call into it. */
    public fun bindScript(module: ScriptModule) {
        val invoker: (String, List<RotValue>) -> RotOutcome<RotValue> = { name, args ->
            when (val result = module.call(name, args)) {
                is VmResult.Ok -> rotOk(result.value)
                is VmResult.Err -> rotErr("host.script_error", result.error.message)
            }
        }
        scriptInvoker = invoker
        tasks.invoker = invoker
        tasks.eventSink = { name, value -> events.emit(name, value, clock.tick) }
    }

    /** Invokes a script function, or a typed error when unbound. */
    public fun invokeScript(
        name: String,
        args: List<RotValue> = emptyList(),
    ): RotOutcome<RotValue> =
        scriptInvoker?.invoke(name, args)
            ?: rotErr("host.no_script", "no script bound; call bindScript first")

    /** Appends the UI tree to the draw list at [layer]. */
    public fun renderUi(layer: Int = 20) {
        for (command in ui.render(layer)) render.addCommand(command)
    }

    /**
     * Registers every game host function into [registry] (alongside
     * `RotlangStdlib.registerAll`) and returns their documentation
     * catalog. Call once, before compiling the game script: scripts are
     * checked against the signatures registered at compile time.
     */
    public fun registerInto(registry: HostRegistry): List<HostFunctionDoc> =
        registerGameHostApi(this, registry) + registerWave5HostApi(this, registry)

    /**
     * Starts a tick: installs input (computing pressed/released edges),
     * advances clock/timers and scene age, decays screen shake and
     * clears the draw list. The script then runs its tick function.
     */
    public fun beginTick(
        dt: Double,
        frame: GameInputFrame = GameInputFrame.NONE,
    ) {
        input.setFrame(frame)
        clock.advance(dt)
        scenes.advanceTick()
        render.decayShake()
        render.clear()
        advanceWave5(dt)
    }

    /**
     * Wave-5 subsystem advance, in dependency order: network deliveries
     * land, animation moves (events join the gameplay event queue),
     * tasks resume (entity/scene-bound ones auto-cancel first), assets
     * stream under their byte budget. All no-ops when unused.
     */
    private fun advanceWave5(dt: Double) {
        net.advance(clock.tick)
        for (fired in animation.advance(dt, clock.tick)) {
            events.emit("anim:" + fired.name, fired.payload, clock.tick)
        }
        if (scenes.current != lastSceneForTasks) {
            if (lastSceneForTasks.isNotEmpty()) tasks.cancelForScene(lastSceneForTasks)
            lastSceneForTasks = scenes.current
        }
        for (task in tasks.activeTasks()) {
            if (task.entityId >= 0L && !entities.alive(task.entityId)) {
                tasks.cancelForEntity(task.entityId)
            }
        }
        tasks.advance(clock.tick, dt)
        assets.pump(clock.tick)
    }

    /** Full restorable copy of the world (see [GameHostSnapshot]). */
    public fun snapshot(): GameHostSnapshot =
        GameHostSnapshot(
            entities = entities.all(),
            nextEntityId = entities.nextEntityId,
            tick = clock.tick,
            timeSeconds = clock.timeSeconds,
            scene = scenes.current,
            previousScene = scenes.previous,
            sceneStack = scenes.stack(),
            persistent = scenes.persistentSnapshot(),
            saveData = save.snapshot(),
            saveVersion = save.version,
            timers = clock.timersSnapshot(),
            rngStates = rng.statesSnapshot(),
            camera = render.camera,
            currentMusic = audio.currentMusic,
            gravityX = physics.gravityX,
            gravityY = physics.gravityY,
            net = net.snapshot(),
            animation = animation.snapshot(),
            ui = ui.snapshot(),
            tasks = tasks.snapshot(),
            assets = assets.snapshot(),
        )

    /** Restores a [snapshot]; draw/audio/event queues are cleared. */
    public fun restore(snapshot: GameHostSnapshot) {
        entities.restore(snapshot.entities, snapshot.nextEntityId)
        clock.restore(snapshot.tick, snapshot.timeSeconds, snapshot.timers)
        scenes.restore(
            snapshot.scene,
            snapshot.previousScene,
            snapshot.sceneStack,
            snapshot.persistent,
        )
        save.restore(snapshot.saveData, snapshot.saveVersion)
        rng.restore(snapshot.rngStates)
        render.restoreCamera(snapshot.camera)
        render.clear()
        audio.restoreMusic(snapshot.currentMusic, audio.musicVolume)
        audio.drain()
        events.clear()
        physics.setGravity(snapshot.gravityX, snapshot.gravityY)
        if (snapshot.net != null) net.restore(snapshot.net) else net.reset()
        if (snapshot.animation != null) animation.restore(snapshot.animation) else animation.reset()
        if (snapshot.ui != null) ui.restore(snapshot.ui) else ui.reset()
        if (snapshot.tasks != null) tasks.restore(snapshot.tasks) else tasks.reset()
        if (snapshot.assets != null) assets.restore(snapshot.assets) else assets.reset()
        lastSceneForTasks = scenes.current
    }

    /** Back to a fresh world with the original seed (new game / tests). */
    public fun reset() {
        entities.reset()
        input.reset()
        physics.reset()
        render.reset()
        audio.reset()
        scenes.reset()
        save.reset()
        clock.reset()
        rng.reset(initialSeed)
        events.reset()
        net.reset()
        animation.reset()
        ui.reset()
        tasks.reset()
        assets.reset()
        lastSceneForTasks = ""
    }

    /**
     * SHA-256 over a canonical serialization of the world: entities
     * (sorted by id, floats by raw bits), tick/time, scene + persistent
     * store, save data, timers, RNG stream states, camera, music and
     * gravity. Two runs with the same seed and scripted input produce
     * the same hash; any gameplay divergence changes it. Transient
     * queues (draw list, pending audio/events) are excluded: they are
     * outputs, not state.
     */
    public fun stateHash(): String {
        val out = StringBuilder()
        out.append("tick=").append(clock.tick)
        out.append(";time=").append(bits(clock.timeSeconds))
        out.append(";scene=").append(scenes.current)
        out.append(";prev=").append(scenes.previous)
        out.append(";stack=").append(scenes.stack().joinToString(","))
        out
            .append(";gravity=")
            .append(bits(physics.gravityX))
            .append(',')
            .append(bits(physics.gravityY))
        out
            .append(";camera=")
            .append(bits(render.camera.x))
            .append(',')
            .append(bits(render.camera.y))
            .append(',')
            .append(bits(render.camera.zoom))
            .append(',')
            .append(bits(render.camera.shake))
        out.append(";music=").append(audio.currentMusic)
        out.append(";nextId=").append(entities.nextEntityId)
        for (entity in entities.all()) {
            out
                .append(";e")
                .append(entity.id)
                .append(':')
                .append(entity.kind)
            out
                .append(',')
                .append(bits(entity.x))
                .append(',')
                .append(bits(entity.y))
            out
                .append(',')
                .append(bits(entity.vx))
                .append(',')
                .append(bits(entity.vy))
            out
                .append(',')
                .append(bits(entity.width))
                .append(',')
                .append(bits(entity.height))
            out
                .append(',')
                .append(bits(entity.health))
                .append(',')
                .append(bits(entity.maxHealth))
            out
                .append(',')
                .append(entity.sprite)
                .append(',')
                .append(entity.tag)
            out
                .append(',')
                .append(entity.solid)
                .append(',')
                .append(bits(entity.gravityScale))
            out
                .append(',')
                .append(entity.facing)
                .append(',')
                .append(entity.grounded)
            out.append(',').append(entity.ageTicks)
            appendValueMap(out, entity.data)
        }
        out.append(";persistent")
        appendValueMap(out, scenes.persistentSnapshot())
        out.append(";save v=").append(save.version)
        appendValueMap(out, save.snapshot())
        for (timer in clock.timersSnapshot().sortedBy { it.name }) {
            out
                .append(";timer ")
                .append(timer.name)
                .append(',')
                .append(bits(timer.remaining))
                .append(',')
                .append(bits(timer.duration))
                .append(',')
                .append(timer.repeat)
                .append(',')
                .append(timer.fireCount)
        }
        for ((stream, state) in rng.statesSnapshot().toSortedMap()) {
            out
                .append(";rng ")
                .append(stream)
                .append('=')
                .append(state)
        }
        out.append(';').append(net.hashSummary())
        out.append(';').append(animation.hashSummary())
        out.append(';').append(ui.hashSummary())
        out.append(';').append(tasks.hashSummary())
        out.append(';').append(assets.hashSummary())
        val digest = MessageDigest.getInstance("SHA-256").digest(out.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun bits(value: Double): String = value.toRawBits().toString(16)

    private fun appendValueMap(
        out: StringBuilder,
        map: Map<String, RotValue>,
    ) {
        for (key in map.keys.sorted()) {
            out.append('[').append(key).append('=')
            appendValue(out, map.getValue(key))
            out.append(']')
        }
    }

    private fun appendValue(
        out: StringBuilder,
        value: RotValue,
    ) {
        when (value) {
            is RotValue.IntValue -> out.append('i').append(value.value)
            is RotValue.FloatValue -> out.append('f').append(bits(value.value))
            is RotValue.BoolValue -> out.append('b').append(value.value)
            is RotValue.StringValue ->
                out
                    .append('s')
                    .append(value.value.length)
                    .append(':')
                    .append(value.value)
            is RotValue.ListValue -> {
                out.append('[')
                value.values.forEachIndexed { index, element ->
                    if (index > 0) out.append(',')
                    appendValue(out, element)
                }
                out.append(']')
            }
            is RotValue.MapValue -> appendValueMap(out, value.entries)
            RotValue.NullValue -> out.append("null")
            RotValue.UnitValue -> out.append("unit")
            is RotValue.FunctionValue -> out.append("fn:").append(value.functionName)
        }
    }

    /** Deep-copied persistent value helper for shells/tests. */
    public fun persistentValue(key: String): RotValue = scenes.persistGet(key, RotValue.NullValue).let { RotValues.deepCopy(it) }
}
