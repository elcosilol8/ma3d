package dev.ma3d.animation

import dev.ma3d.math.Mat4
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * CPU skinning: bone weights per vertex, skin matrices from bind pose and
 * current pose, linear-blend skinning of positions and normals, plus a
 * general Mat4 inverse (needed for bind-pose inverses) and dual-quaternion
 * skinning for better volume preservation at joints.
 */

public object Mat4Inverse {
    /**
     * General 4x4 inverse via adjugate; null when (near-)singular.
     * Row-major convention matching [Mat4].
     */
    public fun inverse(matrix: Mat4): Mat4? {
        val a = Array(4) { row -> FloatArray(4) { col -> matrix[row, col] } }
        // Gauss-Jordan with partial pivoting (deterministic pivot choice).
        val inv =
            Array(4) { row ->
                FloatArray(4) { col -> if (row == col) 1f else 0f }
            }
        for (col in 0..3) {
            var pivotRow = col
            var pivotValue = abs(a[col][col])
            for (row in col + 1..3) {
                if (abs(a[row][col]) > pivotValue) {
                    pivotValue = abs(a[row][col])
                    pivotRow = row
                }
            }
            if (pivotValue < 1e-12f) return null
            if (pivotRow != col) {
                val tmpA = a[col]
                a[col] = a[pivotRow]
                a[pivotRow] = tmpA
                val tmpInv = inv[col]
                inv[col] = inv[pivotRow]
                inv[pivotRow] = tmpInv
            }
            val pivot = a[col][col]
            for (j in 0..3) {
                a[col][j] /= pivot
                inv[col][j] /= pivot
            }
            for (row in 0..3) {
                if (row == col) continue
                val factor = a[row][col]
                if (factor == 0f) continue
                for (j in 0..3) {
                    a[row][j] -= factor * a[col][j]
                    inv[row][j] -= factor * inv[col][j]
                }
            }
        }
        val elements = FloatArray(16)
        for (row in 0..3) {
            for (col in 0..3) {
                elements[row * 4 + col] = inv[row][col]
            }
        }
        return Mat4.of(elements)
    }

    /** Inverse of a rigid transform (rotation + translation, unit scale). */
    public fun inverseRigid(transform: Transform): Transform {
        val inverseRotation = transform.rotation.conjugate()
        val inversePosition = inverseRotation.rotate(-transform.position)
        return Transform(inversePosition, inverseRotation, Vec3.ONE)
    }

    /** Normal matrix: inverse-transpose of the upper 3x3, as a Mat4. */
    public fun normalMatrix(matrix: Mat4): Mat4? {
        val inverse = inverse(matrix) ?: return null
        return inverse.transpose()
    }
}

/** Up to 4 bone influences for one vertex; weights are normalised on use. */
public data class BoneWeights(
    public val boneIndices: IntArray,
    public val weights: FloatArray,
) {
    init {
        require(boneIndices.isNotEmpty() && boneIndices.size == weights.size) {
            "boneIndices/weights size mismatch"
        }
        require(boneIndices.size <= 4) { "at most 4 influences per vertex" }
        require(boneIndices.all { it >= 0 }) { "bone indices must be >= 0" }
        require(weights.all { it.isFinite() && it >= 0f }) { "weights must be >= 0" }
        require(weights.sum() > 0f) { "weights must sum to a positive value" }
    }

    public fun normalizedWeights(): FloatArray {
        val sum = weights.sum()
        return FloatArray(weights.size) { weights[it] / sum }
    }

    /** Strongest influence bone index. */
    public fun dominantBone(): Int {
        var best = 0
        for (i in weights.indices) {
            if (weights[i] > weights[best]) best = i
        }
        return boneIndices[best]
    }

    override fun equals(other: Any?): Boolean =
        other is BoneWeights &&
            boneIndices.contentEquals(other.boneIndices) &&
            weights.contentEquals(other.weights)

    override fun hashCode(): Int = 31 * boneIndices.contentHashCode() + weights.contentHashCode()

    public companion object {
        public fun single(boneIndex: Int): BoneWeights = BoneWeights(intArrayOf(boneIndex), floatArrayOf(1f))

        public fun blend(
            first: Int,
            second: Int,
            secondWeight: Float,
        ): BoneWeights {
            require(secondWeight in 0f..1f) { "secondWeight must be in [0, 1]" }
            return BoneWeights(
                intArrayOf(first, second),
                floatArrayOf(1f - secondWeight, secondWeight),
            )
        }
    }
}

public data class SkinnedVertex(
    public val position: Vec3,
    public val normal: Vec3,
    public val weights: BoneWeights,
)

/**
 * Skinning rig: skeleton + bind pose. Skin matrices are
 * worldPose[bone] * inverse(bindWorld[bone]).
 */
public class SkinningRig(
    public val skeleton: Skeleton,
) {
    private val bindWorld: List<Transform> =
        PoseEvaluator.worldTransforms(
            skeleton,
            Pose(skeleton.bones.map { it.bindPose }),
        )
    private val inverseBindMatrices: List<Mat4> =
        bindWorld.map { transform ->
            Mat4Inverse.inverse(transform.toMatrix())
                ?: throw IllegalArgumentException("singular bind pose transform")
        }

    public fun bindWorldTransforms(): List<Transform> = bindWorld

    public fun inverseBindMatrix(boneIndex: Int): Mat4 {
        require(boneIndex in inverseBindMatrices.indices) {
            "bone index out of range: $boneIndex"
        }
        return inverseBindMatrices[boneIndex]
    }

    /** Skin matrices for a pose, one per bone. */
    public fun skinMatrices(pose: Pose): List<Mat4> {
        val world = PoseEvaluator.worldTransforms(skeleton, pose)
        return world.mapIndexed { index, transform ->
            transform.toMatrix() * inverseBindMatrices[index]
        }
    }

    /** Linear-blend skinning of one vertex position. */
    public fun skinPosition(
        vertex: SkinnedVertex,
        skinMatrices: List<Mat4>,
    ): Vec3 {
        val weights = vertex.weights.normalizedWeights()
        var result = Vec3.ZERO
        for (i in vertex.weights.boneIndices.indices) {
            val bone = vertex.weights.boneIndices[i]
            require(bone in skinMatrices.indices) { "bone index out of range: $bone" }
            result += skinMatrices[bone].transformPoint(vertex.position) * weights[i]
        }
        return result
    }

    /** Linear-blend skinning of one vertex normal (renormalised). */
    public fun skinNormal(
        vertex: SkinnedVertex,
        skinMatrices: List<Mat4>,
    ): Vec3 {
        val weights = vertex.weights.normalizedWeights()
        var result = Vec3.ZERO
        for (i in vertex.weights.boneIndices.indices) {
            val bone = vertex.weights.boneIndices[i]
            result += skinMatrices[bone].transformDirection(vertex.normal) * weights[i]
        }
        val length = result.length()
        return if (length > 1e-9f) result / length else vertex.normal
    }

    /** Skins a whole vertex list; returns (positions, normals). */
    public fun skin(
        vertices: List<SkinnedVertex>,
        pose: Pose,
    ): Pair<List<Vec3>, List<Vec3>> {
        val matrices = skinMatrices(pose)
        val positions = vertices.map { skinPosition(it, matrices) }
        val normals = vertices.map { skinNormal(it, matrices) }
        return positions to normals
    }
}

/**
 * Dual quaternion for rigid transforms; dual-quaternion skinning avoids the
 * candy-wrapper collapse of linear blending at twisting joints.
 * Stored as (real, dual) quaternions: q = qr + eps * qd.
 */
public data class DualQuat(
    public val real: Quat,
    public val dual: Quat,
) {
    public fun normalized(): DualQuat {
        val length = real.length()
        require(length > 0f) { "cannot normalise zero dual quaternion" }
        val inv = 1f / length
        return DualQuat(
            Quat(real.x * inv, real.y * inv, real.z * inv, real.w * inv),
            Quat(dual.x * inv, dual.y * inv, dual.z * inv, dual.w * inv),
        )
    }

    public operator fun plus(other: DualQuat): DualQuat =
        DualQuat(
            Quat(
                real.x + other.real.x,
                real.y + other.real.y,
                real.z + other.real.z,
                real.w + other.real.w,
            ),
            Quat(
                dual.x + other.dual.x,
                dual.y + other.dual.y,
                dual.z + other.dual.z,
                dual.w + other.dual.w,
            ),
        )

    public operator fun times(scale: Float): DualQuat =
        DualQuat(
            Quat(real.x * scale, real.y * scale, real.z * scale, real.w * scale),
            Quat(dual.x * scale, dual.y * scale, dual.z * scale, dual.w * scale),
        )

    public fun dotReal(other: DualQuat): Float = real.dot(other.real)

    /** Transforms a point by this (normalised) dual quaternion. */
    public fun transformPoint(point: Vec3): Vec3 {
        val dq = normalized()
        val rotated = dq.real.rotate(point)
        // translation = 2 * qd * conj(qr), vector part.
        val t = dq.dual * dq.real.conjugate()
        val translation = Vec3(t.x, t.y, t.z) * 2f
        return rotated + translation
    }

    public fun transformDirection(direction: Vec3): Vec3 = normalized().real.rotate(direction)

    public companion object {
        public val IDENTITY: DualQuat = DualQuat(Quat.IDENTITY, Quat(0f, 0f, 0f, 0f))

        public fun fromTransform(transform: Transform): DualQuat {
            val rotation = transform.rotation.normalized()
            val t = transform.position
            val translationQuat = Quat(t.x, t.y, t.z, 0f)
            val dual =
                (translationQuat * rotation).let {
                    Quat(it.x * 0.5f, it.y * 0.5f, it.z * 0.5f, it.w * 0.5f)
                }
            return DualQuat(rotation, dual)
        }
    }
}

public object DualQuatSkinning {
    /**
     * Blends dual quaternions with sign correction (shortest path) and
     * normalises. Weights need not sum to 1.
     */
    public fun blend(influences: List<Pair<DualQuat, Float>>): DualQuat {
        require(influences.isNotEmpty()) { "blend needs influences" }
        val reference = influences.first().first
        var result = DualQuat(Quat(0f, 0f, 0f, 0f), Quat(0f, 0f, 0f, 0f))
        for ((dq, weight) in influences) {
            require(weight.isFinite() && weight >= 0f) { "weights must be >= 0" }
            val sign = if (dq.dotReal(reference) < 0f) -1f else 1f
            result += dq * (weight * sign)
        }
        return result.normalized()
    }

    /** Dual-quaternion skinning of one vertex. */
    public fun skinPosition(
        vertex: SkinnedVertex,
        boneDualQuats: List<DualQuat>,
    ): Vec3 {
        val weights = vertex.weights.normalizedWeights()
        val influences =
            vertex.weights.boneIndices.indices.map { i ->
                boneDualQuats[vertex.weights.boneIndices[i]] to weights[i]
            }
        return blend(influences).transformPoint(vertex.position)
    }

    /**
     * Skin dual quaternions for a pose: worldPose * inverse(bindWorld)
     * expressed as dual quaternions (rigid transforms only).
     */
    public fun skinDualQuats(
        skeleton: Skeleton,
        pose: Pose,
    ): List<DualQuat> {
        val bindWorld =
            PoseEvaluator.worldTransforms(
                skeleton,
                Pose(skeleton.bones.map { it.bindPose }),
            )
        val world = PoseEvaluator.worldTransforms(skeleton, pose)
        return world.mapIndexed { index, transform ->
            val inverseBind = Mat4Inverse.inverseRigid(bindWorld[index])
            val skinTransform = transform.compose(inverseBind)
            DualQuat.fromTransform(skinTransform)
        }
    }

    internal fun sqrtPositive(value: Float): Float = if (value > 0f) sqrt(value) else 0f
}
