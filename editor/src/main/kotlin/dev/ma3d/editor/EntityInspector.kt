package dev.ma3d.editor

import dev.ma3d.core.SceneNode
import java.util.IdentityHashMap
import kotlin.math.abs

/*
 * Deep inspector bound to a real entity (wave 7).
 *
 * Wave 6's Inspector+ edited free-floating demo values: a curve, a
 * gradient and a colour that belonged to nothing, so dragging a key
 * changed no scene. This file binds those editors to the selected
 * [SceneNode]: components live in an [EntityComponentStore] keyed by
 * node identity, every component type has a schema ([ComponentSchema])
 * describing its fields with the same [InspectorFieldKind]s the GUI
 * renders, and every edit is an [EditorCommand] so it lands on the
 * session undo stack next to transform edits.
 *
 * Values reuse [PropertyValue] from the prefab document model — one
 * representation for inspector, prefab overrides and the Rotlang DSL.
 * Curve/gradient fields store their [InspectorCurve.encode] text in a
 * string value, so the deep editors round-trip through scene files
 * without a second format. Multi-selection shows mixed values and one
 * edit writes to every selected entity as a single undo step.
 */

/** Schema for one editable component property. */
public data class ComponentFieldSchema(
    public val name: String,
    public val label: String,
    public val kind: InspectorFieldKind,
    public val defaultValue: PropertyValue,
    public val group: String = "General",
    public val tooltip: String = "",
    public val enumOptions: List<String> = emptyList(),
    public val rangeMin: Float = 0f,
    public val rangeMax: Float = 1f,
    public val step: Float = 0f,
    public val advanced: Boolean = false,
    public val assetKindHint: String = "",
) {
    init {
        require(name.isNotBlank() && label.isNotBlank()) { "field name/label must not be blank" }
        if (kind == InspectorFieldKind.ENUM || kind == InspectorFieldKind.FLAGS) {
            require(enumOptions.isNotEmpty()) { "enum/flags field '$name' needs options" }
        }
        if (kind == InspectorFieldKind.RANGE) {
            require(rangeMax > rangeMin) { "range field '$name' needs max > min" }
        }
    }

    /** Inspector row descriptor for the generic field renderer. */
    public fun toInspectorField(componentName: String): InspectorField =
        InspectorField(
            id = "$componentName.$name",
            label = label,
            kind = kind,
            group = group,
            tooltip = tooltip,
            enumOptions = enumOptions,
            rangeMin = rangeMin,
            rangeMax = rangeMax,
            advanced = advanced,
        )

    /**
     * Validates/coerces [value] for this field: numbers clamp into the
     * range, enums must name an option, curve/gradient text must decode.
     * Throws [IllegalArgumentException] naming the field on bad input —
     * the GUI turns that into a console line, never a silent guess.
     */
    public fun coerce(value: PropertyValue): PropertyValue =
        when (kind) {
            InspectorFieldKind.BOOL -> {
                require(value is PropertyValue.BoolValue) { "$label expects a boolean" }
                value
            }
            InspectorFieldKind.INT -> {
                require(value is PropertyValue.IntValue) { "$label expects an integer" }
                value
            }
            InspectorFieldKind.FLOAT, InspectorFieldKind.RANGE -> {
                val number =
                    when (value) {
                        is PropertyValue.FloatValue -> value.value
                        is PropertyValue.IntValue -> value.value.toDouble()
                        else -> throw IllegalArgumentException("$label expects a number")
                    }
                require(number.isFinite()) { "$label must be finite" }
                val clamped =
                    if (kind == InspectorFieldKind.RANGE) {
                        number.coerceIn(rangeMin.toDouble(), rangeMax.toDouble())
                    } else {
                        number
                    }
                PropertyValue.FloatValue(clamped)
            }
            InspectorFieldKind.TEXT, InspectorFieldKind.ENTITY_REF -> {
                require(value is PropertyValue.StringValue) { "$label expects text" }
                value
            }
            InspectorFieldKind.COLOR -> {
                require(value is PropertyValue.ColorValue) { "$label expects a colour" }
                PropertyValue.ColorValue(value.rgb and 0xFFFFFF)
            }
            InspectorFieldKind.VECTOR3, InspectorFieldKind.VECTOR2 -> {
                require(value is PropertyValue.Vec3Value) { "$label expects a vector" }
                require(value.x.isFinite() && value.y.isFinite() && value.z.isFinite()) {
                    "$label must be finite"
                }
                value
            }
            InspectorFieldKind.ENUM -> {
                require(value is PropertyValue.EnumValue) { "$label expects an enum entry" }
                require(value.entry in enumOptions) {
                    "$label must be one of ${enumOptions.joinToString()}, was '${value.entry}'"
                }
                value
            }
            InspectorFieldKind.FLAGS -> {
                require(value is PropertyValue.IntValue) { "$label expects a flag mask" }
                val knownMask = (1L shl enumOptions.size) - 1L
                PropertyValue.IntValue(value.value and knownMask)
            }
            InspectorFieldKind.ASSET_REF -> {
                require(value is PropertyValue.AssetRefValue) { "$label expects an asset reference" }
                value
            }
            InspectorFieldKind.CURVE -> {
                require(value is PropertyValue.StringValue) { "$label expects an encoded curve" }
                InspectorCurve.decode(value.value)
                value
            }
            InspectorFieldKind.GRADIENT -> {
                require(value is PropertyValue.StringValue) { "$label expects an encoded gradient" }
                InspectorGradient.decode(value.value)
                value
            }
        }

    /** Parses inspector text into a coerced value for this field. */
    public fun parseText(text: String): PropertyValue {
        val trimmed = text.trim()
        val raw: PropertyValue =
            when (kind) {
                InspectorFieldKind.BOOL ->
                    PropertyValue.BoolValue(
                        when (trimmed.lowercase()) {
                            "true", "1", "on", "yes" -> true
                            "false", "0", "off", "no" -> false
                            else -> throw IllegalArgumentException("$label expects true/false, got '$text'")
                        },
                    )
                InspectorFieldKind.INT, InspectorFieldKind.FLAGS ->
                    PropertyValue.IntValue(
                        trimmed.toLongOrNull()
                            ?: throw IllegalArgumentException("$label expects an integer, got '$text'"),
                    )
                InspectorFieldKind.FLOAT, InspectorFieldKind.RANGE ->
                    PropertyValue.FloatValue(
                        trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }
                            ?: throw IllegalArgumentException("$label expects a number, got '$text'"),
                    )
                InspectorFieldKind.COLOR -> {
                    val color = ColorMath.fromHex(trimmed)
                    PropertyValue.ColorValue(
                        ((color.r * 255f).toInt() shl 16) or
                            ((color.g * 255f).toInt() shl 8) or
                            (color.b * 255f).toInt(),
                    )
                }
                InspectorFieldKind.VECTOR3, InspectorFieldKind.VECTOR2 -> {
                    val parts = trimmed.split(',').map { it.trim().toFloatOrNull() }
                    require(parts.size == 3 && parts.all { it != null && it.isFinite() }) {
                        "$label expects 'x, y, z', got '$text'"
                    }
                    PropertyValue.Vec3Value(parts[0]!!, parts[1]!!, parts[2]!!)
                }
                InspectorFieldKind.ENUM -> PropertyValue.EnumValue(trimmed)
                InspectorFieldKind.ASSET_REF -> PropertyValue.AssetRefValue(trimmed)
                InspectorFieldKind.TEXT, InspectorFieldKind.ENTITY_REF,
                InspectorFieldKind.CURVE, InspectorFieldKind.GRADIENT,
                -> PropertyValue.StringValue(trimmed)
            }
        return coerce(raw)
    }

    /** Human-readable value for rows, tooltips and the Rotlang preview. */
    public fun display(value: PropertyValue): String =
        when (value) {
            is PropertyValue.BoolValue -> value.value.toString()
            is PropertyValue.IntValue ->
                if (kind == InspectorFieldKind.FLAGS) {
                    FlagSet.fromMask(enumOptions, value.value.toInt()).summary()
                } else {
                    value.value.toString()
                }
            is PropertyValue.FloatValue -> formatInspectorNumber(value.value)
            is PropertyValue.StringValue ->
                when (kind) {
                    InspectorFieldKind.CURVE ->
                        runCatching { "${InspectorCurve.decode(value.value).keys().size} keys" }
                            .getOrDefault(value.value)
                    InspectorFieldKind.GRADIENT ->
                        runCatching { "${InspectorGradient.decode(value.value).stops().size} stops" }
                            .getOrDefault(value.value)
                    else -> value.value
                }
            is PropertyValue.Vec3Value ->
                "(${formatInspectorNumber(value.x.toDouble())}, " +
                    "${formatInspectorNumber(value.y.toDouble())}, " +
                    "${formatInspectorNumber(value.z.toDouble())})"
            is PropertyValue.ColorValue ->
                "#" +
                    (value.rgb and 0xFFFFFF)
                        .toString(16)
                        .padStart(6, '0')
                        .uppercase()
            is PropertyValue.AssetRefValue -> value.path.ifBlank { "(none)" }
            is PropertyValue.EnumValue -> value.entry
        }

    public val isDefault: (PropertyValue) -> Boolean
        get() = { value -> valuesEqual(value, defaultValue) }

    private fun valuesEqual(
        a: PropertyValue,
        b: PropertyValue,
    ): Boolean {
        if (a is PropertyValue.FloatValue && b is PropertyValue.FloatValue) {
            return abs(a.value - b.value) <= 1e-9
        }
        return a == b
    }
}

private fun formatInspectorNumber(value: Double): String {
    if (!value.isFinite()) return value.toString()
    val rounded = kotlin.math.round(value * 1000.0) / 1000.0
    return if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        rounded.toString()
    }
}

/** Schema for one component type the deep inspector can attach/edit. */
public data class ComponentSchema(
    public val name: String,
    public val title: String,
    public val category: String,
    public val description: String,
    public val fields: List<ComponentFieldSchema>,
    /** Only one instance per entity (most components). */
    public val singleton: Boolean = true,
) {
    init {
        require(name.isNotBlank() && title.isNotBlank()) { "component name/title must not be blank" }
        require(fields.distinctBy { it.name }.size == fields.size) {
            "duplicate fields in component '$name'"
        }
    }

    public fun field(fieldName: String): ComponentFieldSchema? = fields.firstOrNull { it.name == fieldName }

    /** Fresh component data with every field at its schema default. */
    public fun defaultData(): ComponentData = ComponentData(name, fields.associate { it.name to it.defaultValue })

    /** Data with missing fields filled from defaults, unknown dropped. */
    public fun normalise(data: ComponentData): ComponentData =
        ComponentData(
            name,
            fields.associate { field ->
                val stored = data.properties[field.name]
                field.name to
                    if (stored == null) {
                        field.defaultValue
                    } else {
                        runCatching { field.coerce(stored) }.getOrDefault(field.defaultValue)
                    }
            },
        )

    /** Fields whose value differs from default (prefab-override view). */
    public fun overriddenFields(data: ComponentData): List<String> =
        fields
            .filter { field ->
                val value = data.properties[field.name] ?: field.defaultValue
                !field.isDefault(value)
            }.map { it.name }
}

/**
 * Built-in component schemas. These mirror the engine's first-class
 * systems (rendering, light, camera, physics, audio, animation, script)
 * with the property kinds the deep inspector exists for: curves for
 * falloff, gradients for tint, colours, ranges, asset/entity refs.
 * Gameplay logic itself stays in Rotlang — a Script component only
 * references the `.rot` asset and its exposed parameters.
 */
public object ComponentSchemas {
    public val meshRenderer: ComponentSchema =
        ComponentSchema(
            name = "MeshRenderer",
            title = "Mesh Renderer",
            category = "Rendering",
            description = "Draws a mesh asset with a material.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "mesh",
                        "Mesh",
                        InspectorFieldKind.ASSET_REF,
                        PropertyValue.AssetRefValue(""),
                        assetKindHint = "mesh",
                    ),
                    ComponentFieldSchema(
                        "material",
                        "Material",
                        InspectorFieldKind.ASSET_REF,
                        PropertyValue.AssetRefValue(""),
                        assetKindHint = "material",
                    ),
                    ComponentFieldSchema(
                        "tint",
                        "Tint",
                        InspectorFieldKind.COLOR,
                        PropertyValue.ColorValue(0xFFFFFF),
                    ),
                    ComponentFieldSchema(
                        "tintGradient",
                        "Tint Gradient",
                        InspectorFieldKind.GRADIENT,
                        PropertyValue.StringValue(InspectorGradient.sunset().encode()),
                        group = "Appearance",
                    ),
                    ComponentFieldSchema(
                        "roughness",
                        "Roughness",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.55),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                        group = "Appearance",
                    ),
                    ComponentFieldSchema(
                        "metallic",
                        "Metallic",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.0),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                        group = "Appearance",
                    ),
                    ComponentFieldSchema(
                        "castShadows",
                        "Cast Shadows",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(true),
                        group = "Shadows",
                    ),
                    ComponentFieldSchema(
                        "receiveShadows",
                        "Receive Shadows",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(true),
                        group = "Shadows",
                    ),
                    ComponentFieldSchema(
                        "renderLayer",
                        "Render Layer",
                        InspectorFieldKind.INT,
                        PropertyValue.IntValue(0),
                        group = "Shadows",
                        advanced = true,
                    ),
                ),
        )

    public val light: ComponentSchema =
        ComponentSchema(
            name = "Light",
            title = "Light",
            category = "Rendering",
            description = "Directional, point or spot light.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "kind",
                        "Kind",
                        InspectorFieldKind.ENUM,
                        PropertyValue.EnumValue("Directional"),
                        enumOptions = listOf("Directional", "Point", "Spot", "Area"),
                    ),
                    ComponentFieldSchema(
                        "color",
                        "Colour",
                        InspectorFieldKind.COLOR,
                        PropertyValue.ColorValue(0xFFF2D9),
                    ),
                    ComponentFieldSchema(
                        "intensity",
                        "Intensity",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(1.0),
                        rangeMin = 0f,
                        rangeMax = 10f,
                        step = 0.05f,
                    ),
                    ComponentFieldSchema(
                        "range",
                        "Range",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(12.0),
                    ),
                    ComponentFieldSchema(
                        "falloffCurve",
                        "Falloff Curve",
                        InspectorFieldKind.CURVE,
                        PropertyValue.StringValue(InspectorCurve.easeInOut().encode()),
                        group = "Falloff",
                    ),
                    ComponentFieldSchema(
                        "shadows",
                        "Shadows",
                        InspectorFieldKind.ENUM,
                        PropertyValue.EnumValue("Soft"),
                        enumOptions = listOf("None", "Hard", "Soft"),
                        group = "Shadows",
                    ),
                    ComponentFieldSchema(
                        "shadowBias",
                        "Shadow Bias",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(0.0005),
                        group = "Shadows",
                        advanced = true,
                    ),
                ),
        )

    public val camera: ComponentSchema =
        ComponentSchema(
            name = "Camera",
            title = "Camera",
            category = "Rendering",
            description = "Scene camera with lens and post settings.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "fovDegrees",
                        "Field of View",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(60.0),
                        rangeMin = 10f,
                        rangeMax = 140f,
                        step = 0.5f,
                    ),
                    ComponentFieldSchema(
                        "nearPlane",
                        "Near Plane",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(0.1),
                    ),
                    ComponentFieldSchema(
                        "farPlane",
                        "Far Plane",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(500.0),
                    ),
                    ComponentFieldSchema(
                        "clearColor",
                        "Clear Colour",
                        InspectorFieldKind.COLOR,
                        PropertyValue.ColorValue(0x101318),
                    ),
                    ComponentFieldSchema(
                        "exposureCurve",
                        "Exposure Curve",
                        InspectorFieldKind.CURVE,
                        PropertyValue.StringValue(InspectorCurve.linear().encode()),
                        group = "Post",
                    ),
                    ComponentFieldSchema(
                        "vignette",
                        "Vignette",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.25),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                        group = "Post",
                    ),
                ),
        )

    public val rigidBody: ComponentSchema =
        ComponentSchema(
            name = "RigidBody",
            title = "Rigid Body",
            category = "Physics",
            description = "Deterministic rigid-body simulation.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "mass",
                        "Mass (kg)",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(1.0),
                    ),
                    ComponentFieldSchema(
                        "bodyType",
                        "Body Type",
                        InspectorFieldKind.ENUM,
                        PropertyValue.EnumValue("Dynamic"),
                        enumOptions = listOf("Dynamic", "Kinematic", "Static"),
                    ),
                    ComponentFieldSchema(
                        "linearDamping",
                        "Linear Damping",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.05),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                    ),
                    ComponentFieldSchema(
                        "angularDamping",
                        "Angular Damping",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.1),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                    ),
                    ComponentFieldSchema(
                        "useGravity",
                        "Use Gravity",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(true),
                    ),
                    ComponentFieldSchema(
                        "collisionLayers",
                        "Collision Layers",
                        InspectorFieldKind.FLAGS,
                        PropertyValue.IntValue(1),
                        enumOptions = listOf("World", "Player", "Enemy", "Pickup", "Trigger", "Debris"),
                        group = "Collision",
                    ),
                ),
        )

    public val collider: ComponentSchema =
        ComponentSchema(
            name = "Collider",
            title = "Collider",
            category = "Physics",
            description = "Collision shape for physics and triggers.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "shape",
                        "Shape",
                        InspectorFieldKind.ENUM,
                        PropertyValue.EnumValue("Box"),
                        enumOptions = listOf("Box", "Sphere", "Capsule", "Mesh", "Heightfield"),
                    ),
                    ComponentFieldSchema(
                        "size",
                        "Size",
                        InspectorFieldKind.VECTOR3,
                        PropertyValue.Vec3Value(1f, 1f, 1f),
                    ),
                    ComponentFieldSchema(
                        "isTrigger",
                        "Is Trigger",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(false),
                    ),
                    ComponentFieldSchema(
                        "friction",
                        "Friction",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.6),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                        group = "Material",
                    ),
                    ComponentFieldSchema(
                        "bounciness",
                        "Bounciness",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.1),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                        group = "Material",
                    ),
                ),
        )

    public val audioSource: ComponentSchema =
        ComponentSchema(
            name = "AudioSource",
            title = "Audio Source",
            category = "Audio",
            description = "Positional audio emitter.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "clip",
                        "Clip",
                        InspectorFieldKind.ASSET_REF,
                        PropertyValue.AssetRefValue(""),
                        assetKindHint = "audio",
                    ),
                    ComponentFieldSchema(
                        "volume",
                        "Volume",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(0.8),
                        rangeMin = 0f,
                        rangeMax = 1f,
                        step = 0.01f,
                    ),
                    ComponentFieldSchema(
                        "pitch",
                        "Pitch",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(1.0),
                        rangeMin = 0.25f,
                        rangeMax = 3f,
                        step = 0.01f,
                    ),
                    ComponentFieldSchema(
                        "loop",
                        "Loop",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(false),
                    ),
                    ComponentFieldSchema(
                        "volumeCurve",
                        "Distance Volume",
                        InspectorFieldKind.CURVE,
                        PropertyValue.StringValue(InspectorCurve.easeInOut().encode()),
                        group = "Spatial",
                    ),
                    ComponentFieldSchema(
                        "maxDistance",
                        "Max Distance",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(30.0),
                        group = "Spatial",
                    ),
                ),
        )

    public val script: ComponentSchema =
        ComponentSchema(
            name = "Script",
            title = "Rotlang Script",
            category = "Gameplay",
            description = "Game logic in Rotlang; parameters are exposed fields.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "source",
                        "Source",
                        InspectorFieldKind.ASSET_REF,
                        PropertyValue.AssetRefValue(""),
                        assetKindHint = "script",
                    ),
                    ComponentFieldSchema(
                        "enabled",
                        "Enabled",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(true),
                    ),
                    ComponentFieldSchema(
                        "target",
                        "Target Entity",
                        InspectorFieldKind.ENTITY_REF,
                        PropertyValue.StringValue(""),
                    ),
                    ComponentFieldSchema(
                        "speed",
                        "Speed",
                        InspectorFieldKind.FLOAT,
                        PropertyValue.FloatValue(4.0),
                        group = "Parameters",
                    ),
                    ComponentFieldSchema(
                        "health",
                        "Health",
                        InspectorFieldKind.INT,
                        PropertyValue.IntValue(100),
                        group = "Parameters",
                    ),
                ),
        )

    public val animation: ComponentSchema =
        ComponentSchema(
            name = "Animation",
            title = "Animation",
            category = "Gameplay",
            description = "Clip playback with blend curves.",
            fields =
                listOf(
                    ComponentFieldSchema(
                        "clip",
                        "Clip",
                        InspectorFieldKind.ASSET_REF,
                        PropertyValue.AssetRefValue(""),
                        assetKindHint = "animation",
                    ),
                    ComponentFieldSchema(
                        "speed",
                        "Speed",
                        InspectorFieldKind.RANGE,
                        PropertyValue.FloatValue(1.0),
                        rangeMin = 0f,
                        rangeMax = 3f,
                        step = 0.05f,
                    ),
                    ComponentFieldSchema(
                        "blendCurve",
                        "Blend Curve",
                        InspectorFieldKind.CURVE,
                        PropertyValue.StringValue(InspectorCurve.easeInOut().encode()),
                    ),
                    ComponentFieldSchema(
                        "loop",
                        "Loop",
                        InspectorFieldKind.BOOL,
                        PropertyValue.BoolValue(true),
                    ),
                ),
        )

    public val all: List<ComponentSchema> =
        listOf(
            meshRenderer,
            light,
            camera,
            rigidBody,
            collider,
            audioSource,
            script,
            animation,
        )

    public fun byName(name: String): ComponentSchema? = all.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** Schemas grouped by category, declaration order (Add Component menu). */
    public fun byCategory(): List<Pair<String, List<ComponentSchema>>> = all.groupBy { it.category }.entries.map { it.key to it.value }

    /** Fuzzy-ish menu search over title, name and category. */
    public fun search(query: String): List<ComponentSchema> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return all
        return all.filter { schema ->
            needle in schema.title.lowercase() ||
                needle in schema.name.lowercase() ||
                needle in schema.category.lowercase() ||
                schema.fields.any { needle in it.label.lowercase() }
        }
    }
}

/**
 * Components attached to scene nodes, keyed by node identity so renames
 * (which replace the node object in the session model) are handled by
 * [transfer] and selection changes never lose data. The store is the
 * document side; the ECS attaches runtime components from the same data.
 */
public class EntityComponentStore {
    private val byNode = IdentityHashMap<SceneNode, MutableMap<String, ComponentData>>()

    public fun componentsOf(node: SceneNode): List<ComponentData> = byNode[node]?.values?.toList() ?: emptyList()

    public fun component(
        node: SceneNode,
        componentName: String,
    ): ComponentData? = byNode[node]?.get(componentName)

    public fun hasComponent(
        node: SceneNode,
        componentName: String,
    ): Boolean = component(node, componentName) != null

    /** Attaches [data] (normalised against its schema when known). */
    public fun attach(
        node: SceneNode,
        data: ComponentData,
    ): ComponentData {
        val schema = ComponentSchemas.byName(data.name)
        val stored = schema?.normalise(data) ?: data
        byNode.getOrPut(node) { LinkedHashMap() }[stored.name] = stored
        return stored
    }

    public fun detach(
        node: SceneNode,
        componentName: String,
    ): ComponentData? {
        val removed = byNode[node]?.remove(componentName)
        if (byNode[node]?.isEmpty() == true) byNode.remove(node)
        return removed
    }

    public fun setProperty(
        node: SceneNode,
        componentName: String,
        fieldName: String,
        value: PropertyValue,
    ): ComponentData {
        val schema =
            ComponentSchemas.byName(componentName)
                ?: throw IllegalArgumentException("unknown component '$componentName'")
        val field =
            schema.field(fieldName)
                ?: throw IllegalArgumentException("component '$componentName' has no field '$fieldName'")
        val current = component(node, componentName) ?: schema.defaultData()
        val updated = current.withProperty(fieldName, field.coerce(value))
        byNode.getOrPut(node) { LinkedHashMap() }[componentName] = updated
        return updated
    }

    public fun property(
        node: SceneNode,
        componentName: String,
        fieldName: String,
    ): PropertyValue? {
        val schema = ComponentSchemas.byName(componentName) ?: return null
        val field = schema.field(fieldName) ?: return null
        return component(node, componentName)?.properties?.get(fieldName) ?: field.defaultValue
    }

    /** Moves components when a rename replaces the node object. */
    public fun transfer(
        from: SceneNode,
        to: SceneNode,
    ) {
        val moved = byNode.remove(from) ?: return
        byNode[to] = moved
    }

    /** Drops entries for nodes no longer in [alive] (scene reload). */
    public fun retainNodes(alive: Collection<SceneNode>): Int {
        val aliveSet = IdentityHashMap<SceneNode, Boolean>()
        for (node in alive) aliveSet[node] = true
        val doomed = byNode.keys.filter { it !in aliveSet }
        for (node in doomed) byNode.remove(node)
        return doomed.size
    }

    public fun nodeCount(): Int = byNode.size

    public fun totalComponents(): Int = byNode.values.sumOf { it.size }

    /**
     * Text encoding keyed by node path (`Root/Player`), for the scene
     * sidecar: one `path|Component|field=value` line per property that
     * differs from default, sorted for stable diffs.
     */
    public fun encode(paths: Map<SceneNode, String>): String {
        val lines = mutableListOf<String>()
        for ((node, components) in byNode) {
            val path = paths[node] ?: continue
            for (component in components.values) {
                val schema = ComponentSchemas.byName(component.name)
                for ((fieldName, value) in component.properties.entries.sortedBy { it.key }) {
                    val isDefault = schema?.field(fieldName)?.isDefault(value) ?: false
                    if (!isDefault) {
                        lines.add("$path|${component.name}|$fieldName=${value.encode()}")
                    }
                }
                if (schema != null && schema.overriddenFields(component).isEmpty()) {
                    lines.add("$path|${component.name}|@present")
                }
            }
        }
        return lines.sorted().joinToString("\n")
    }

    /** Applies [encode] output onto nodes resolved by path. */
    public fun decode(
        text: String,
        resolve: (String) -> SceneNode?,
    ): List<String> {
        val warnings = mutableListOf<String>()
        for ((index, rawLine) in text.lines().withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split('|')
            if (parts.size != 3) {
                warnings.add("line ${index + 1}: expected path|Component|field=value")
                continue
            }
            val node = resolve(parts[0])
            if (node == null) {
                warnings.add("line ${index + 1}: no node at '${parts[0]}'")
                continue
            }
            val schema = ComponentSchemas.byName(parts[1])
            if (schema == null) {
                warnings.add("line ${index + 1}: unknown component '${parts[1]}'")
                continue
            }
            if (parts[2] == "@present") {
                if (!hasComponent(node, schema.name)) attach(node, schema.defaultData())
                continue
            }
            val eq = parts[2].indexOf('=')
            if (eq <= 0) {
                warnings.add("line ${index + 1}: malformed assignment '${parts[2]}'")
                continue
            }
            try {
                val value = PropertyValue.decode(parts[2].substring(eq + 1))
                setProperty(node, schema.name, parts[2].substring(0, eq), value)
            } catch (e: IllegalArgumentException) {
                warnings.add("line ${index + 1}: ${e.message}")
            }
        }
        return warnings
    }
}

/** Undoable attach of one component to one node. */
public class AttachComponentCommand(
    private val store: EntityComponentStore,
    private val node: SceneNode,
    private val data: ComponentData,
) : EditorCommand {
    override val label: String = "Add ${data.name} to '${node.name}'"
    private var previous: ComponentData? = null

    override fun execute() {
        previous = store.component(node, data.name)
        store.attach(node, data)
    }

    override fun undo() {
        val before = previous
        if (before == null) store.detach(node, data.name) else store.attach(node, before)
    }
}

/** Undoable detach of one component from one node. */
public class DetachComponentCommand(
    private val store: EntityComponentStore,
    private val node: SceneNode,
    private val componentName: String,
) : EditorCommand {
    override val label: String = "Remove $componentName from '${node.name}'"
    private var removed: ComponentData? = null

    override fun execute() {
        removed = store.detach(node, componentName)
    }

    override fun undo() {
        removed?.let { store.attach(node, it) }
    }
}

/**
 * Undoable property edit across one or more nodes (multi-edit): every
 * node's previous value is captured, so one undo restores all of them.
 * Nodes missing the component get it attached with defaults first.
 */
public class SetComponentPropertyCommand(
    private val store: EntityComponentStore,
    private val nodes: List<SceneNode>,
    private val componentName: String,
    private val fieldName: String,
    private val newValue: PropertyValue,
) : EditorCommand {
    override val label: String =
        "Set $componentName.$fieldName" +
            if (nodes.size == 1) " on '${nodes.first().name}'" else " on ${nodes.size} entities"

    private var previous: List<Pair<SceneNode, ComponentData?>> = emptyList()

    init {
        require(nodes.isNotEmpty()) { "property edit needs at least one node" }
    }

    override fun execute() {
        previous = nodes.map { node -> node to store.component(node, componentName) }
        for (node in nodes) {
            store.setProperty(node, componentName, fieldName, newValue)
        }
    }

    override fun undo() {
        for ((node, before) in previous) {
            if (before == null) {
                store.detach(node, componentName)
            } else {
                store.attach(node, before)
            }
        }
    }
}

/** One inspector row: a field plus its value across the selection. */
public data class BoundField(
    public val componentName: String,
    public val schema: ComponentFieldSchema,
    public val values: List<PropertyValue>,
    public val presentOnAll: Boolean,
) {
    public val mixed: Boolean get() = values.distinct().size > 1
    public val value: PropertyValue get() = values.first()
    public val isOverridden: Boolean get() = values.any { !schema.isDefault(it) }
    public val displayValue: String
        get() = if (mixed) "Mixed" else schema.display(value)
}

/** One component section of the bound inspector. */
public data class BoundComponent(
    public val schema: ComponentSchema,
    public val fields: List<BoundField>,
    public val presentCount: Int,
    public val selectionCount: Int,
) {
    public val presentOnAll: Boolean get() = presentCount == selectionCount
    public val overriddenCount: Int get() = fields.count { it.isOverridden }
}

/**
 * Read model + edit facade the DeepInspector panel binds to: resolves
 * the current selection against the store, groups fields, applies edits
 * through the session command stack, and emits the Rotlang snippet that
 * reproduces the entity's components (one path: Studio and code agree).
 */
public class EntityInspectorBinding(
    public val store: EntityComponentStore,
    private val commands: CommandStack,
) {
    public var query: String = ""
    public var showAdvanced: Boolean = false

    /** Component sections present on at least one selected node. */
    public fun sections(selection: List<SceneNode>): List<BoundComponent> {
        if (selection.isEmpty()) return emptyList()
        val presentNames = LinkedHashSet<String>()
        for (node in selection) {
            for (component in store.componentsOf(node)) presentNames.add(component.name)
        }
        val needle = query.trim().lowercase()
        return ComponentSchemas.all
            .filter { it.name in presentNames }
            .map { schema ->
                val fields =
                    schema.fields
                        .filter { field -> showAdvanced || !field.advanced }
                        .filter { field ->
                            needle.isEmpty() ||
                                needle in field.label.lowercase() ||
                                needle in schema.title.lowercase()
                        }.map { field ->
                            BoundField(
                                componentName = schema.name,
                                schema = field,
                                values =
                                    selection.map { node ->
                                        store.property(node, schema.name, field.name)
                                            ?: field.defaultValue
                                    },
                                presentOnAll = selection.all { store.hasComponent(it, schema.name) },
                            )
                        }
                BoundComponent(
                    schema = schema,
                    fields = fields,
                    presentCount = selection.count { store.hasComponent(it, schema.name) },
                    selectionCount = selection.size,
                )
            }.filter { it.fields.isNotEmpty() || needle.isEmpty() }
    }

    /** Components that can still be added to every selected node. */
    public fun addableComponents(selection: List<SceneNode>): List<ComponentSchema> =
        ComponentSchemas.all.filter { schema ->
            selection.isNotEmpty() &&
                selection.any { !store.hasComponent(it, schema.name) }
        }

    public fun addComponent(
        selection: List<SceneNode>,
        componentName: String,
    ): String {
        val schema =
            ComponentSchemas.byName(componentName)
                ?: throw IllegalArgumentException("unknown component '$componentName'")
        val targets = selection.filter { !store.hasComponent(it, schema.name) }
        require(targets.isNotEmpty()) { "${schema.title} is already on the selection" }
        val command: EditorCommand =
            if (targets.size == 1) {
                AttachComponentCommand(store, targets.first(), schema.defaultData())
            } else {
                CompositeCommand(
                    "Add ${schema.name} to ${targets.size} entities",
                    targets.map { AttachComponentCommand(store, it, schema.defaultData()) },
                )
            }
        return commands.execute(command)
    }

    public fun removeComponent(
        selection: List<SceneNode>,
        componentName: String,
    ): String {
        val targets = selection.filter { store.hasComponent(it, componentName) }
        require(targets.isNotEmpty()) { "no selected entity has $componentName" }
        val command: EditorCommand =
            if (targets.size == 1) {
                DetachComponentCommand(store, targets.first(), componentName)
            } else {
                CompositeCommand(
                    "Remove $componentName from ${targets.size} entities",
                    targets.map { DetachComponentCommand(store, it, componentName) },
                )
            }
        return commands.execute(command)
    }

    /** Applies one field edit to the whole selection (one undo step). */
    public fun setField(
        selection: List<SceneNode>,
        componentName: String,
        fieldName: String,
        value: PropertyValue,
    ): String {
        val schema =
            ComponentSchemas.byName(componentName)
                ?: throw IllegalArgumentException("unknown component '$componentName'")
        val field =
            schema.field(fieldName)
                ?: throw IllegalArgumentException("component '$componentName' has no field '$fieldName'")
        return commands.execute(
            SetComponentPropertyCommand(
                store,
                selection,
                componentName,
                fieldName,
                field.coerce(value),
            ),
        )
    }

    /** Text-field edit: parse + coerce + apply, errors name the field. */
    public fun setFieldFromText(
        selection: List<SceneNode>,
        componentName: String,
        fieldName: String,
        text: String,
    ): String {
        val schema =
            ComponentSchemas.byName(componentName)
                ?: throw IllegalArgumentException("unknown component '$componentName'")
        val field =
            schema.field(fieldName)
                ?: throw IllegalArgumentException("component '$componentName' has no field '$fieldName'")
        return setField(selection, componentName, fieldName, field.parseText(text))
    }

    /** Resets one field to its schema default across the selection. */
    public fun resetField(
        selection: List<SceneNode>,
        componentName: String,
        fieldName: String,
    ): String {
        val schema =
            ComponentSchemas.byName(componentName)
                ?: throw IllegalArgumentException("unknown component '$componentName'")
        val field =
            schema.field(fieldName)
                ?: throw IllegalArgumentException("component '$componentName' has no field '$fieldName'")
        return setField(selection, componentName, fieldName, field.defaultValue)
    }

    /** Curve value of a field on the primary node (deep editor binding). */
    public fun curveField(
        node: SceneNode,
        componentName: String,
        fieldName: String,
    ): InspectorCurve {
        val value = store.property(node, componentName, fieldName)
        return if (value is PropertyValue.StringValue) {
            runCatching { InspectorCurve.decode(value.value) }.getOrDefault(InspectorCurve.easeInOut())
        } else {
            InspectorCurve.easeInOut()
        }
    }

    public fun gradientField(
        node: SceneNode,
        componentName: String,
        fieldName: String,
    ): InspectorGradient {
        val value = store.property(node, componentName, fieldName)
        return if (value is PropertyValue.StringValue) {
            runCatching { InspectorGradient.decode(value.value) }
                .getOrDefault(InspectorGradient.sunset())
        } else {
            InspectorGradient.sunset()
        }
    }

    public fun colorField(
        node: SceneNode,
        componentName: String,
        fieldName: String,
    ): Rgba {
        val value = store.property(node, componentName, fieldName)
        return if (value is PropertyValue.ColorValue) {
            ColorMath.fromHex("#" + (value.rgb and 0xFFFFFF).toString(16).padStart(6, '0'))
        } else {
            Rgba.WHITE
        }
    }

    /**
     * Rotlang that reproduces [node]'s components, e.g.
     * `entity("Sun").light { intensity = 2.5 }`. Only overridden fields
     * are emitted; defaults stay implicit, like the scene DSL.
     */
    public fun rotlangFor(node: SceneNode): String {
        val components = store.componentsOf(node)
        if (components.isEmpty()) return "// '${node.name}' has no components yet"
        return buildString {
            for (component in components) {
                val schema = ComponentSchemas.byName(component.name) ?: continue
                val overridden = schema.overriddenFields(component)
                append("entity(\"").append(node.name).append("\").")
                append(component.name.replaceFirstChar { it.lowercase() }).append(" {\n")
                if (overridden.isEmpty()) {
                    append("    // all defaults\n")
                }
                for (fieldName in overridden) {
                    val field = schema.field(fieldName) ?: continue
                    val value = component.properties[fieldName] ?: continue
                    append("    ").append(fieldName).append(" = ")
                    append(rotlangLiteral(field, value)).append("\n")
                }
                append("}\n")
            }
        }.trimEnd()
    }

    private fun rotlangLiteral(
        field: ComponentFieldSchema,
        value: PropertyValue,
    ): String =
        when (value) {
            is PropertyValue.BoolValue -> value.value.toString()
            is PropertyValue.IntValue -> value.value.toString()
            is PropertyValue.FloatValue -> formatInspectorNumber(value.value)
            is PropertyValue.StringValue -> "\"${value.value.replace("\"", "\\\"")}\""
            is PropertyValue.Vec3Value ->
                "vec3(${formatInspectorNumber(value.x.toDouble())}, " +
                    "${formatInspectorNumber(value.y.toDouble())}, " +
                    "${formatInspectorNumber(value.z.toDouble())})"
            is PropertyValue.ColorValue -> "color(\"${field.display(value)}\")"
            is PropertyValue.AssetRefValue -> "asset(\"${value.path}\")"
            is PropertyValue.EnumValue -> value.entry
        }

    /** Copies one component's values onto other nodes (paste values). */
    public fun copyComponentTo(
        source: SceneNode,
        targets: List<SceneNode>,
        componentName: String,
    ): String {
        val data =
            store.component(source, componentName)
                ?: throw IllegalArgumentException("'${source.name}' has no $componentName to copy")
        val command: EditorCommand =
            if (targets.size == 1) {
                AttachComponentCommand(store, targets.first(), data)
            } else {
                CompositeCommand(
                    "Paste $componentName values on ${targets.size} entities",
                    targets.map { AttachComponentCommand(store, it, data) },
                )
            }
        return commands.execute(command)
    }
}

/** Derived readouts for the inspector header (real node, real numbers). */
public data class EntityReadout(
    public val name: String,
    public val path: String,
    public val childCount: Int,
    public val descendantCount: Int,
    public val depth: Int,
    public val entityLabel: String,
    public val worldPositionText: String,
    public val localScaleText: String,
    public val componentCount: Int,
    public val overriddenFieldCount: Int,
) {
    public companion object {
        public fun of(
            node: SceneNode,
            path: String,
            store: EntityComponentStore,
        ): EntityReadout {
            var descendants = 0
            node.walk { _, depth -> if (depth > 0) descendants++ }
            var depth = 0
            var cursor = node.parent
            while (cursor != null) {
                depth++
                cursor = cursor.parent
            }
            val world = node.worldPosition()
            val scale = node.localTransform.scale
            val components = store.componentsOf(node)
            return EntityReadout(
                name = node.name,
                path = path,
                childCount = node.children.size,
                descendantCount = descendants,
                depth = depth,
                entityLabel = node.entity?.toString() ?: "no ECS entity",
                worldPositionText =
                    "(${formatInspectorNumber(world.x.toDouble())}, " +
                        "${formatInspectorNumber(world.y.toDouble())}, " +
                        "${formatInspectorNumber(world.z.toDouble())})",
                localScaleText =
                    "(${formatInspectorNumber(scale.x.toDouble())}, " +
                        "${formatInspectorNumber(scale.y.toDouble())}, " +
                        "${formatInspectorNumber(scale.z.toDouble())})",
                componentCount = components.size,
                overriddenFieldCount =
                    components.sumOf { component ->
                        ComponentSchemas
                            .byName(component.name)
                            ?.overriddenFields(component)
                            ?.size ?: 0
                    },
            )
        }
    }
}
