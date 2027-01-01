package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue

/**
 * Script-facing surface of [RotGameHost]: flat, typed host functions a
 * Rotlang game calls to run a complete game — entities/ECS, input,
 * physics, draw-list rendering/HUD, audio events, scenes, versioned
 * saves, time/timers, seeded RNG and events.
 *
 * Conventions, coherent with the rest of the stdlib:
 * - Entity ids are `Int`; -1 means "none". Dead-id reads return defaults
 *   (0 / "" / false / null), dead-id writes return false. Nothing throws
 *   across the boundary for gameplay-level mistakes.
 * - Positions are AABB centers in pixels, y down; velocities px/s.
 * - Colors are "#rrggbb" strings; layers order the draw list.
 * - Every function is documented in the returned catalog (LSP/docs).
 */
internal fun registerGameHostApi(
    host: RotGameHost,
    registry: HostRegistry,
): List<HostFunctionDoc> = GameHostRegistrar(host, registry).registerAll()

/** Registers the flat host API, one method per area, collecting the catalog. */
private class GameHostRegistrar(
    private val host: RotGameHost,
    private val registry: HostRegistry,
) {
    private val docs = mutableListOf<HostFunctionDoc>()
    private val entities = host.entities
    private val components = host.components
    private val input = host.input
    private val physics = host.physics
    private val render = host.render
    private val audio = host.audio
    private val scenes = host.scenes
    private val save = host.save
    private val clock = host.clock
    private val rng = host.rng
    private val events = host.events

    fun registerAll(): List<HostFunctionDoc> {
        registerEntities()
        registerComponents()
        registerEntityState()
        registerInput()
        registerPhysics()
        registerCollisions()
        registerDrawPrimitives()
        registerHudAndCamera()
        registerAudio()
        registerScenes()
        registerSave()
        registerTime()
        registerRandom()
        registerEvents()
        return docs
    }

    private fun reg(
        name: String,
        category: String,
        summary: String,
        params: List<Pair<String, String>>,
        returns: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(
            HostSignature(name, params.map { HostParameter(it.first, it.second) }, returns),
            body,
        )
        val signature =
            "$name(${params.joinToString(", ") { "${it.first}: ${it.second}" }})" +
                if (returns == "Unit") "" else " -> $returns"
        docs += HostFunctionDoc(name, category, summary, signature)
    }

    private fun int(value: RotValue): Long = (value as RotValue.IntValue).value

    private fun float(value: RotValue): Double =
        when (value) {
            is RotValue.FloatValue -> value.value
            is RotValue.IntValue -> value.value.toDouble()
            else -> 0.0
        }

    private fun string(value: RotValue): String = (value as RotValue.StringValue).value

    private fun bool(value: RotValue): Boolean = (value as RotValue.BoolValue).value

    private fun intValue(value: Long): RotValue = RotValue.IntValue(value)

    private fun floatValue(value: Double): RotValue = RotValue.FloatValue(value)

    private fun boolValue(value: Boolean): RotValue = RotValue.BoolValue(value)

    private fun stringValue(value: String): RotValue = RotValue.StringValue(value)

    private fun idList(ids: List<Long>): RotValue = RotValue.ListValue(ids.map { RotValue.IntValue(it) })

    /** Entities / ECS: spawn, despawn, queries. */
    private fun registerEntities() {
        reg(
            "spawnEntity",
            "entities",
            "Spawn an entity of a kind at a center position; returns its id",
            listOf(
                "kind" to "String",
                "x" to "Float",
                "y" to "Float",
                "width" to "Float",
                "height" to "Float",
            ),
            "Int",
        ) { args ->
            intValue(
                entities.spawn(
                    string(args[0]),
                    float(args[1]),
                    float(args[2]),
                    float(args[3]),
                    float(args[4]),
                ),
            )
        }
        reg("despawnEntity", "entities", "Remove an entity; true when it existed", listOf("id" to "Int"), "Bool") {
            boolValue(entities.despawn(int(it[0])))
        }
        reg(
            "clearEntities",
            "entities",
            "Remove all entities of a kind (\"\" = all); returns count",
            listOf("kind" to "String"),
            "Int",
        ) { args ->
            val kind = string(args[0])
            intValue(entities.clear(if (kind.isEmpty()) null else kind).toLong())
        }
        reg("entityAlive", "entities", "True when the id is a living entity", listOf("id" to "Int"), "Bool") {
            boolValue(entities.alive(int(it[0])))
        }
        reg(
            "entityCount",
            "entities",
            "Living entities of a kind (\"\" = all)",
            listOf("kind" to "String"),
            "Int",
        ) { args ->
            val kind = string(args[0])
            intValue(entities.count(if (kind.isEmpty()) null else kind).toLong())
        }
        reg(
            "queryEntities",
            "entities",
            "Ids of living entities of a kind (\"\" = all), spawn order",
            listOf("kind" to "String"),
            "List",
        ) { args ->
            val kind = string(args[0])
            idList(entities.ids(if (kind.isEmpty()) null else kind))
        }
        reg(
            "queryRadius",
            "entities",
            "Ids within radius of a point, nearest first (kind \"\" = all)",
            listOf("x" to "Float", "y" to "Float", "radius" to "Float", "kind" to "String"),
            "List",
        ) { args ->
            val kind = string(args[3])
            idList(
                entities.queryRadius(
                    float(args[0]),
                    float(args[1]),
                    float(args[2]),
                    if (kind.isEmpty()) null else kind,
                ),
            )
        }
        reg(
            "nearestEntity",
            "entities",
            "Nearest entity of a kind within maxDistance, or -1",
            listOf("x" to "Float", "y" to "Float", "kind" to "String", "maxDistance" to "Float"),
            "Int",
        ) { args ->
            val kind = string(args[2])
            intValue(
                entities.nearest(
                    float(args[0]),
                    float(args[1]),
                    if (kind.isEmpty()) null else kind,
                    float(args[3]),
                ),
            )
        }
        reg("findByTag", "entities", "First entity with a tag, or -1", listOf("tag" to "String"), "Int") {
            intValue(entities.findByTag(string(it[0])))
        }
        reg("entityKind", "entities", "Kind of an entity (\"\" when dead)", listOf("id" to "Int"), "String") {
            stringValue(components.kind(int(it[0])))
        }
        reg(
            "setEntityKind",
            "entities",
            "Change an entity's kind",
            listOf("id" to "Int", "kind" to "String"),
            "Bool",
        ) { boolValue(components.setKind(int(it[0]), string(it[1]))) }
    }

    /** Components: position, velocity, size, health. */
    private fun registerComponents() {
        reg("entityX", "entities", "Center x", listOf("id" to "Int"), "Float") {
            floatValue(components.x(int(it[0])))
        }
        reg("entityY", "entities", "Center y", listOf("id" to "Int"), "Float") {
            floatValue(components.y(int(it[0])))
        }
        reg(
            "setPosition",
            "entities",
            "Teleport an entity center",
            listOf("id" to "Int", "x" to "Float", "y" to "Float"),
            "Bool",
        ) { boolValue(components.setPosition(int(it[0]), float(it[1]), float(it[2]))) }
        reg(
            "moveEntity",
            "entities",
            "Move an entity by a delta (no collision resolution)",
            listOf("id" to "Int", "dx" to "Float", "dy" to "Float"),
            "Bool",
        ) { boolValue(components.translate(int(it[0]), float(it[1]), float(it[2]))) }
        reg("entityVx", "entities", "Velocity x (px/s)", listOf("id" to "Int"), "Float") {
            floatValue(components.vx(int(it[0])))
        }
        reg("entityVy", "entities", "Velocity y (px/s)", listOf("id" to "Int"), "Float") {
            floatValue(components.vy(int(it[0])))
        }
        reg(
            "setVelocity",
            "entities",
            "Set velocity (px/s)",
            listOf("id" to "Int", "vx" to "Float", "vy" to "Float"),
            "Bool",
        ) { boolValue(components.setVelocity(int(it[0]), float(it[1]), float(it[2]))) }
        reg(
            "addVelocity",
            "entities",
            "Add an impulse to velocity (knockback, jump pads)",
            listOf("id" to "Int", "dvx" to "Float", "dvy" to "Float"),
            "Bool",
        ) { boolValue(components.addVelocity(int(it[0]), float(it[1]), float(it[2]))) }
        reg("entityWidth", "entities", "AABB width", listOf("id" to "Int"), "Float") {
            floatValue(components.width(int(it[0])))
        }
        reg("entityHeight", "entities", "AABB height", listOf("id" to "Int"), "Float") {
            floatValue(components.height(int(it[0])))
        }
        reg(
            "setEntitySize",
            "entities",
            "Resize the AABB",
            listOf("id" to "Int", "width" to "Float", "height" to "Float"),
            "Bool",
        ) { boolValue(components.setSize(int(it[0]), float(it[1]), float(it[2]))) }
        reg("entityHealth", "entities", "Current health", listOf("id" to "Int"), "Float") {
            floatValue(components.health(int(it[0])))
        }
        reg("entityMaxHealth", "entities", "Maximum health", listOf("id" to "Int"), "Float") {
            floatValue(components.maxHealth(int(it[0])))
        }
        reg(
            "setMaxHealth",
            "entities",
            "Set max health, optionally refilling",
            listOf("id" to "Int", "maxHealth" to "Float", "refill" to "Bool"),
            "Bool",
        ) { boolValue(components.setMaxHealth(int(it[0]), float(it[1]), bool(it[2]))) }
        reg(
            "setHealth",
            "entities",
            "Set current health (clamped)",
            listOf("id" to "Int", "health" to "Float"),
            "Bool",
        ) { boolValue(components.setHealth(int(it[0]), float(it[1]))) }
        reg(
            "damageEntity",
            "entities",
            "Apply damage; returns remaining health",
            listOf("id" to "Int", "amount" to "Float"),
            "Float",
        ) { floatValue(components.damage(int(it[0]), float(it[1]))) }
        reg(
            "healEntity",
            "entities",
            "Heal; returns resulting health",
            listOf("id" to "Int", "amount" to "Float"),
            "Float",
        ) { floatValue(components.heal(int(it[0]), float(it[1]))) }
    }

    /** Components: sprite, tag, solid, gravity, data bag. */
    private fun registerEntityState() {
        reg("entitySprite", "entities", "Sprite key (\"\" = draw a rect)", listOf("id" to "Int"), "String") {
            stringValue(components.sprite(int(it[0])))
        }
        reg(
            "setSprite",
            "entities",
            "Set the sprite/atlas key",
            listOf("id" to "Int", "sprite" to "String"),
            "Bool",
        ) { boolValue(components.setSprite(int(it[0]), string(it[1]))) }
        reg("entityTag", "entities", "Free-form tag", listOf("id" to "Int"), "String") {
            stringValue(components.tag(int(it[0])))
        }
        reg(
            "setTag",
            "entities",
            "Set the free-form tag",
            listOf("id" to "Int", "tag" to "String"),
            "Bool",
        ) { boolValue(components.setTag(int(it[0]), string(it[1]))) }
        reg(
            "hasTag",
            "entities",
            "True when the entity carries the tag",
            listOf("id" to "Int", "tag" to "String"),
            "Bool",
        ) { boolValue(components.hasTag(int(it[0]), string(it[1]))) }
        reg("entitySolid", "entities", "True when the entity blocks movement", listOf("id" to "Int"), "Bool") {
            boolValue(components.solid(int(it[0])))
        }
        reg(
            "setSolid",
            "entities",
            "Make the entity block (or stop blocking) movement",
            listOf("id" to "Int", "solid" to "Bool"),
            "Bool",
        ) { boolValue(components.setSolid(int(it[0]), bool(it[1]))) }
        reg("entityGravityScale", "entities", "Gravity multiplier", listOf("id" to "Int"), "Float") {
            floatValue(components.gravityScale(int(it[0])))
        }
        reg(
            "setGravityScale",
            "entities",
            "Set gravity multiplier (0 floats, 1 normal)",
            listOf("id" to "Int", "scale" to "Float"),
            "Bool",
        ) { boolValue(components.setGravityScale(int(it[0]), float(it[1]))) }
        reg("entityFacing", "entities", "Facing: -1 left, 1 right", listOf("id" to "Int"), "Int") {
            intValue(components.facing(int(it[0])).toLong())
        }
        reg("entityGrounded", "entities", "Landed on a solid in the last physics step", listOf("id" to "Int"), "Bool") {
            boolValue(components.grounded(int(it[0])))
        }
        reg("entityAge", "entities", "Ticks since spawn (physics steps)", listOf("id" to "Int"), "Int") {
            intValue(components.ageTicks(int(it[0])))
        }
        reg(
            "entityData",
            "entities",
            "Read the script data bag (null when absent)",
            listOf("id" to "Int", "key" to "String"),
            "Any",
        ) { components.data(int(it[0]), string(it[1])) }
        reg(
            "setEntityData",
            "entities",
            "Write the script data bag",
            listOf("id" to "Int", "key" to "String", "value" to "Any"),
            "Bool",
        ) { boolValue(components.setData(int(it[0]), string(it[1]), it[2])) }
        reg(
            "hasEntityData",
            "entities",
            "True when the data bag has the key",
            listOf("id" to "Int", "key" to "String"),
            "Bool",
        ) { boolValue(components.hasData(int(it[0]), string(it[1]))) }
        reg(
            "entityDistance",
            "entities",
            "Center distance between two entities",
            listOf("a" to "Int", "b" to "Int"),
            "Float",
        ) { floatValue(components.distance(int(it[0]), int(it[1]))) }
    }

    /** Input: keys, axes, mouse. */
    private fun registerInput() {
        reg("keyDown", "input", "Key held this tick", listOf("name" to "String"), "Bool") {
            boolValue(input.keyDown(string(it[0])))
        }
        reg("keyPressed", "input", "Key went down this tick", listOf("name" to "String"), "Bool") {
            boolValue(input.keyPressed(string(it[0])))
        }
        reg("keyReleased", "input", "Key came up this tick", listOf("name" to "String"), "Bool") {
            boolValue(input.keyReleased(string(it[0])))
        }
        reg(
            "axis",
            "input",
            "Analog axis -1..1 with digital key fallback",
            listOf("name" to "String", "negativeKey" to "String", "positiveKey" to "String"),
            "Float",
        ) { args ->
            val negative = string(args[1]).ifEmpty { null }
            val positive = string(args[2]).ifEmpty { null }
            floatValue(input.axis(string(args[0]), negative, positive))
        }
        reg("mouseX", "input", "Mouse x", emptyList(), "Float") { floatValue(input.mouseX) }
        reg("mouseY", "input", "Mouse y", emptyList(), "Float") { floatValue(input.mouseY) }
        reg("mouseDown", "input", "Mouse button held (0 left, 1 right, 2 middle)", listOf("button" to "Int"), "Bool") {
            boolValue(input.mouseDown(int(it[0]).toInt()))
        }
        reg("mousePressed", "input", "Mouse button went down this tick", listOf("button" to "Int"), "Bool") {
            boolValue(input.mousePressed(int(it[0]).toInt()))
        }
    }

    /** Physics: gravity, bounds, step, overlap tests. */
    private fun registerPhysics() {
        reg(
            "setGravity",
            "physics",
            "World gravity px/s^2 (0,0 for top-down)",
            listOf("x" to "Float", "y" to "Float"),
            "Unit",
        ) { args ->
            physics.setGravity(float(args[0]), float(args[1]))
            RotValue.UnitValue
        }
        reg("gravityX", "physics", "World gravity x", emptyList(), "Float") { floatValue(physics.gravityX) }
        reg("gravityY", "physics", "World gravity y", emptyList(), "Float") { floatValue(physics.gravityY) }
        reg(
            "setPhysicsSubsteps",
            "physics",
            "Integration substeps per step (anti-tunneling)",
            listOf("count" to "Int"),
            "Unit",
        ) { args ->
            physics.setSubsteps(int(args[0]).toInt())
            RotValue.UnitValue
        }
        reg(
            "setWorldBounds",
            "physics",
            "Confine entities inside a rect",
            listOf("x" to "Float", "y" to "Float", "width" to "Float", "height" to "Float"),
            "Unit",
        ) { args ->
            physics.setBounds(float(args[0]), float(args[1]), float(args[2]), float(args[3]))
            RotValue.UnitValue
        }
        reg("clearWorldBounds", "physics", "Remove world bounds", emptyList(), "Unit") {
            physics.clearBounds()
            RotValue.UnitValue
        }
        reg(
            "physicsStep",
            "physics",
            "Integrate gravity/velocity and resolve AABB collisions; returns contact count",
            listOf("dt" to "Float"),
            "Int",
        ) { intValue(physics.step(float(it[0])).size.toLong()) }
        reg(
            "overlaps",
            "physics",
            "AABB overlap between two entities",
            listOf("a" to "Int", "b" to "Int"),
            "Bool",
        ) { boolValue(physics.overlaps(int(it[0]), int(it[1]))) }
        reg(
            "pointInEntity",
            "physics",
            "Point inside an entity AABB",
            listOf("id" to "Int", "x" to "Float", "y" to "Float"),
            "Bool",
        ) { boolValue(physics.pointInEntity(int(it[0]), float(it[1]), float(it[2]))) }
    }

    /** Physics: contacts and raycast. */
    private fun registerCollisions() {
        reg("collisionCount", "physics", "Contacts recorded by the last physics step", emptyList(), "Int") {
            intValue(physics.collisions().size.toLong())
        }
        reg(
            "collisionA",
            "physics",
            "First entity of contact i (-1 out of range)",
            listOf("index" to "Int"),
            "Int",
        ) { intValue(physics.collisions().getOrNull(int(it[0]).toInt())?.a ?: -1L) }
        reg(
            "collisionB",
            "physics",
            "Second entity of contact i (-1 out of range)",
            listOf("index" to "Int"),
            "Int",
        ) { intValue(physics.collisions().getOrNull(int(it[0]).toInt())?.b ?: -1L) }
        reg(
            "collisionBlocking",
            "physics",
            "True when contact i blocked movement (false = trigger)",
            listOf("index" to "Int"),
            "Bool",
        ) { boolValue(physics.collisions().getOrNull(int(it[0]).toInt())?.blocking ?: false) }
        reg(
            "collidedWith",
            "physics",
            "Entity touched any of a kind in the last step",
            listOf("id" to "Int", "kind" to "String"),
            "Bool",
        ) { boolValue(physics.collidedWith(int(it[0]), string(it[1]))) }
        reg(
            "contactsOf",
            "physics",
            "Ids an entity touched in the last step",
            listOf("id" to "Int"),
            "List",
        ) { idList(physics.contactsOf(int(it[0]))) }
        reg(
            "raycast",
            "physics",
            "Nearest AABB hit along a ray as {hit, entity, distance, x, y, nx, ny} (kind \"\" = all)",
            listOf(
                "x" to "Float",
                "y" to "Float",
                "dirX" to "Float",
                "dirY" to "Float",
                "maxDistance" to "Float",
                "ignoreId" to "Int",
                "kind" to "String",
            ),
            "Map",
        ) { args ->
            val kind = string(args[6])
            val hit =
                physics.raycast(
                    float(args[0]),
                    float(args[1]),
                    float(args[2]),
                    float(args[3]),
                    float(args[4]),
                    int(args[5]),
                    if (kind.isEmpty()) null else kind,
                )
            RotValue.MapValue(
                linkedMapOf(
                    "hit" to RotValue.BoolValue(hit.hit),
                    "entity" to RotValue.IntValue(hit.entityId),
                    "distance" to RotValue.FloatValue(hit.distance),
                    "x" to RotValue.FloatValue(hit.x),
                    "y" to RotValue.FloatValue(hit.y),
                    "nx" to RotValue.FloatValue(hit.normalX),
                    "ny" to RotValue.FloatValue(hit.normalY),
                ),
            )
        }
    }

    /** Render: rect/circle/line/text draw-list primitives. */
    private fun registerDrawPrimitives() {
        reg(
            "drawRect",
            "render",
            "Filled rect (top-left x/y)",
            listOf(
                "x" to "Float",
                "y" to "Float",
                "width" to "Float",
                "height" to "Float",
                "color" to "String",
                "layer" to "Int",
            ),
            "Unit",
        ) { args ->
            render.rect(
                float(args[0]),
                float(args[1]),
                float(args[2]),
                float(args[3]),
                string(args[4]),
                int(args[5]).toInt(),
            )
            RotValue.UnitValue
        }
        reg(
            "drawCircle",
            "render",
            "Filled circle (center x/y)",
            listOf("x" to "Float", "y" to "Float", "radius" to "Float", "color" to "String", "layer" to "Int"),
            "Unit",
        ) { args ->
            render.circle(float(args[0]), float(args[1]), float(args[2]), string(args[3]), int(args[4]).toInt())
            RotValue.UnitValue
        }
        reg(
            "drawLine",
            "render",
            "Line between two points",
            listOf(
                "x1" to "Float",
                "y1" to "Float",
                "x2" to "Float",
                "y2" to "Float",
                "color" to "String",
                "layer" to "Int",
            ),
            "Unit",
        ) { args ->
            render.line(
                float(args[0]),
                float(args[1]),
                float(args[2]),
                float(args[3]),
                string(args[4]),
                int(args[5]).toInt(),
            )
            RotValue.UnitValue
        }
        reg(
            "drawText",
            "render",
            "Text at a position with pixel size",
            listOf(
                "x" to "Float",
                "y" to "Float",
                "text" to "String",
                "size" to "Float",
                "color" to "String",
                "layer" to "Int",
            ),
            "Unit",
        ) { args ->
            render.text(
                float(args[0]),
                float(args[1]),
                string(args[2]),
                float(args[3]),
                string(args[4]),
                int(args[5]).toInt(),
            )
            RotValue.UnitValue
        }
    }

    /** Render/HUD: bars, sprites, entity draw, camera. */
    private fun registerHudAndCamera() {
        reg(
            "drawBar",
            "render",
            "Fraction bar: background plus fill (health/XP/boss)",
            listOf(
                "x" to "Float",
                "y" to "Float",
                "width" to "Float",
                "height" to "Float",
                "fraction" to "Float",
                "fillColor" to "String",
                "backgroundColor" to "String",
                "layer" to "Int",
            ),
            "Unit",
        ) { args ->
            render.bar(
                float(args[0]),
                float(args[1]),
                float(args[2]),
                float(args[3]),
                float(args[4]),
                string(args[5]),
                string(args[6]),
                int(args[7]).toInt(),
            )
            RotValue.UnitValue
        }
        reg(
            "drawSprite",
            "render",
            "Sprite by atlas key (top-left x/y, flipX mirrors)",
            listOf(
                "name" to "String",
                "x" to "Float",
                "y" to "Float",
                "width" to "Float",
                "height" to "Float",
                "flipX" to "Bool",
                "layer" to "Int",
            ),
            "Unit",
        ) { args ->
            render.sprite(
                string(args[0]),
                float(args[1]),
                float(args[2]),
                float(args[3]),
                float(args[4]),
                bool(args[5]),
                int(args[6]).toInt(),
            )
            RotValue.UnitValue
        }
        reg(
            "drawEntities",
            "render",
            "Draw every entity as its sprite (or kind rect)",
            listOf("layer" to "Int"),
            "Unit",
        ) { args ->
            render.drawEntities(entities.all(), int(args[0]).toInt())
            RotValue.UnitValue
        }
        reg("drawCount", "render", "Draw commands emitted this tick", emptyList(), "Int") {
            intValue(render.commandCount().toLong())
        }
        reg("clearDraw", "render", "Clear this tick's draw list", emptyList(), "Unit") {
            render.clear()
            RotValue.UnitValue
        }
        reg(
            "cameraSet",
            "render",
            "Set camera center and zoom",
            listOf("x" to "Float", "y" to "Float", "zoom" to "Float"),
            "Unit",
        ) { args ->
            render.setCamera(float(args[0]), float(args[1]), float(args[2]))
            RotValue.UnitValue
        }
        reg(
            "cameraFollow",
            "render",
            "Ease the camera toward a point by a 0..1 fraction",
            listOf("x" to "Float", "y" to "Float", "fraction" to "Float"),
            "Unit",
        ) { args ->
            render.followCamera(float(args[0]), float(args[1]), float(args[2]))
            RotValue.UnitValue
        }
        reg("cameraX", "render", "Camera center x", emptyList(), "Float") { floatValue(render.camera.x) }
        reg("cameraY", "render", "Camera center y", emptyList(), "Float") { floatValue(render.camera.y) }
        reg("cameraZoom", "render", "Camera zoom", emptyList(), "Float") { floatValue(render.camera.zoom) }
        reg(
            "screenShake",
            "render",
            "Add screen shake in pixels (decays per tick)",
            listOf("magnitude" to "Float"),
            "Unit",
        ) { args ->
            render.shake(float(args[0]))
            RotValue.UnitValue
        }
    }

    /** Audio events and music state. */
    private fun registerAudio() {
        reg(
            "playSound",
            "audio",
            "One-shot sound by name with volume and pitch",
            listOf("name" to "String", "volume" to "Float", "pitch" to "Float"),
            "Unit",
        ) { args ->
            audio.playSound(string(args[0]), float(args[1]), float(args[2]), clock.tick)
            RotValue.UnitValue
        }
        reg(
            "playMusic",
            "audio",
            "Start/switch the music track (same track is a no-op)",
            listOf("name" to "String", "volume" to "Float"),
            "Bool",
        ) { boolValue(audio.playMusic(string(it[0]), float(it[1]), clock.tick)) }
        reg("stopMusic", "audio", "Stop the music track", emptyList(), "Bool") {
            boolValue(audio.stopMusic(clock.tick))
        }
        reg("musicName", "audio", "Current music track (\"\" = none)", emptyList(), "String") {
            stringValue(audio.currentMusic)
        }
        reg(
            "setMasterVolume",
            "audio",
            "Master volume multiplier 0..1",
            listOf("volume" to "Float"),
            "Unit",
        ) { args ->
            audio.setMasterVolume(float(args[0]))
            RotValue.UnitValue
        }
        reg(
            "soundPlayCount",
            "audio",
            "Times a sound/music name was requested this run",
            listOf("name" to "String"),
            "Int",
        ) { intValue(audio.playCount(string(it[0]))) }
    }

    /** Scenes and persistent state. */
    private fun registerScenes() {
        reg("sceneName", "scenes", "Current scene name", emptyList(), "String") { stringValue(scenes.current) }
        reg("scenePrevious", "scenes", "Previous scene name", emptyList(), "String") {
            stringValue(scenes.previous)
        }
        reg(
            "sceneGo",
            "scenes",
            "Switch scene; false when already there",
            listOf("name" to "String"),
            "Bool",
        ) { boolValue(scenes.go(string(it[0]))) }
        reg(
            "scenePush",
            "scenes",
            "Push an overlay scene (pause menu) over the current one",
            listOf("name" to "String"),
            "Unit",
        ) { args ->
            scenes.push(string(args[0]))
            RotValue.UnitValue
        }
        reg("scenePop", "scenes", "Pop back to the scene below; returns its name", emptyList(), "String") {
            stringValue(scenes.pop())
        }
        reg("sceneAge", "scenes", "Ticks in the current scene", emptyList(), "Int") {
            intValue(scenes.ageTicks)
        }
        reg(
            "persistSet",
            "scenes",
            "Store a value that survives scene changes and hot reload",
            listOf("key" to "String", "value" to "Any"),
            "Unit",
        ) { args ->
            scenes.persistSet(string(args[0]), args[1])
            RotValue.UnitValue
        }
        reg(
            "persistGet",
            "scenes",
            "Read persistent state with a fallback",
            listOf("key" to "String", "fallback" to "Any"),
            "Any",
        ) { scenes.persistGet(string(it[0]), it[1]) }
        reg("persistHas", "scenes", "True when persistent state has the key", listOf("key" to "String"), "Bool") {
            boolValue(scenes.persistHas(string(it[0])))
        }
    }

    /** Versioned save game. */
    private fun registerSave() {
        reg(
            "saveSetVersion",
            "save",
            "Declare the save schema version the game writes",
            listOf("version" to "Int"),
            "Unit",
        ) { args ->
            save.setVersion(int(args[0]).toInt())
            RotValue.UnitValue
        }
        reg("saveVersion", "save", "Declared save schema version", emptyList(), "Int") {
            intValue(save.version.toLong())
        }
        reg(
            "saveSet",
            "save",
            "Store a value in the save game",
            listOf("key" to "String", "value" to "Any"),
            "Unit",
        ) { args ->
            save.set(string(args[0]), args[1])
            RotValue.UnitValue
        }
        reg(
            "saveGet",
            "save",
            "Read the save game with a fallback",
            listOf("key" to "String", "fallback" to "Any"),
            "Any",
        ) { save.get(string(it[0]), it[1]) }
        reg("saveHas", "save", "True when the save game has the key", listOf("key" to "String"), "Bool") {
            boolValue(save.has(string(it[0])))
        }
        reg("saveRemove", "save", "Remove a save key", listOf("key" to "String"), "Bool") {
            boolValue(save.remove(string(it[0])))
        }
        reg("saveClear", "save", "Clear the save game", emptyList(), "Unit") {
            save.clear()
            RotValue.UnitValue
        }
        reg("saveExport", "save", "Canonical versioned save text (JSON)", emptyList(), "String") {
            stringValue(save.export())
        }
        reg(
            "saveImport",
            "save",
            "Import save text; false on malformed/newer-schema data",
            listOf("text" to "String"),
            "Bool",
        ) { boolValue(save.import(string(it[0]))) }
    }

    /** Time and timers. */
    private fun registerTime() {
        reg("tickCount", "time", "Ticks since start", emptyList(), "Int") { intValue(clock.tick) }
        reg("timeSeconds", "time", "Game time in seconds (tick-driven, never wall clock)", emptyList(), "Float") {
            floatValue(clock.timeSeconds)
        }
        reg("deltaTime", "time", "Dt of the current tick", emptyList(), "Float") {
            floatValue(clock.deltaTime)
        }
        reg(
            "timerSet",
            "time",
            "Set a named countdown (repeat keeps phase)",
            listOf("name" to "String", "seconds" to "Float", "repeat" to "Bool"),
            "Unit",
        ) { args ->
            clock.setTimer(string(args[0]), float(args[1]), bool(args[2]))
            RotValue.UnitValue
        }
        reg("timerFired", "time", "True only on the tick the timer fired", listOf("name" to "String"), "Bool") {
            boolValue(clock.fired(string(it[0])))
        }
        reg(
            "timerRemaining",
            "time",
            "Seconds until the timer fires (-1 = no such timer)",
            listOf("name" to "String"),
            "Float",
        ) { floatValue(clock.remaining(string(it[0]))) }
        reg(
            "timerProgress",
            "time",
            "Timer progress 0..1",
            listOf("name" to "String"),
            "Float",
        ) { floatValue(clock.progress(string(it[0]))) }
        reg("timerActive", "time", "Timer exists and has not finished", listOf("name" to "String"), "Bool") {
            boolValue(clock.active(string(it[0])))
        }
        reg("timerCancel", "time", "Cancel a timer", listOf("name" to "String"), "Bool") {
            boolValue(clock.cancel(string(it[0])))
        }
    }

    /** Seeded RNG streams. */
    private fun registerRandom() {
        reg(
            "rngSeed",
            "random",
            "Reseed all RNG streams",
            listOf("seed" to "Int"),
            "Unit",
        ) { args ->
            rng.seed(int(args[0]))
            RotValue.UnitValue
        }
        reg(
            "rngFloat",
            "random",
            "Uniform float [0,1) from a named stream (\"main\" default stream)",
            listOf("stream" to "String"),
            "Float",
        ) { floatValue(rng.nextFloat(string(it[0]).ifEmpty { GameRng.MAIN_STREAM })) }
        reg(
            "rngInt",
            "random",
            "Uniform int [0, bound) from a named stream",
            listOf("bound" to "Int", "stream" to "String"),
            "Int",
        ) {
            intValue(
                rng.nextInt(int(it[0]).toInt(), string(it[1]).ifEmpty { GameRng.MAIN_STREAM }).toLong(),
            )
        }
        reg(
            "rngRange",
            "random",
            "Uniform float [low, high) from a named stream",
            listOf("low" to "Float", "high" to "Float", "stream" to "String"),
            "Float",
        ) {
            floatValue(
                rng.nextRange(
                    float(it[0]),
                    float(it[1]),
                    string(it[2]).ifEmpty { GameRng.MAIN_STREAM },
                ),
            )
        }
        reg(
            "rngChance",
            "random",
            "True with the given probability, from a named stream",
            listOf("probability" to "Float", "stream" to "String"),
            "Bool",
        ) {
            boolValue(
                rng.chance(float(it[0]), string(it[1]).ifEmpty { GameRng.MAIN_STREAM }),
            )
        }
        reg(
            "rngPick",
            "random",
            "Pick an element of a list from a named stream (null when empty)",
            listOf("values" to "List", "stream" to "String"),
            "Any",
        ) { args ->
            val values = (args[0] as RotValue.ListValue).values
            rng.pick(values, string(args[1]).ifEmpty { GameRng.MAIN_STREAM }) ?: RotValue.NullValue
        }
    }

    /** Named events. */
    private fun registerEvents() {
        reg(
            "emitEvent",
            "events",
            "Emit a named gameplay event with a payload",
            listOf("name" to "String", "value" to "Any"),
            "Unit",
        ) { args ->
            events.emit(string(args[0]), args[1], clock.tick)
            RotValue.UnitValue
        }
        reg("eventCount", "events", "Queued events not yet drained/cleared", emptyList(), "Int") {
            intValue(events.count().toLong())
        }
        reg(
            "eventName",
            "events",
            "Name of queued event i (\"\" out of range)",
            listOf("index" to "Int"),
            "String",
        ) { stringValue(events.pending().getOrNull(int(it[0]).toInt())?.name ?: "") }
        reg(
            "eventValue",
            "events",
            "Payload of queued event i (null out of range)",
            listOf("index" to "Int"),
            "Any",
        ) { events.pending().getOrNull(int(it[0]).toInt())?.value ?: RotValue.NullValue }
        reg("clearEvents", "events", "Drop all queued events", emptyList(), "Unit") {
            events.clear()
            RotValue.UnitValue
        }
    }
}
