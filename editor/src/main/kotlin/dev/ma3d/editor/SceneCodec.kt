package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.ecs.Entity
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/** Scene text format failure. [line] is the 1-based offending line. */
public class SceneFormatException(
    public val line: Int,
    message: String,
) : IllegalArgumentException("line $line: $message")

/**
 * Deterministic, versioned text serialization for a [Scene] (Phase 1+3 editor format).
 *
 * Grammar (one directive per line, `#` comments and blank lines ignored on read):
 * ```
 * ma3d-scene 1
 * scene "Nivel 1"
 * node <depth> "Root" <px> <py> <pz> <qx> <qy> <qz> <qw> <sx> <sy> <sz> <entity>
 * node <depth> "Player" ... <entity>
 * end
 * ```
 * Nodes are written depth-first pre-order (children in insertion order), so the
 * same scene always encodes to the exact same bytes. Floats use [Float.toString],
 * which round-trips exactly (including `-0.0`). Names are quoted with backslash
 * escapes (`\"`, `\\`, `\n`, `\r`, `\t`, `\uXXXX` for other control characters).
 * `<entity>` is `-` for none or `index:generation` for an ECS [Entity] reference.
 *
 * Limits, honestly: only name, hierarchy, local transform and entity reference are
 * stored. Components, materials, scripts and prefab links are not in version 1.
 * The root node must be named `Root` (that is what [Scene] constructs) and cannot
 * carry an entity. Non-finite transforms and zero-length quaternions are rejected
 * on both write and read instead of being silently persisted.
 */
public object SceneCodec {
    public const val CURRENT_VERSION: Int = 1

    private const val MAGIC: String = "ma3d-scene"

    public fun encode(scene: Scene): String {
        val out = StringBuilder()
        out
            .append(MAGIC)
            .append(' ')
            .append(CURRENT_VERSION)
            .append('\n')
        out.append("scene ").append(quote(scene.name)).append('\n')
        scene.root.walk { node, depth ->
            val transform = node.localTransform
            require(transform.isFinite()) {
                "Node '${node.name}' has a non-finite transform and cannot be saved"
            }
            require(transform.rotation.length() > MIN_QUAT_LENGTH) {
                "Node '${node.name}' has a zero-length rotation quaternion and cannot be saved"
            }
            out
                .append("node ")
                .append(depth)
                .append(' ')
                .append(quote(node.name))
            appendVec3(out, transform.position)
            appendQuat(out, transform.rotation)
            appendVec3(out, transform.scale)
            val entity = node.entity
            out.append(' ')
            if (entity == null) {
                out.append('-')
            } else {
                out.append(entity.index).append(':').append(entity.generation)
            }
            out.append('\n')
        }
        out.append("end\n")
        return out.toString()
    }

    /**
     * Parses [text] into a new [Scene]. Throws [SceneFormatException] with the
     * 1-based line number on any corruption, and rejects files written by a newer
     * format version instead of guessing at their meaning.
     */
    public fun decode(text: String): Scene {
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        var scene: Scene? = null
        var sawHeader = false
        var sawEnd = false
        var previousDepth = -1
        val path = mutableListOf<SceneNode>()

        for ((index, rawLine) in lines.withIndex()) {
            val lineNumber = index + 1
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (sawEnd) {
                throw SceneFormatException(lineNumber, "unexpected content after 'end'")
            }
            val tokens = tokenize(rawLine, lineNumber)
            val directive = tokens.first().text
            when {
                !sawHeader -> {
                    if (directive != MAGIC) {
                        throw SceneFormatException(
                            lineNumber,
                            "expected '$MAGIC $CURRENT_VERSION' header, found '$directive'",
                        )
                    }
                    if (tokens.size != 2) {
                        throw SceneFormatException(lineNumber, "header must be '$MAGIC <version>'")
                    }
                    val version =
                        tokens[1].text.toIntOrNull()
                            ?: throw SceneFormatException(
                                lineNumber,
                                "format version is not an integer: '${tokens[1].text}'",
                            )
                    if (version > CURRENT_VERSION) {
                        throw SceneFormatException(
                            lineNumber,
                            "scene format version $version is newer than supported " +
                                "version $CURRENT_VERSION; upgrade Ma3d to open this file",
                        )
                    }
                    if (version < 1) {
                        throw SceneFormatException(lineNumber, "invalid format version $version")
                    }
                    sawHeader = true
                }
                directive == "scene" -> {
                    if (scene != null) {
                        throw SceneFormatException(lineNumber, "duplicate 'scene' directive")
                    }
                    if (tokens.size != 2 || !tokens[1].quoted) {
                        throw SceneFormatException(lineNumber, "scene line must be: scene \"<name>\"")
                    }
                    scene =
                        try {
                            Scene(tokens[1].text)
                        } catch (e: IllegalArgumentException) {
                            throw SceneFormatException(lineNumber, e.message ?: "invalid scene name")
                        }
                }
                directive == "node" -> {
                    val currentScene =
                        scene
                            ?: throw SceneFormatException(lineNumber, "'node' before 'scene' directive")
                    val parsed = parseNodeLine(tokens, lineNumber)
                    if (parsed.depth == 0) {
                        if (previousDepth >= 0) {
                            throw SceneFormatException(lineNumber, "scene has more than one root node")
                        }
                        if (parsed.name != currentScene.root.name) {
                            throw SceneFormatException(
                                lineNumber,
                                "root node must be named '${currentScene.root.name}', " +
                                    "found '${parsed.name}'",
                            )
                        }
                        if (parsed.entity != null) {
                            throw SceneFormatException(lineNumber, "root node cannot carry an entity")
                        }
                        currentScene.root.localTransform = parsed.transform
                        path.clear()
                        path.add(currentScene.root)
                    } else {
                        if (previousDepth < 0) {
                            throw SceneFormatException(lineNumber, "first node must be the root (depth 0)")
                        }
                        if (parsed.depth > previousDepth + 1) {
                            throw SceneFormatException(
                                lineNumber,
                                "depth jumps from $previousDepth to ${parsed.depth}; " +
                                    "a node may be at most one level deeper than the previous node",
                            )
                        }
                        val node =
                            try {
                                SceneNode(parsed.name, parsed.transform, parsed.entity)
                            } catch (e: IllegalArgumentException) {
                                throw SceneFormatException(lineNumber, e.message ?: "invalid node")
                            }
                        while (path.size > parsed.depth) {
                            path.removeAt(path.lastIndex)
                        }
                        path.last().addChild(node)
                        path.add(node)
                    }
                    previousDepth = parsed.depth
                }
                directive == "end" -> {
                    if (tokens.size != 1) {
                        throw SceneFormatException(lineNumber, "'end' takes no arguments")
                    }
                    if (scene == null) {
                        throw SceneFormatException(lineNumber, "'end' before 'scene' directive")
                    }
                    if (previousDepth < 0) {
                        throw SceneFormatException(lineNumber, "scene has no root node")
                    }
                    sawEnd = true
                }
                else -> throw SceneFormatException(lineNumber, "unknown directive '$directive'")
            }
        }

        if (!sawHeader) {
            throw SceneFormatException(1, "empty scene file: expected '$MAGIC $CURRENT_VERSION' header")
        }
        if (!sawEnd) {
            throw SceneFormatException(lines.size.coerceAtLeast(1), "missing 'end' directive")
        }
        return scene ?: throw SceneFormatException(lines.size.coerceAtLeast(1), "missing 'scene' directive")
    }

    private class ParsedNode(
        val depth: Int,
        val name: String,
        val transform: Transform,
        val entity: Entity?,
    )

    private fun parseNodeLine(
        tokens: List<Token>,
        lineNumber: Int,
    ): ParsedNode {
        // node <depth> "<name>" <10 floats> <entity>
        if (tokens.size != 14) {
            throw SceneFormatException(
                lineNumber,
                "node line must have 14 fields, found ${tokens.size}",
            )
        }
        val depth =
            tokens[1].text.toIntOrNull()
                ?: throw SceneFormatException(lineNumber, "depth is not an integer: '${tokens[1].text}'")
        if (depth < 0) {
            throw SceneFormatException(lineNumber, "depth must be >= 0, found $depth")
        }
        if (!tokens[2].quoted) {
            throw SceneFormatException(lineNumber, "node name must be quoted")
        }
        val floats = FloatArray(10)
        for (i in 0 until 10) {
            val token = tokens[3 + i].text
            val value =
                token.toFloatOrNull()
                    ?: throw SceneFormatException(lineNumber, "transform value is not a number: '$token'")
            if (!value.isFinite()) {
                throw SceneFormatException(lineNumber, "transform value must be finite: '$token'")
            }
            floats[i] = value
        }
        val rotation = Quat(floats[3], floats[4], floats[5], floats[6])
        if (rotation.length() <= MIN_QUAT_LENGTH) {
            throw SceneFormatException(lineNumber, "rotation quaternion has zero length")
        }
        val transform =
            Transform(
                position = Vec3(floats[0], floats[1], floats[2]),
                rotation = rotation,
                scale = Vec3(floats[7], floats[8], floats[9]),
            )
        val entityToken = tokens[13].text
        val entity =
            if (entityToken == "-") {
                null
            } else {
                val parts = entityToken.split(':')
                val entityIndex = parts.getOrNull(0)?.toIntOrNull()
                val generation = parts.getOrNull(1)?.toIntOrNull()
                if (parts.size != 2 || entityIndex == null || generation == null) {
                    throw SceneFormatException(
                        lineNumber,
                        "entity must be '-' or 'index:generation', found '$entityToken'",
                    )
                }
                try {
                    Entity(entityIndex, generation)
                } catch (e: IllegalArgumentException) {
                    throw SceneFormatException(lineNumber, e.message ?: "invalid entity reference")
                }
            }
        return ParsedNode(depth, tokens[2].text, transform, entity)
    }

    private class Token(
        val text: String,
        val quoted: Boolean,
    )

    private fun tokenize(
        line: String,
        lineNumber: Int,
    ): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        while (i < line.length) {
            val char = line[i]
            when {
                char == ' ' || char == '\t' -> i++
                char == '"' -> {
                    val (token, next) = readQuotedToken(line, i, lineNumber)
                    tokens.add(token)
                    i = next
                }
                else -> {
                    val start = i
                    while (i < line.length && line[i] != ' ' && line[i] != '\t') {
                        i++
                    }
                    tokens.add(Token(line.substring(start, i), quoted = false))
                }
            }
        }
        if (tokens.isEmpty()) {
            throw SceneFormatException(lineNumber, "empty directive")
        }
        return tokens
    }

    /** Reads a quoted token starting at [start] (the opening quote). */
    private fun readQuotedToken(
        line: String,
        start: Int,
        lineNumber: Int,
    ): Pair<Token, Int> {
        val value = StringBuilder()
        var i = start + 1
        var closed = false
        while (i < line.length) {
            val current = line[i]
            when {
                current == '"' -> {
                    closed = true
                    i++
                    break
                }
                current == '\\' -> {
                    i++
                    if (i >= line.length) break
                    i = appendEscape(line, i, lineNumber, value)
                }
                else -> {
                    value.append(current)
                    i++
                }
            }
        }
        if (!closed) {
            throw SceneFormatException(lineNumber, "unterminated quoted name")
        }
        return Token(value.toString(), quoted = true) to i
    }

    /** Appends the escape at [index]; returns the index just past it. */
    private fun appendEscape(
        line: String,
        index: Int,
        lineNumber: Int,
        value: StringBuilder,
    ): Int =
        when (val escape = line[index]) {
            '"' -> {
                value.append('"')
                index + 1
            }
            '\\' -> {
                value.append('\\')
                index + 1
            }
            'n' -> {
                value.append('\n')
                index + 1
            }
            'r' -> {
                value.append('\r')
                index + 1
            }
            't' -> {
                value.append('\t')
                index + 1
            }
            'u' -> {
                val hex = line.substring(index + 1, minOf(index + 5, line.length))
                val code = hex.toIntOrNull(16)
                if (hex.length != 4 || code == null) {
                    throw SceneFormatException(
                        lineNumber,
                        "invalid unicode escape '\\u$hex'",
                    )
                }
                value.append(code.toChar())
                index + 5
            }
            else -> throw SceneFormatException(
                lineNumber,
                "unknown escape '\\$escape' in quoted name",
            )
        }

    private fun quote(name: String): String {
        val out = StringBuilder()
        out.append('"')
        for (char in name) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (char.code < 0x20 || char.code == 0x7F) {
                        out.append("\\u")
                        out.append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(char)
                    }
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    private fun appendVec3(
        out: StringBuilder,
        value: Vec3,
    ) {
        out.append(' ').append(value.x)
        out.append(' ').append(value.y)
        out.append(' ').append(value.z)
    }

    private fun appendQuat(
        out: StringBuilder,
        value: Quat,
    ) {
        out.append(' ').append(value.x)
        out.append(' ').append(value.y)
        out.append(' ').append(value.z)
        out.append(' ').append(value.w)
    }

    private const val MIN_QUAT_LENGTH: Float = 1e-6f
}
