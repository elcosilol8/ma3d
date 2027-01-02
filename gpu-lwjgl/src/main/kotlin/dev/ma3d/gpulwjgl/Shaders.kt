package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.ShaderStage

/**
 * Embedded GLSL for the native backend plus the small tooling around it:
 * a define-injecting preprocessor and a declaration reflector used to
 * validate uniform wiring before a program ever reaches the driver.
 *
 * All shaders target GLSL 330 core (OpenGL 3.3), the module's baseline.
 * The PBR fragment shader implements the same metallic-roughness model as
 * render-pbr's CPU evaluator (GGX distribution, Smith geometry, Schlick
 * Fresnel, hemispheric ambient) so CPU and GPU images agree in spirit and
 * can be diffed in tests.
 */
public object GlslShaders {
    public const val VERSION_LINE: String = "#version 330 core"

    public val PBR_VERTEX: String =
        """
        #version 330 core
        layout(location = 0) in vec3 aPosition;
        layout(location = 1) in vec3 aNormal;
        layout(location = 2) in vec2 aUv;
        layout(location = 3) in vec3 aTangent;
        layout(location = 4) in vec4 aColor;

        uniform mat4 uModel;
        uniform mat4 uView;
        uniform mat4 uProjection;
        uniform mat3 uNormalMatrix;

        out vec3 vWorldPos;
        out vec3 vNormal;
        out vec2 vUv;
        out vec4 vColor;

        void main() {
            vec4 world = uModel * vec4(aPosition, 1.0);
            vWorldPos = world.xyz;
            vNormal = normalize(uNormalMatrix * aNormal);
            vUv = aUv;
            vColor = aColor;
            gl_Position = uProjection * uView * world;
        }
        """.trimIndent()

    public val PBR_FRAGMENT: String =
        """
        #version 330 core
        in vec3 vWorldPos;
        in vec3 vNormal;
        in vec2 vUv;
        in vec4 vColor;

        uniform vec3 uCameraPos;
        uniform vec4 uAlbedo;
        uniform float uMetallic;
        uniform float uRoughness;
        uniform vec3 uEmissive;
        uniform sampler2D uAlbedoMap;
        uniform int uUseAlbedoMap;

        uniform vec3 uLightDir[4];
        uniform vec3 uLightColor[4];
        uniform int uLightCount;
        // Punctual lights (GL path cap 16; Vulkan clustered path takes
        // 256): positionRadius, colorIntensity, spotDirCosOuter,
        // spotCosInnerPad — same records as the clustered SSBO.
        uniform vec4 uPunctualPosRadius[16];
        uniform vec4 uPunctualColorIntensity[16];
        uniform vec4 uPunctualSpotDir[16];
        uniform vec4 uPunctualParams[16];
        uniform int uPunctualCount;
        uniform vec3 uSkyColor;
        uniform vec3 uGroundColor;
        uniform float uAmbientIntensity;
        uniform float uExposure;
        // Cascaded shadow maps for directional light 0 (wave 7),
        // mirroring the Vulkan fragment: cascade by view depth,
        // 3x3 PCF, slope-scaled bias, blend into the next cascade.
        uniform sampler2D uShadowAtlas;
        uniform mat4 uCascadeViewProjection[4];
        uniform vec4 uCascadeUvRect[4];
        uniform vec4 uCascadeSplits;
        uniform vec4 uShadowParams;
        uniform float uShadowNormalOffset;
        uniform int uShadowEnabled;
        uniform mat4 uView;

        layout(location = 0) out vec4 fragColor;

        const float PI = 3.14159265359;

        float distributionGgx(vec3 n, vec3 h, float roughness) {
            float a = roughness * roughness;
            float a2 = a * a;
            float ndh = max(dot(n, h), 0.0);
            float denom = ndh * ndh * (a2 - 1.0) + 1.0;
            return a2 / (PI * denom * denom);
        }

        float geometrySchlick(float ndv, float roughness) {
            float r = roughness + 1.0;
            float k = (r * r) / 8.0;
            return ndv / (ndv * (1.0 - k) + k);
        }

        float geometrySmith(vec3 n, vec3 v, vec3 l, float roughness) {
            return geometrySchlick(max(dot(n, v), 0.0), roughness) *
                   geometrySchlick(max(dot(n, l), 0.0), roughness);
        }

        vec3 fresnelSchlick(float cosTheta, vec3 f0) {
            return f0 + (1.0 - f0) * pow(clamp(1.0 - cosTheta, 0.0, 1.0), 5.0);
        }

        vec3 aces(vec3 x) {
            return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
        }

        vec3 linearToSrgb(vec3 c) {
            return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055,
                       step(vec3(0.0031308), c));
        }

        float cascadeFactor(int cascade, vec3 worldPos, float bias) {
            vec4 clip = uCascadeViewProjection[cascade] * vec4(worldPos, 1.0);
            vec3 ndc = clip.xyz / max(clip.w, 0.0001);
            if (ndc.x < -1.0 || ndc.x > 1.0 || ndc.y < -1.0 || ndc.y > 1.0) {
                return 1.0;
            }
            vec4 rect = uCascadeUvRect[cascade];
            vec2 uv = rect.xy + (ndc.xy * 0.5 + 0.5) * rect.zw;
            float receiver = ndc.z * 0.5 + 0.5;
            float texel = uShadowParams.w;
            float lit = 0.0;
            for (int y = -1; y <= 1; y++) {
                for (int x = -1; x <= 1; x++) {
                    float sampled = texture(
                        uShadowAtlas, uv + vec2(float(x), float(y)) * texel).r;
                    lit += step(receiver - bias, sampled);
                }
            }
            return lit / 9.0;
        }

        float shadowFactor(vec3 worldPos, vec3 n, vec3 l) {
            if (uShadowEnabled == 0) return 1.0;
            float viewDepth = max(-(uView * vec4(worldPos, 1.0)).z, 0.0001);
            int cascade = 0;
            if (viewDepth > uCascadeSplits.x) cascade = 1;
            if (viewDepth > uCascadeSplits.y) cascade = 2;
            if (viewDepth > uCascadeSplits.z) cascade = 3;
            float ndl = clamp(dot(n, l), 0.0, 1.0);
            float bias = uShadowParams.y * (1.0 + uShadowParams.z * (1.0 - ndl));
            vec3 offsetPos = worldPos + n * uShadowNormalOffset * float(cascade + 1);
            float factor = cascadeFactor(cascade, offsetPos, bias);
            if (cascade < 3) {
                float cascadeStart = cascade == 0 ? 0.0 : uCascadeSplits[cascade - 1];
                float cascadeEnd = uCascadeSplits[cascade];
                float blendStart =
                    cascadeEnd - (cascadeEnd - cascadeStart) * uShadowParams.x;
                float w = clamp((viewDepth - blendStart) /
                                max(cascadeEnd - blendStart, 0.0001), 0.0, 1.0);
                vec3 nextPos = worldPos + n * uShadowNormalOffset * float(cascade + 2);
                factor = mix(factor, cascadeFactor(cascade + 1, nextPos, bias), w);
            }
            return factor;
        }

        void main() {
            vec4 base = uAlbedo * vColor;
            if (uUseAlbedoMap != 0) {
                base *= texture(uAlbedoMap, vUv);
            }
            vec3 albedo = base.rgb;
            float roughness = clamp(uRoughness, 0.05, 1.0);
            float metallic = clamp(uMetallic, 0.0, 1.0);
            vec3 n = normalize(vNormal);
            vec3 v = normalize(uCameraPos - vWorldPos);
            vec3 f0 = mix(vec3(0.04), albedo, metallic);

            vec3 lo = vec3(0.0);
            for (int i = 0; i < 4; i++) {
                if (i >= uLightCount) break;
                vec3 l = normalize(uLightDir[i]);
                vec3 h = normalize(v + l);
                float ndl = max(dot(n, l), 0.0);
                if (ndl <= 0.0) continue;
                float d = distributionGgx(n, h, roughness);
                float g = geometrySmith(n, v, l, roughness);
                vec3 f = fresnelSchlick(max(dot(h, v), 0.0), f0);
                vec3 specular = (d * g * f) / max(4.0 * max(dot(n, v), 0.0) * ndl, 0.0001);
                vec3 kd = (vec3(1.0) - f) * (1.0 - metallic);
                float shadow = i == 0 ? shadowFactor(vWorldPos, n, l) : 1.0;
                lo += (kd * albedo / PI + specular) * uLightColor[i] * ndl * shadow;
            }
            for (int i = 0; i < 16; i++) {
                if (i >= uPunctualCount) break;
                vec3 toLight = uPunctualPosRadius[i].xyz - vWorldPos;
                float distance = max(length(toLight), 0.01);
                float radius = max(uPunctualPosRadius[i].w, 0.01);
                if (distance > radius) continue;
                vec3 l = toLight / distance;
                float ndl = max(dot(n, l), 0.0);
                if (ndl <= 0.0) continue;
                float ratio = clamp(distance / radius, 0.0, 1.0);
                float window = 1.0 - ratio * ratio * ratio * ratio;
                float attenuation = window * window / (distance * distance);
                vec3 spotDir = uPunctualSpotDir[i].xyz;
                if (length(spotDir) > 0.5) {
                    float cosAngle = dot(spotDir, -l);
                    float cosOuter = uPunctualSpotDir[i].w;
                    float cosInner = uPunctualParams[i].x;
                    float t = clamp((cosAngle - cosOuter) /
                                    max(cosInner - cosOuter, 0.0001), 0.0, 1.0);
                    attenuation *= t * t * (3.0 - 2.0 * t);
                }
                vec3 radiance = uPunctualColorIntensity[i].rgb *
                                uPunctualColorIntensity[i].w * attenuation;
                vec3 h = normalize(v + l);
                float d = distributionGgx(n, h, roughness);
                float g = geometrySmith(n, v, l, roughness);
                vec3 f = fresnelSchlick(max(dot(h, v), 0.0), f0);
                vec3 specular = (d * g * f) / max(4.0 * max(dot(n, v), 0.0) * ndl, 0.0001);
                vec3 kd = (vec3(1.0) - f) * (1.0 - metallic);
                lo += (kd * albedo / PI + specular) * radiance * ndl;
            }

            float hemi = n.y * 0.5 + 0.5;
            vec3 ambientIrradiance = mix(uGroundColor, uSkyColor, hemi) * uAmbientIntensity;
            vec3 ambient = albedo * ambientIrradiance * (1.0 - metallic * 0.5)
                         + f0 * ambientIrradiance * pow(1.0 - roughness, 2.0);

            vec3 color = ambient + lo + uEmissive;
            color = aces(color * uExposure);
            fragColor = vec4(linearToSrgb(color), base.a);
        }
        """.trimIndent()

    public val UNLIT_VERTEX: String =
        """
        #version 330 core
        layout(location = 0) in vec3 aPosition;
        layout(location = 1) in vec3 aNormal;
        layout(location = 2) in vec2 aUv;
        layout(location = 3) in vec3 aTangent;
        layout(location = 4) in vec4 aColor;
        uniform mat4 uModel;
        uniform mat4 uView;
        uniform mat4 uProjection;
        out vec2 vUv;
        out vec4 vColor;
        void main() {
            vUv = aUv;
            vColor = aColor;
            gl_Position = uProjection * uView * uModel * vec4(aPosition, 1.0);
        }
        """.trimIndent()

    public val UNLIT_FRAGMENT: String =
        """
        #version 330 core
        in vec2 vUv;
        in vec4 vColor;
        uniform vec4 uAlbedo;
        uniform sampler2D uAlbedoMap;
        uniform int uUseAlbedoMap;
        layout(location = 0) out vec4 fragColor;
        void main() {
            vec4 base = uAlbedo * vColor;
            if (uUseAlbedoMap != 0) {
                base *= texture(uAlbedoMap, vUv);
            }
            fragColor = base;
        }
        """.trimIndent()

    /** Fullscreen triangle from gl_VertexID; no vertex buffer needed. */
    public val FULLSCREEN_VERTEX: String =
        """
        #version 330 core
        out vec2 vUv;
        void main() {
            vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
            vUv = pos;
            gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
        }
        """.trimIndent()

    /** Vertical gradient sky, drawn behind the scene with depth writes off. */
    public val SKY_FRAGMENT: String =
        """
        #version 330 core
        in vec2 vUv;
        uniform vec3 uSkyColor;
        uniform vec3 uGroundColor;
        uniform float uExposure;
        layout(location = 0) out vec4 fragColor;
        vec3 linearToSrgb(vec3 c) {
            return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055,
                       step(vec3(0.0031308), c));
        }
        void main() {
            float t = smoothstep(0.0, 1.0, vUv.y);
            vec3 color = mix(uGroundColor, uSkyColor, t) * uExposure;
            fragColor = vec4(linearToSrgb(clamp(color, 0.0, 1.0)), 1.0);
        }
        """.trimIndent()

    /** Depth visualization for debug captures: near = white, far = black. */
    public val DEPTH_FRAGMENT: String =
        """
        #version 330 core
        in vec2 vUv;
        uniform sampler2D uDepthMap;
        uniform float uNear;
        uniform float uFar;
        layout(location = 0) out vec4 fragColor;
        void main() {
            float depth = texture(uDepthMap, vUv).r;
            float ndc = depth * 2.0 - 1.0;
            float dist = (2.0 * uNear * uFar) / (uFar + uNear - ndc * (uFar - uNear));
            float shade = clamp(1.0 - (dist - uNear) / (uFar - uNear), 0.0, 1.0);
            fragColor = vec4(vec3(shade), 1.0);
        }
        """.trimIndent()

    /** Depth-only cascade rendering: model + cascade view-projection. */
    public val SHADOW_DEPTH_VERTEX: String =
        """
        #version 330 core
        layout(location = 0) in vec3 aPosition;
        uniform mat4 uModel;
        uniform mat4 uCascadeViewProjection;
        void main() {
            gl_Position = uCascadeViewProjection * uModel * vec4(aPosition, 1.0);
        }
        """.trimIndent()

    public val SHADOW_DEPTH_FRAGMENT: String =
        """
        #version 330 core
        layout(location = 0) out vec4 fragColor;
        void main() {
            // Depth-only FBO has no draw buffer; the output is
            // declared for shader validation and discarded.
            fragColor = vec4(0.0);
        }
        """.trimIndent()

    /**
     * Object-velocity prepass (wave 9, GL twin of the Vulkan MRT
     * prepass): current/previous clip positions per vertex, velocity
     * in UV space + depth01 + reactive in attachment 0, object id in
     * attachment 1. Background clears to reactive = 2 (the sentinel
     * the post merge reads), objects write reactive in [0, 1].
     */
    public val VELOCITY_PREPASS_VERTEX: String =
        """
        #version 330 core
        layout(location = 0) in vec3 aPosition;
        uniform mat4 uCurrentViewProjection;
        uniform mat4 uPreviousViewProjection;
        uniform mat4 uCurrentModel;
        uniform mat4 uPreviousModel;
        uniform vec4 uParams; // x: reactive, y: objectId, z: historyValid, w: unused
        out vec4 vCurrentClip;
        out vec4 vPreviousClip;
        out vec4 vParams;
        void main() {
            vec4 currentWorld = uCurrentModel * vec4(aPosition, 1.0);
            vec4 previousWorld = uPreviousModel * vec4(aPosition, 1.0);
            vCurrentClip = uCurrentViewProjection * currentWorld;
            vPreviousClip = uPreviousViewProjection * previousWorld;
            vParams = uParams;
            gl_Position = vCurrentClip;
        }
        """.trimIndent()

    public val VELOCITY_PREPASS_FRAGMENT: String =
        """
        #version 330 core
        in vec4 vCurrentClip;
        in vec4 vPreviousClip;
        in vec4 vParams;
        layout(location = 0) out vec4 outVelocity;
        layout(location = 1) out vec4 outObjectId;
        vec2 clipToUv(vec4 clip) {
            vec2 ndc = clip.xy / clip.w;
            return vec2(ndc.x * 0.5 + 0.5, 0.5 - ndc.y * 0.5);
        }
        void main() {
            bool historyValid = vParams.z > 0.5 && vPreviousClip.w > 1e-6;
            vec2 velocity = historyValid
                ? clipToUv(vCurrentClip) - clipToUv(vPreviousClip)
                : vec2(0.0);
            float depth01 = vCurrentClip.z / vCurrentClip.w * 0.5 + 0.5;
            float reactive = historyValid ? vParams.x : 1.0;
            outVelocity = vec4(velocity, depth01, reactive);
            outObjectId = vec4(vParams.y, 0.0, 0.0, 1.0);
        }
        """.trimIndent()

    @Suppress("CyclomaticComplexMethod") // exhaustive program/stage dispatch
    public fun sourceFor(
        program: BuiltinProgram,
        stage: ShaderStage,
    ): String =
        when (program) {
            BuiltinProgram.PBR ->
                when (stage) {
                    ShaderStage.VERTEX -> PBR_VERTEX
                    ShaderStage.FRAGMENT -> PBR_FRAGMENT
                    else -> throw IllegalArgumentException("PBR program has no $stage stage")
                }
            BuiltinProgram.UNLIT ->
                when (stage) {
                    ShaderStage.VERTEX -> UNLIT_VERTEX
                    ShaderStage.FRAGMENT -> UNLIT_FRAGMENT
                    else -> throw IllegalArgumentException("UNLIT program has no $stage stage")
                }
            BuiltinProgram.SKY ->
                when (stage) {
                    ShaderStage.VERTEX -> FULLSCREEN_VERTEX
                    ShaderStage.FRAGMENT -> SKY_FRAGMENT
                    else -> throw IllegalArgumentException("SKY program has no $stage stage")
                }
            BuiltinProgram.DEPTH_DEBUG ->
                when (stage) {
                    ShaderStage.VERTEX -> FULLSCREEN_VERTEX
                    ShaderStage.FRAGMENT -> DEPTH_FRAGMENT
                    else -> throw IllegalArgumentException("DEPTH_DEBUG program has no $stage stage")
                }
            BuiltinProgram.SHADOW_DEPTH ->
                when (stage) {
                    ShaderStage.VERTEX -> SHADOW_DEPTH_VERTEX
                    ShaderStage.FRAGMENT -> SHADOW_DEPTH_FRAGMENT
                    else -> throw IllegalArgumentException("SHADOW_DEPTH program has no $stage stage")
                }
            BuiltinProgram.VELOCITY_PREPASS ->
                when (stage) {
                    ShaderStage.VERTEX -> VELOCITY_PREPASS_VERTEX
                    ShaderStage.FRAGMENT -> VELOCITY_PREPASS_FRAGMENT
                    else -> throw IllegalArgumentException("VELOCITY_PREPASS program has no $stage stage")
                }
        }
}

public enum class BuiltinProgram {
    PBR,
    UNLIT,
    SKY,
    DEPTH_DEBUG,
    SHADOW_DEPTH,
    VELOCITY_PREPASS,
}

/**
 * Injects `#define`s after the `#version` line (GLSL requires version
 * first) and strips a UTF-8 BOM. Defines are sorted for determinism.
 */
public object GlslPreprocessor {
    public fun withDefines(
        source: String,
        defines: Map<String, String> = emptyMap(),
    ): String {
        val clean = source.removePrefix("\uFEFF")
        if (defines.isEmpty()) return clean
        val defineLines =
            defines.entries.sortedBy { it.key }.joinToString("\n") { (name, value) ->
                require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "invalid define name '$name'" }
                if (value.isEmpty()) "#define $name" else "#define $name $value"
            }
        val lines = clean.lines()
        val versionIndex = lines.indexOfFirst { it.trimStart().startsWith("#version") }
        return if (versionIndex >= 0) {
            (lines.take(versionIndex + 1) + defineLines + lines.drop(versionIndex + 1)).joinToString("\n")
        } else {
            "${GlslShaders.VERSION_LINE}\n$defineLines\n$clean"
        }
    }

    /** Ensures a `#version` line exists, prepending the 330 core default. */
    public fun ensureVersion(source: String): String {
        val clean = source.removePrefix("\uFEFF")
        val hasVersion = clean.lines().any { it.trimStart().startsWith("#version") }
        return if (hasVersion) clean else "${GlslShaders.VERSION_LINE}\n$clean"
    }

    public fun declaredVersion(source: String): GlVersion? {
        val line = source.lines().firstOrNull { it.trimStart().startsWith("#version") } ?: return null
        val number =
            Regex("""#version\s+(\d+)""")
                .find(line)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: return null
        return GlVersion(number / 100, (number % 100) / 10)
    }
}

public data class GlslUniformDecl(
    public val name: String,
    public val type: String,
    public val arraySize: Int = 1,
    public val location: Int? = null,
)

public data class GlslAttributeDecl(
    public val name: String,
    public val type: String,
    public val location: Int? = null,
)

public data class GlslReflection(
    public val uniforms: List<GlslUniformDecl>,
    public val attributes: List<GlslAttributeDecl>,
    public val outputs: List<String>,
) {
    public fun uniform(name: String): GlslUniformDecl? = uniforms.firstOrNull { it.name == name }

    public fun hasUniform(name: String): Boolean = uniform(name) != null

    /** Sampler uniforms, in declaration order: their texture unit order. */
    public val samplers: List<GlslUniformDecl>
        get() = uniforms.filter { it.type.startsWith("sampler") }
}

/**
 * Declaration-level GLSL reflection: parses `uniform`/`in`/`out`
 * declarations (with optional layout qualifiers and array sizes) without a
 * full parser. Enough to check that CPU-side uniform writes name uniforms
 * that exist, and to assign sampler units deterministically.
 */
public object GlslReflector {
    private val UNIFORM_REGEX: Regex =
        Regex(
            """(?:layout\s*\([^)]*\)\s*)?uniform\s+(\w+)\s+(\w+)\s*(?:\[\s*(\d+)\s*\])?\s*;""",
        )
    private val ATTRIBUTE_REGEX: Regex =
        Regex(
            """(?:layout\s*\(\s*location\s*=\s*(\d+)[^)]*\)\s*)?in\s+(\w+)\s+(\w+)\s*;""",
        )
    private val OUTPUT_REGEX: Regex =
        Regex(
            """(?:layout\s*\([^)]*\)\s*)?out\s+\w+\s+(\w+)\s*;""",
        )

    public fun reflect(source: String): GlslReflection {
        val stripped = stripComments(source)
        val uniforms =
            UNIFORM_REGEX
                .findAll(stripped)
                .map { match ->
                    GlslUniformDecl(
                        name = match.groupValues[2],
                        type = match.groupValues[1],
                        arraySize = match.groupValues[3].toIntOrNull() ?: 1,
                    )
                }.toList()
        val attributes =
            ATTRIBUTE_REGEX
                .findAll(stripped)
                .map { match ->
                    GlslAttributeDecl(
                        name = match.groupValues[3],
                        type = match.groupValues[2],
                        location = match.groupValues[1].toIntOrNull(),
                    )
                }.toList()
        val outputs = OUTPUT_REGEX.findAll(stripped).map { it.groupValues[1] }.toList()
        return GlslReflection(uniforms, attributes, outputs)
    }

    /** Merged reflection of a vertex+fragment pair (uniforms deduplicated). */
    public fun reflectProgram(
        vertexSource: String,
        fragmentSource: String,
    ): GlslReflection {
        val vertex = reflect(vertexSource)
        val fragment = reflect(fragmentSource)
        val uniforms = (vertex.uniforms + fragment.uniforms).distinctBy { it.name }
        return GlslReflection(uniforms, vertex.attributes, fragment.outputs)
    }

    public fun stripComments(source: String): String {
        val withoutBlock = source.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ")
        return withoutBlock.lines().joinToString("\n") { line ->
            val commentStart = line.indexOf("//")
            if (commentStart >= 0) line.substring(0, commentStart) else line
        }
    }

    /**
     * Static sanity checks that catch the mistakes a driver would reject
     * with a wall of text: missing version, missing main, duplicate uniform
     * names with different types, attributes without locations in 330 core.
     */
    public fun validate(
        source: String,
        stage: ShaderStage,
    ): List<String> {
        val problems = mutableListOf<String>()
        if (GlslPreprocessor.declaredVersion(source) == null) {
            problems.add("missing #version line")
        }
        if (!Regex("""void\s+main\s*\(""").containsMatchIn(source)) {
            problems.add("missing void main()")
        }
        val reflection = reflect(source)
        val byName = reflection.uniforms.groupBy { it.name }
        for ((name, decls) in byName) {
            if (decls.map { it.type }.distinct().size > 1) {
                problems.add("uniform '$name' declared with conflicting types ${decls.map { it.type }}")
            }
        }
        if (stage == ShaderStage.VERTEX) {
            for (attribute in reflection.attributes) {
                if (attribute.location == null) {
                    problems.add("vertex attribute '${attribute.name}' has no layout location")
                }
            }
            val locations = reflection.attributes.mapNotNull { it.location }
            if (locations.distinct().size != locations.size) {
                problems.add("duplicate vertex attribute locations: $locations")
            }
        }
        if (stage == ShaderStage.FRAGMENT && reflection.outputs.isEmpty()) {
            problems.add("fragment shader declares no output")
        }
        return problems
    }
}
