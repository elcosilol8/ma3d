package dev.ma3d.editor

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * Read model of one node for an inspector panel. The GUI lane renders this;
 * edits go back through [EditorSession] so they land on the undo stack.
 * [path] is the name path from the root, e.g. `Root/Player/Arm`.
 */
public data class InspectorState(
    public val nodeName: String,
    public val path: String,
    public val depth: Int,
    public val isRoot: Boolean,
    public val childCount: Int,
    public val transform: Transform,
    public val entityIndex: Int?,
    public val entityGeneration: Int?,
)

/**
 * Validation shared by every inspector edit. Rules:
 * - names are trimmed and must not be blank afterwards;
 * - transforms must be finite (no NaN/Infinity) with a non-zero-length rotation
 *   quaternion; zero scale is allowed (a flattened node is representable);
 * - text fields must parse to a finite float (`NaN`/`Infinity` text is rejected
 *   even though [String.toFloatOrNull] would accept it).
 */
public object InspectorValidation {
    public fun validateName(
        raw: String,
        what: String = "Name",
    ): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$what must not be blank" }
        return trimmed
    }

    public fun validateTransform(transform: Transform) {
        require(transform.isFinite()) {
            "Transform must be finite, was position=${transform.position} " +
                "rotation=${transform.rotation} scale=${transform.scale}"
        }
        require(transform.rotation.length() > MIN_QUAT_LENGTH) {
            "Rotation quaternion must not have zero length"
        }
    }

    public fun validateDelta(delta: Vec3) {
        require(delta.isFinite()) { "Move delta must be finite, was $delta" }
    }

    /** Parses one inspector text field, naming the field in any error. */
    public fun parseFloatField(
        text: String,
        fieldName: String,
    ): Float {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "$fieldName must not be empty" }
        val value =
            trimmed.toFloatOrNull()
                ?: throw IllegalArgumentException("$fieldName is not a number: '$text'")
        require(value.isFinite()) { "$fieldName must be finite, was '$text'" }
        return value
    }

    private const val MIN_QUAT_LENGTH: Float = 1e-6f
}
