package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Deterministic 2D particles: structure-of-arrays pool, seeded RNG stream,
 * curve-driven color/size/rotation over life, forces (gravity, drag,
 * turbulence, attractors), tile collision callback and trail ribbons.
 * Same seed + same dt sequence = same particle state, bit for bit, which
 * keeps replays and golden tests honest.
 */

/** SplitMix64 stream; the only randomness particles are allowed to use. */
public class ParticleRng(
    seed: Long,
) {
    private var state: Long = seed

    public fun nextLong(): Long {
        state += -7046029254386353131L
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    /** Uniform float in [0, 1). */
    public fun nextFloat(): Float = ((nextLong() ushr 40).toFloat() / (1 shl 24).toFloat()).coerceIn(0f, 0.9999999f)

    public fun range(
        min: Float,
        max: Float,
    ): Float = min + nextFloat() * (max - min)

    public fun range(value: FloatRange): Float = range(value.min, value.max)

    public fun angle(): Float = nextFloat() * 6.2831855f

    public fun sign(): Float = if (nextFloat() < 0.5f) -1f else 1f
}

/** Inclusive float range with a constant shorthand. */
public data class FloatRange(
    public val min: Float,
    public val max: Float,
) {
    init {
        require(min <= max) { "FloatRange min must be <= max" }
    }

    public val midpoint: Float get() = (min + max) * 0.5f

    public companion object {
        public fun constant(value: Float): FloatRange = FloatRange(value, value)
    }
}

/** Piecewise-linear curve over normalized particle life [0, 1]. */
public class LifeCurve(
    points: List<Pair<Float, Float>>,
) {
    private val sorted: List<Pair<Float, Float>> = points.sortedBy { it.first }

    init {
        require(sorted.isNotEmpty()) { "curve needs at least one point" }
        require(sorted.all { it.first in 0f..1f }) { "curve times must be in [0, 1]" }
    }

    public fun evaluate(t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        if (clamped <= sorted.first().first) return sorted.first().second
        if (clamped >= sorted.last().first) return sorted.last().second
        for (i in 1 until sorted.size) {
            val (t1, v1) = sorted[i]
            if (clamped <= t1) {
                val (t0, v0) = sorted[i - 1]
                val f = if (t1 == t0) 0f else (clamped - t0) / (t1 - t0)
                return v0 + (v1 - v0) * f
            }
        }
        return sorted.last().second
    }

    public companion object {
        public val CONSTANT_ONE: LifeCurve = LifeCurve(listOf(0f to 1f))
        public val FADE_OUT: LifeCurve = LifeCurve(listOf(0f to 1f, 1f to 0f))
        public val FADE_IN_OUT: LifeCurve =
            LifeCurve(listOf(0f to 0f, 0.2f to 1f, 0.8f to 1f, 1f to 0f))
        public val SHRINK: LifeCurve = LifeCurve(listOf(0f to 1f, 1f to 0f))
        public val GROW: LifeCurve = LifeCurve(listOf(0f to 0.2f, 1f to 1f))
    }
}

/** Color gradient over normalized life. */
public class ColorGradient(
    stops: List<Pair<Float, Color>>,
) {
    private val sorted: List<Pair<Float, Color>> = stops.sortedBy { it.first }

    init {
        require(sorted.isNotEmpty()) { "gradient needs at least one stop" }
    }

    public fun evaluate(t: Float): Color {
        val clamped = t.coerceIn(0f, 1f)
        if (clamped <= sorted.first().first) return sorted.first().second
        if (clamped >= sorted.last().first) return sorted.last().second
        for (i in 1 until sorted.size) {
            val (t1, c1) = sorted[i]
            if (clamped <= t1) {
                val (t0, c0) = sorted[i - 1]
                val f = if (t1 == t0) 0f else (clamped - t0) / (t1 - t0)
                return c0.lerp(c1, f)
            }
        }
        return sorted.last().second
    }

    public companion object {
        public fun constant(color: Color): ColorGradient = ColorGradient(listOf(0f to color))

        public val FIRE: ColorGradient =
            ColorGradient(
                listOf(
                    0f to Color(1f, 0.95f, 0.7f, 1f),
                    0.35f to Color(1f, 0.55f, 0.15f, 1f),
                    0.75f to Color(0.65f, 0.12f, 0.05f, 0.8f),
                    1f to Color(0.15f, 0.1f, 0.1f, 0f),
                ),
            )
        public val SMOKE: ColorGradient =
            ColorGradient(
                listOf(
                    0f to Color(0.25f, 0.25f, 0.28f, 0.55f),
                    1f to Color(0.6f, 0.6f, 0.65f, 0f),
                ),
            )
    }
}

public enum class EmitterShape { POINT, CIRCLE, RECT, LINE, RING }

/** Full emitter configuration; immutable, shareable between systems. */
public data class EmitterConfig(
    public val region: SpriteRegion,
    public val rate: Float = 60f,
    public val burstCount: Int = 0,
    public val lifetime: FloatRange = FloatRange(0.5f, 1.5f),
    public val speed: FloatRange = FloatRange(40f, 120f),
    public val direction: Float = -1.5707964f,
    public val spread: Float = 0.5f,
    public val size: FloatRange = FloatRange(4f, 10f),
    public val gravity: Vec2 = Vec2(0f, 300f),
    public val drag: Float = 0f,
    public val turbulence: Float = 0f,
    public val turbulenceScale: Float = 0.02f,
    public val angularVelocity: FloatRange = FloatRange(-2f, 2f),
    public val shape: EmitterShape = EmitterShape.POINT,
    public val shapeSize: Vec2 = Vec2(16f, 16f),
    public val colorOverLife: ColorGradient = ColorGradient.constant(Color.WHITE),
    public val sizeOverLife: LifeCurve = LifeCurve.CONSTANT_ONE,
    public val alphaOverLife: LifeCurve = LifeCurve.FADE_OUT,
    public val blend: BlendMode = BlendMode.ADDITIVE,
    public val layer: Int = 10,
    public val collideWithTiles: Boolean = false,
    public val bounce: Float = 0.4f,
    public val maxParticles: Int = 4096,
) {
    init {
        require(rate >= 0f) { "rate must be >= 0" }
        require(maxParticles > 0) { "maxParticles must be positive" }
        require(bounce in 0f..1f) { "bounce must be in [0, 1]" }
    }
}

/** Point attractor/repulsor applied to every particle each step. */
public data class ParticleAttractor(
    public val position: Vec2,
    public val strength: Float,
    public val radius: Float,
) {
    init {
        require(radius > 0f) { "attractor radius must be positive" }
    }
}

/**
 * One particle system. Storage is SoA float arrays sized [maxParticles];
 * dead particles swap-remove. Emission accumulates fractional particles so
 * low rates still emit at the right average.
 */
public class ParticleSystem2d(
    public val config: EmitterConfig,
    seed: Long = 1L,
    public var position: Vec2 = Vec2.ZERO,
) {
    private val rng: ParticleRng = ParticleRng(seed)
    private val capacity: Int = config.maxParticles
    private val posX = FloatArray(capacity)
    private val posY = FloatArray(capacity)
    private val velX = FloatArray(capacity)
    private val velY = FloatArray(capacity)
    private val age = FloatArray(capacity)
    private val life = FloatArray(capacity)
    private val baseSize = FloatArray(capacity)
    private val rotation = FloatArray(capacity)
    private val angularVel = FloatArray(capacity)
    private val seedPerParticle = FloatArray(capacity)

    public var aliveCount: Int = 0
        private set
    public var emitting: Boolean = true
    public var time: Float = 0f
        private set

    private var emissionAccumulator: Float = 0f
    private var burstDone: Boolean = false

    public val attractors: MutableList<ParticleAttractor> = mutableListOf()

    /** Optional solid test for tile collision: true = point is inside solid. */
    public var solidTest: ((Vec2) -> Boolean)? = null

    public fun burst(count: Int) {
        repeat(count) { spawnOne() }
    }

    public fun reset() {
        aliveCount = 0
        time = 0f
        emissionAccumulator = 0f
        burstDone = false
    }

    public fun update(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        time += dt
        // Step first: particles spawned this frame start at age 0 and are
        // not aged by the dt that created them.
        stepParticles(dt)
        if (!burstDone && config.burstCount > 0) {
            burst(config.burstCount)
            burstDone = true
        }
        if (emitting && config.rate > 0f) {
            emissionAccumulator += config.rate * dt
            val toSpawn = emissionAccumulator.toInt()
            emissionAccumulator -= toSpawn
            repeat(toSpawn) { spawnOne() }
        }
    }

    private fun spawnOne() {
        if (aliveCount >= capacity) return
        val i = aliveCount++
        val offset = shapeOffset()
        posX[i] = position.x + offset.x
        posY[i] = position.y + offset.y
        val angle = config.direction + rng.range(-config.spread, config.spread) * 0.5f
        val speed = rng.range(config.speed)
        velX[i] = cos(angle) * speed
        velY[i] = sin(angle) * speed
        age[i] = 0f
        life[i] = rng.range(config.lifetime)
        baseSize[i] = rng.range(config.size)
        rotation[i] = rng.angle()
        angularVel[i] = rng.range(config.angularVelocity)
        seedPerParticle[i] = rng.nextFloat() * 1000f
    }

    private fun shapeOffset(): Vec2 =
        when (config.shape) {
            EmitterShape.POINT -> Vec2.ZERO
            EmitterShape.CIRCLE -> {
                val angle = rng.angle()
                val radius = sqrt(rng.nextFloat()) * config.shapeSize.x
                Vec2(cos(angle) * radius, sin(angle) * radius)
            }
            EmitterShape.RING -> {
                val angle = rng.angle()
                Vec2(cos(angle) * config.shapeSize.x, sin(angle) * config.shapeSize.x)
            }
            EmitterShape.RECT ->
                Vec2(
                    rng.range(-config.shapeSize.x, config.shapeSize.x),
                    rng.range(-config.shapeSize.y, config.shapeSize.y),
                )
            EmitterShape.LINE ->
                Vec2(rng.range(-config.shapeSize.x, config.shapeSize.x), 0f)
        }

    private fun stepParticles(dt: Float) {
        var i = 0
        while (i < aliveCount) {
            age[i] += dt
            if (age[i] >= life[i]) {
                swapRemove(i)
                continue
            }
            integrate(i, dt)
            i++
        }
    }

    private fun integrate(
        i: Int,
        dt: Float,
    ) {
        var vx = velX[i] + config.gravity.x * dt
        var vy = velY[i] + config.gravity.y * dt
        if (config.drag > 0f) {
            val factor = maxOf(0f, 1f - config.drag * dt)
            vx *= factor
            vy *= factor
        }
        if (config.turbulence > 0f) {
            val s = seedPerParticle[i]
            val nx = sin(posY[i] * config.turbulenceScale + time * 2.1f + s)
            val ny = cos(posX[i] * config.turbulenceScale - time * 1.7f + s * 1.3f)
            vx += nx * config.turbulence * dt
            vy += ny * config.turbulence * dt
        }
        for (attractor in attractors) {
            val dx = attractor.position.x - posX[i]
            val dy = attractor.position.y - posY[i]
            val distSq = dx * dx + dy * dy
            if (distSq > 0.01f && distSq < attractor.radius * attractor.radius) {
                val dist = sqrt(distSq)
                val force = attractor.strength * (1f - dist / attractor.radius) * dt
                vx += dx / dist * force
                vy += dy / dist * force
            }
        }
        var nextX = posX[i] + vx * dt
        var nextY = posY[i] + vy * dt
        val test = solidTest
        if (config.collideWithTiles && test != null) {
            if (test(Vec2(nextX, posY[i]))) {
                vx = -vx * config.bounce
                nextX = posX[i]
            }
            if (test(Vec2(nextX, nextY))) {
                vy = -vy * config.bounce
                nextY = posY[i]
            }
        }
        velX[i] = vx
        velY[i] = vy
        posX[i] = nextX
        posY[i] = nextY
        rotation[i] += angularVel[i] * dt
    }

    private fun swapRemove(index: Int) {
        val last = --aliveCount
        if (index != last) {
            posX[index] = posX[last]
            posY[index] = posY[last]
            velX[index] = velX[last]
            velY[index] = velY[last]
            age[index] = age[last]
            life[index] = life[last]
            baseSize[index] = baseSize[last]
            rotation[index] = rotation[last]
            angularVel[index] = angularVel[last]
            seedPerParticle[index] = seedPerParticle[last]
        }
    }

    /** Snapshot of one particle for tests/tools. */
    public fun particleAt(index: Int): ParticleSnapshot {
        require(index in 0 until aliveCount) { "particle index out of range" }
        return ParticleSnapshot(
            Vec2(posX[index], posY[index]),
            Vec2(velX[index], velY[index]),
            age[index],
            life[index],
            baseSize[index],
            rotation[index],
        )
    }

    public fun emitDraws(builder: SpriteBatchBuilder): Int {
        for (i in 0 until aliveCount) {
            val t = if (life[i] == 0f) 1f else age[i] / life[i]
            val color = config.colorOverLife.evaluate(t)
            val alpha = color.a * config.alphaOverLife.evaluate(t)
            val size = baseSize[i] * config.sizeOverLife.evaluate(t)
            if (size <= 0f || alpha <= 0f) continue
            builder.draw(
                SpriteDraw(
                    region = config.region,
                    position = Vec2(posX[i], posY[i]),
                    size = Vec2(size, size),
                    rotation = rotation[i],
                    tint = Color(color.r, color.g, color.b, alpha),
                    layer = config.layer,
                    blend = config.blend,
                ),
            )
        }
        return aliveCount
    }

    /** Deterministic state hash: positions, velocities, ages of the living. */
    public fun hashHex(): String {
        var hash = -3750763034362895579L

        fun mix(value: Float) {
            var v = value.toRawBits().toLong()
            repeat(4) {
                hash = hash xor (v and 0xFF)
                hash *= 1099511628211L
                v = v ushr 8
            }
        }
        mix(aliveCount.toFloat())
        for (i in 0 until aliveCount) {
            mix(posX[i])
            mix(posY[i])
            mix(velX[i])
            mix(velY[i])
            mix(age[i])
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }
}

public data class ParticleSnapshot(
    public val position: Vec2,
    public val velocity: Vec2,
    public val age: Float,
    public val lifetime: Float,
    public val size: Float,
    public val rotation: Float,
) {
    public val lifeFraction: Float get() = if (lifetime == 0f) 1f else age / lifetime
}

/**
 * Ribbon trail following a moving point (sword arcs, comets). Points age
 * out after [lifetime]; the strip triangulates with width tapering to tail.
 */
public class Trail2d(
    public val lifetime: Float = 0.4f,
    public val width: Float = 12f,
    public val minDistance: Float = 4f,
    public val color: Color = Color.WHITE,
) {
    init {
        require(lifetime > 0f && width > 0f) { "trail lifetime/width must be positive" }
    }

    private class Point(
        val position: Vec2,
        var age: Float,
    )

    private val points: MutableList<Point> = mutableListOf()

    public val pointCount: Int get() = points.size

    public fun addPoint(position: Vec2) {
        val last = points.lastOrNull()
        if (last == null || last.position.distanceTo(position) >= minDistance) {
            points.add(Point(position, 0f))
        } else {
            points[points.lastIndex] = Point(position, 0f)
        }
    }

    public fun update(dt: Float) {
        val iterator = points.iterator()
        while (iterator.hasNext()) {
            val point = iterator.next()
            point.age += dt
            if (point.age >= lifetime) iterator.remove()
        }
    }

    public fun clear() {
        points.clear()
    }

    /** Triangle-strip vertices (position + alpha) head-to-tail. */
    public fun stripVertices(): List<Pair<Vec2, Float>> {
        if (points.size < 2) return emptyList()
        val result = mutableListOf<Pair<Vec2, Float>>()
        for (i in points.indices) {
            val current = points[i]
            val next = points[minOf(i + 1, points.lastIndex)]
            val prev = points[maxOf(i - 1, 0)]
            val tangent = (next.position - prev.position)
            val length = tangent.length()
            val normal =
                if (length == 0f) {
                    Vec2(0f, 1f)
                } else {
                    Vec2(-tangent.y / length, tangent.x / length)
                }
            val fade = 1f - (current.age / lifetime).coerceIn(0f, 1f)
            val halfWidth = width * 0.5f * fade
            result.add(current.position + normal * halfWidth to fade)
            result.add(current.position - normal * halfWidth to fade)
        }
        return result
    }
}

/** Preset emitter factories for common game effects. */
public object ParticlePresets {
    public fun explosion(region: SpriteRegion): EmitterConfig =
        EmitterConfig(
            region = region,
            rate = 0f,
            burstCount = 120,
            lifetime = FloatRange(0.3f, 0.9f),
            speed = FloatRange(60f, 420f),
            direction = 0f,
            spread = 6.2831855f,
            size = FloatRange(6f, 18f),
            gravity = Vec2(0f, 500f),
            drag = 2.2f,
            colorOverLife = ColorGradient.FIRE,
            sizeOverLife = LifeCurve.SHRINK,
            blend = BlendMode.ADDITIVE,
        )

    public fun smoke(region: SpriteRegion): EmitterConfig =
        EmitterConfig(
            region = region,
            rate = 24f,
            lifetime = FloatRange(1.2f, 2.6f),
            speed = FloatRange(12f, 36f),
            direction = -1.5707964f,
            spread = 0.7f,
            size = FloatRange(18f, 42f),
            gravity = Vec2(0f, -26f),
            turbulence = 30f,
            colorOverLife = ColorGradient.SMOKE,
            sizeOverLife = LifeCurve.GROW,
            blend = BlendMode.ALPHA,
        )

    public fun sparks(region: SpriteRegion): EmitterConfig =
        EmitterConfig(
            region = region,
            rate = 0f,
            burstCount = 40,
            lifetime = FloatRange(0.2f, 0.7f),
            speed = FloatRange(180f, 560f),
            spread = 1.2f,
            size = FloatRange(2f, 4f),
            gravity = Vec2(0f, 900f),
            collideWithTiles = true,
            bounce = 0.55f,
            blend = BlendMode.ADDITIVE,
        )

    public fun rain(region: SpriteRegion): EmitterConfig =
        EmitterConfig(
            region = region,
            rate = 320f,
            lifetime = FloatRange(0.7f, 1.0f),
            speed = FloatRange(620f, 760f),
            direction = 1.5707964f,
            spread = 0.06f,
            size = FloatRange(2f, 3f),
            gravity = Vec2.ZERO,
            shape = EmitterShape.LINE,
            shapeSize = Vec2(640f, 0f),
            blend = BlendMode.ALPHA,
            maxParticles = 2048,
        )

    public fun magicDust(region: SpriteRegion): EmitterConfig =
        EmitterConfig(
            region = region,
            rate = 40f,
            lifetime = FloatRange(0.8f, 2.0f),
            speed = FloatRange(6f, 30f),
            spread = 6.2831855f,
            size = FloatRange(3f, 7f),
            gravity = Vec2(0f, -18f),
            turbulence = 46f,
            alphaOverLife = LifeCurve.FADE_IN_OUT,
            blend = BlendMode.ADDITIVE,
        )
}
