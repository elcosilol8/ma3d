package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Ambisonics: first- and second-order (FOA/HOA2) encode, rotate and decode
// in ACN channel order with SN3D normalisation (the AmbiX convention).
//
// SpatialMixer/HrtfRenderer place individual sources; ambisonics is the
// scene format between them: record or bake a whole soundscape (reverb
// tails, crowds, weather) into 4 or 9 channels, rotate it with the
// listener for free, then decode to whatever layout the device has —
// stereo, quad, 5.1 or binaural via virtual speakers feeding the HRTF.
//
// Convention: x = front, y = left, z = up (ambisonics standard). Ma3d's
// world is right-handed Y-up with -Z forward; [Ambisonics.directionFromWorld]
// converts. All transforms are pure and deterministic; rotation matrices
// are exposed as data so the future Rust DSP core can match them exactly.

/** Ambisonic order; channels = (order+1)^2. */
public enum class AmbisonicOrder(
    public val order: Int,
) {
    FIRST(1),
    SECOND(2),
    ;

    public val channels: Int get() = (order + 1) * (order + 1)
}

/** A block of ambisonic audio: [channels] planar sample arrays. */
public class AmbisonicBuffer(
    public val order: AmbisonicOrder,
    public val channels: Array<FloatArray>,
) {
    init {
        require(channels.size == order.channels) { "channel count does not match order" }
        require(channels.all { it.size == channels[0].size }) { "channels must share length" }
    }

    public val frames: Int get() = if (channels.isEmpty()) 0 else channels[0].size

    public fun energy(): Double =
        channels.sumOf { channel ->
            channel.sumOf { (it * it).toDouble() }
        }

    public fun copy(): AmbisonicBuffer = AmbisonicBuffer(order, Array(channels.size) { channels[it].copyOf() })

    public companion object {
        public fun silent(
            order: AmbisonicOrder,
            frames: Int,
        ): AmbisonicBuffer = AmbisonicBuffer(order, Array(order.channels) { FloatArray(frames) })
    }
}

public object Ambisonics {
    /**
     * Spherical harmonics (real, SN3D) for a unit direction in ambisonics
     * coordinates, ACN order: [W, Y, Z, X] for FOA, then
     * [V, T, R, S, U] for second order.
     */
    public fun harmonics(
        order: AmbisonicOrder,
        direction: Vec3,
    ): DoubleArray {
        val len = direction.length()
        require(len > 0f) { "direction must be non-zero" }
        val x = (direction.x / len).toDouble()
        val y = (direction.y / len).toDouble()
        val z = (direction.z / len).toDouble()
        val result = DoubleArray(order.channels)
        result[0] = 1.0 // W
        result[1] = y // Y
        result[2] = z // Z
        result[3] = x // X
        if (order == AmbisonicOrder.SECOND) {
            val sqrt3 = sqrt(3.0)
            result[4] = sqrt3 * x * y // V
            result[5] = sqrt3 * y * z // T
            result[6] = 0.5 * (3.0 * z * z - 1.0) // R
            result[7] = sqrt3 * x * z // S
            result[8] = 0.5 * sqrt3 * (x * x - y * y) // U
        }
        return result
    }

    /**
     * Converts a Ma3d world direction (Y up, -Z forward, +X right) to
     * ambisonics coordinates (X front, Y left, Z up).
     */
    public fun directionFromWorld(world: Vec3): Vec3 = Vec3(-world.z, -world.x, world.y)

    public fun directionToWorld(ambisonic: Vec3): Vec3 = Vec3(-ambisonic.y, ambisonic.z, -ambisonic.x)

    /**
     * Encodes a mono source at [direction] (ambisonics coords) with
     * [gain] into [buffer], accumulating. [maxRe] applies max-rE weighting
     * for sharper localisation on decode (order-dependent gains).
     */
    public fun encode(
        buffer: AmbisonicBuffer,
        source: FloatArray,
        direction: Vec3,
        gain: Float = 1f,
        maxRe: Boolean = false,
    ) {
        require(source.size <= buffer.frames) { "source longer than buffer" }
        val weights = harmonics(buffer.order, direction)
        if (maxRe) {
            val re = maxReWeights(buffer.order)
            for (channel in weights.indices) {
                weights[channel] *= re[channel]
            }
        }
        for (channel in buffer.channels.indices) {
            val coefficient = (weights[channel] * gain).toFloat()
            if (coefficient == 0f) continue
            val target = buffer.channels[channel]
            for (i in source.indices) {
                target[i] += source[i] * coefficient
            }
        }
    }

    /** max-rE per-channel weights (ACN order) for each order. */
    public fun maxReWeights(order: AmbisonicOrder): DoubleArray =
        when (order) {
            // cos(pi/(2N+2)) family values used by common decoders.
            AmbisonicOrder.FIRST -> doubleArrayOf(1.0, 0.5773502691896258, 0.5773502691896258, 0.5773502691896258)
            AmbisonicOrder.SECOND ->
                doubleArrayOf(
                    1.0,
                    0.7745966692414834,
                    0.7745966692414834,
                    0.7745966692414834,
                    0.4,
                    0.4,
                    0.4,
                    0.4,
                    0.4,
                )
        }

    /**
     * Rotation matrix (row-major, channels x channels) for yaw/pitch/roll
     * in radians, ambisonics axes: yaw about Z (counter-clockwise from
     * above), pitch about Y, roll about X. Applied as R = Rz * Ry * Rx.
     * First-order block is the plain 3x3 rotation in (Y,Z,X) order;
     * second-order block uses the real spherical-harmonic rotation.
     */
    public fun rotationMatrix(
        order: AmbisonicOrder,
        yaw: Double,
        pitch: Double,
        roll: Double,
    ): Array<DoubleArray> {
        val size = order.channels
        val matrix = Array(size) { DoubleArray(size) }
        matrix[0][0] = 1.0
        // 3x3 rotation in ambisonics (x,y,z) coordinates.
        val cy = cos(yaw)
        val sy = sin(yaw)
        val cp = cos(pitch)
        val sp = sin(pitch)
        val cr = cos(roll)
        val sr = sin(roll)
        // R = Rz(yaw) * Ry(pitch) * Rx(roll), rows/cols in (x,y,z).
        val r =
            arrayOf(
                doubleArrayOf(cy * cp, cy * sp * sr - sy * cr, cy * sp * cr + sy * sr),
                doubleArrayOf(sy * cp, sy * sp * sr + cy * cr, sy * sp * cr - cy * sr),
                doubleArrayOf(-sp, cp * sr, cp * cr),
            )
        // ACN first order is (Y,Z,X): permute.
        val perm = intArrayOf(1, 2, 0) // acn index-1 -> xyz index
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                matrix[1 + row][1 + col] = r[perm[row]][perm[col]]
            }
        }
        if (order == AmbisonicOrder.SECOND) {
            fillSecondOrderRotation(matrix, r)
        }
        return matrix
    }

    /**
     * Second-order block via the tensor method: the 5 second-order
     * harmonics span symmetric traceless 3x3 matrices; rotating the tensor
     * T -> R T R^T and re-projecting gives the exact 5x5 block.
     */
    private fun fillSecondOrderRotation(
        matrix: Array<DoubleArray>,
        r: Array<DoubleArray>,
    ) {
        // Basis tensors for (V,T,R,S,U) as functions of direction d:
        // V=√3 xy, T=√3 yz, R=(3z²-1)/2, S=√3 xz, U=√3(x²-y²)/2.
        // Represent each as quadratic form d^T Q d with symmetric Q.
        val sqrt3 = sqrt(3.0)
        val basis =
            arrayOf(
                // V
                arrayOf(
                    doubleArrayOf(0.0, sqrt3 / 2, 0.0),
                    doubleArrayOf(sqrt3 / 2, 0.0, 0.0),
                    doubleArrayOf(0.0, 0.0, 0.0),
                ),
                // T
                arrayOf(
                    doubleArrayOf(0.0, 0.0, 0.0),
                    doubleArrayOf(0.0, 0.0, sqrt3 / 2),
                    doubleArrayOf(0.0, sqrt3 / 2, 0.0),
                ),
                // R (trace handled by -1/2 identity part)
                arrayOf(
                    doubleArrayOf(-0.5, 0.0, 0.0),
                    doubleArrayOf(0.0, -0.5, 0.0),
                    doubleArrayOf(0.0, 0.0, 1.0),
                ),
                // S
                arrayOf(
                    doubleArrayOf(0.0, 0.0, sqrt3 / 2),
                    doubleArrayOf(0.0, 0.0, 0.0),
                    doubleArrayOf(sqrt3 / 2, 0.0, 0.0),
                ),
                // U
                arrayOf(
                    doubleArrayOf(sqrt3 / 2, 0.0, 0.0),
                    doubleArrayOf(0.0, -sqrt3 / 2, 0.0),
                    doubleArrayOf(0.0, 0.0, 0.0),
                ),
            )
        for (col in 0 until 5) {
            // Rotated form: Q' = R Q R^T; a point source at d after
            // rotation has harmonics h(R d), and h_i(R d) = d^T R^T Q_i R d,
            // so column entries come from Q_i' = R^T Q_i R projected back.
            val q = basis[col]
            val rotated = multiply3(transpose3(r), multiply3(q, r))
            // Project onto basis: coefficient = <Q', Q_j> / <Q_j, Q_j>
            // with Frobenius inner product; basis is orthogonal.
            for (row in 0 until 5) {
                val basisQ = basis[row]
                var numerator = 0.0
                var denominator = 0.0
                for (i in 0 until 3) {
                    for (j in 0 until 3) {
                        numerator += rotated[i][j] * basisQ[i][j]
                        denominator += basisQ[i][j] * basisQ[i][j]
                    }
                }
                matrix[4 + col][4 + row] = numerator / denominator
            }
        }
    }

    private fun transpose3(m: Array<DoubleArray>): Array<DoubleArray> = Array(3) { i -> DoubleArray(3) { j -> m[j][i] } }

    private fun multiply3(
        a: Array<DoubleArray>,
        b: Array<DoubleArray>,
    ): Array<DoubleArray> =
        Array(3) { i ->
            DoubleArray(3) { j ->
                a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j]
            }
        }

    /** Rotates [buffer] in place by yaw/pitch/roll (radians). */
    public fun rotate(
        buffer: AmbisonicBuffer,
        yaw: Double,
        pitch: Double,
        roll: Double,
    ) {
        val matrix = rotationMatrix(buffer.order, yaw, pitch, roll)
        val size = buffer.order.channels
        val scratch = FloatArray(size)
        for (frame in 0 until buffer.frames) {
            for (channel in 0 until size) scratch[channel] = buffer.channels[channel][frame]
            for (row in 0 until size) {
                var sum = 0.0
                for (col in 0 until size) {
                    sum += matrix[row][col] * scratch[col]
                }
                buffer.channels[row][frame] = sum.toFloat()
            }
        }
    }

    /**
     * Intensity vector of a FOA frame: direction of acoustic energy flow.
     * Returns (direction, magnitude in [0,1]); magnitude near 1 = single
     * directional source, near 0 = diffuse field. Drives reverb send
     * balancing and directional EQ.
     */
    public fun intensityVector(buffer: AmbisonicBuffer): Pair<Vec3, Double> {
        require(buffer.order == AmbisonicOrder.FIRST) { "intensity vector needs FOA" }
        var wEnergy = 0.0
        var ix = 0.0
        var iy = 0.0
        var iz = 0.0
        val w = buffer.channels[0]
        val y = buffer.channels[1]
        val z = buffer.channels[2]
        val x = buffer.channels[3]
        for (i in 0 until buffer.frames) {
            wEnergy += w[i].toDouble() * w[i]
            ix += w[i].toDouble() * x[i]
            iy += w[i].toDouble() * y[i]
            iz += w[i].toDouble() * z[i]
        }
        if (wEnergy == 0.0) return Vec3.ZERO to 0.0
        val vector =
            Vec3(
                (ix / wEnergy).toFloat(),
                (iy / wEnergy).toFloat(),
                (iz / wEnergy).toFloat(),
            )
        val magnitude = vector.length().toDouble().coerceIn(0.0, 1.0)
        val direction = if (vector.length() > 0f) vector.normalized() else Vec3.ZERO
        return direction to magnitude
    }

    /** Azimuth/elevation (radians) of an ambisonics direction. */
    public fun azimuthElevation(direction: Vec3): Pair<Double, Double> {
        val azimuth = atan2(direction.y.toDouble(), direction.x.toDouble())
        val horizontal =
            sqrt(
                direction.x.toDouble() * direction.x + direction.y.toDouble() * direction.y,
            )
        val elevation = atan2(direction.z.toDouble(), horizontal)
        return azimuth to elevation
    }

    public fun directionFromAzimuthElevation(
        azimuth: Double,
        elevation: Double,
    ): Vec3 {
        val cosEl = cos(elevation)
        return Vec3(
            (cosEl * cos(azimuth)).toFloat(),
            (cosEl * sin(azimuth)).toFloat(),
            sin(elevation).toFloat(),
        )
    }

    public const val PI_D: Double = PI
}

/** A loudspeaker in a decode layout (ambisonics coordinates). */
public data class Speaker(
    public val name: String,
    public val direction: Vec3,
    public val gain: Float = 1f,
)

/**
 * Sampling decoder: each speaker reproduces the sound field value in its
 * direction (harmonics dot product), with max-rE weighting and overall
 * normalisation. Simple, robust for any layout, and the standard baseline
 * before layout-specific optimised decoders.
 */
public class AmbisonicDecoder(
    public val order: AmbisonicOrder,
    public val speakers: List<Speaker>,
    public val maxRe: Boolean = true,
) {
    init {
        require(speakers.isNotEmpty()) { "decoder needs at least one speaker" }
    }

    private val coefficients: Array<DoubleArray> =
        Array(speakers.size) { index ->
            val weights = Ambisonics.harmonics(order, speakers[index].direction)
            if (maxRe) {
                val re = Ambisonics.maxReWeights(order)
                for (channel in weights.indices) weights[channel] *= re[channel]
            }
            weights
        }

    /** Decodes to one FloatArray per speaker. */
    public fun decode(buffer: AmbisonicBuffer): Array<FloatArray> {
        require(buffer.order == order) { "buffer order does not match decoder" }
        val scale = 1.0 / sqrt(speakers.size.toDouble())
        return Array(speakers.size) { speaker ->
            val out = FloatArray(buffer.frames)
            val weights = coefficients[speaker]
            val gain = speakers[speaker].gain * scale
            for (channel in weights.indices) {
                val coefficient = (weights[channel] * gain).toFloat()
                if (coefficient == 0f) continue
                val source = buffer.channels[channel]
                for (i in 0 until buffer.frames) {
                    out[i] += source[i] * coefficient
                }
            }
            out
        }
    }

    public companion object {
        /** Stereo pair at ±30° (ITU), horizontal. */
        public fun stereo(order: AmbisonicOrder): AmbisonicDecoder {
            val left = Ambisonics.directionFromAzimuthElevation(PI / 6, 0.0)
            val right = Ambisonics.directionFromAzimuthElevation(-PI / 6, 0.0)
            return AmbisonicDecoder(
                order,
                listOf(Speaker("L", left), Speaker("R", right)),
            )
        }

        /** Quad at ±45°, ±135°. */
        public fun quad(order: AmbisonicOrder): AmbisonicDecoder {
            val angles = listOf(PI / 4, -PI / 4, 3 * PI / 4, -3 * PI / 4)
            val names = listOf("FL", "FR", "RL", "RR")
            return AmbisonicDecoder(
                order,
                angles.mapIndexed { index, azimuth ->
                    Speaker(names[index], Ambisonics.directionFromAzimuthElevation(azimuth, 0.0))
                },
            )
        }

        /** ITU 5.1 (LFE excluded: it carries no directional field). */
        public fun surround51(order: AmbisonicOrder): AmbisonicDecoder {
            val layout =
                listOf(
                    "L" to PI / 6,
                    "R" to -PI / 6,
                    "C" to 0.0,
                    "LS" to 5 * PI / 6,
                    "RS" to -5 * PI / 6,
                )
            return AmbisonicDecoder(
                order,
                layout.map { (name, azimuth) ->
                    Speaker(name, Ambisonics.directionFromAzimuthElevation(azimuth, 0.0))
                },
            )
        }

        /**
         * Virtual speaker ring for binaural rendering: decode to these,
         * then HRTF-render each with [HrtfRenderer]. 8 speakers at ear
         * height gives smooth FOA/HOA2 binaural without a measured HRTF
         * set per direction.
         */
        public fun binauralRing(
            order: AmbisonicOrder,
            speakers: Int = 8,
        ): AmbisonicDecoder {
            require(speakers >= 4) { "binaural ring needs at least 4 speakers" }
            return AmbisonicDecoder(
                order,
                (0 until speakers).map { index ->
                    val azimuth = 2.0 * PI * index / speakers
                    Speaker(
                        "V$index",
                        Ambisonics.directionFromAzimuthElevation(azimuth, 0.0),
                    )
                },
            )
        }
    }
}
