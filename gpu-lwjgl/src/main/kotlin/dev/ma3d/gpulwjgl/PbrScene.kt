package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.render.Mesh
import dev.ma3d.renderpbr.DirectionalLight
import dev.ma3d.renderpbr.HemisphereAmbient
import dev.ma3d.renderpbr.PbrMaterial
import dev.ma3d.renderpbr.PointLight
import dev.ma3d.renderpbr.SpotLight
import dev.ma3d.renderpbr.VelocityObjectKind
import kotlin.math.PI

/**
 * Scene description for the native PBR renderer: camera, lights, ambient
 * and mesh instances with materials. Deliberately a plain data model (the
 * ECS extraction layer can produce it later); the offscreen renderer and
 * the window presenter both consume it, and the demo scene built here is
 * what CI captures.
 */
public data class PbrCamera(
    public val position: Vec3 = Vec3(0f, 1.6f, 6f),
    public val target: Vec3 = Vec3(0f, 0.6f, 0f),
    public val up: Vec3 = Vec3.UP,
    public val fovYRadians: Float = (45.0 * PI / 180.0).toFloat(),
    public val near: Float = 0.1f,
    public val far: Float = 100f,
) {
    init {
        require(fovYRadians > 0f && fovYRadians < PI.toFloat()) { "fovY must be in (0, pi)" }
        require(near > 0f && far > near) { "require 0 < near < far" }
    }

    /** Right-handed look-at view matrix (camera looks down -Z). */
    public fun viewMatrix(): Mat4 {
        val forward = (target - position).normalized()
        val right = forward.cross(up).normalized()
        val trueUp = right.cross(forward)
        return Mat4.of(
            floatArrayOf(
                right.x,
                right.y,
                right.z,
                -right.dot(position),
                trueUp.x,
                trueUp.y,
                trueUp.z,
                -trueUp.dot(position),
                -forward.x,
                -forward.y,
                -forward.z,
                forward.dot(position),
                0f,
                0f,
                0f,
                1f,
            ),
        )
    }

    public fun projectionMatrix(aspect: Float): Mat4 = Mat4.perspective(fovYRadians, aspect, near, far)

    public fun viewProjection(aspect: Float): Mat4 = projectionMatrix(aspect) * viewMatrix()
}

public class PbrInstance(
    public val mesh: Mesh,
    public val material: PbrMaterial,
    public val modelMatrix: Mat4 = Mat4.IDENTITY,
    public val albedoMap: RgbaImage? = null,
    public val label: String = "",
    /**
     * Motion class for the TAA velocity prepass (wave 9). RIGID is the
     * safe default: the presenter tracks the previous model matrix per
     * instance index, so a scene rebuilt with moved instances produces
     * real object velocity; STATIC declares the matrix never changes.
     */
    public val velocityKind: VelocityObjectKind = VelocityObjectKind.RIGID,
    /** Reactive TAA weight 0..1 (1 = always fresh colour). */
    public val reactive: Float = 0f,
    /** Dynamic shadow caster: forces near-cascade redraws (CSM cache). */
    public val dynamicCaster: Boolean = false,
    /**
     * Virtual material id for VT feedback/streaming, -1 = not streamed
     * (the instance samples its uploaded albedo texture as before).
     */
    public val virtualMaterialId: Int = -1,
) {
    init {
        require(reactive in 0f..1f) { "reactive must be in [0, 1]" }
        require(virtualMaterialId >= -1) { "virtualMaterialId must be >= -1" }
    }

    public val triangleCount: Int
        get() = mesh.triangleCount
}

public class PbrScene(
    public val camera: PbrCamera = PbrCamera(),
    public val lights: List<DirectionalLight> = listOf(DirectionalLight(Vec3(0.5f, 1f, 0.35f))),
    public val ambient: HemisphereAmbient = HemisphereAmbient(),
    public val instances: List<PbrInstance> = emptyList(),
    public val clearColor: Color = Color(0.05f, 0.07f, 0.10f),
    public val exposure: Float = 1f,
    public val drawSky: Boolean = true,
    /** Punctual lights shaded through the clustered SSBO path (Vulkan). */
    public val pointLights: List<PointLight> = emptyList(),
    public val spotLights: List<SpotLight> = emptyList(),
) {
    init {
        require(lights.size <= MAX_LIGHTS) { "at most $MAX_LIGHTS directional lights, got ${lights.size}" }
        require(pointLights.size + spotLights.size <= VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS) {
            "at most ${VulkanShaderLayout.MAX_PUNCTUAL_LIGHTS} punctual lights, " +
                "got ${pointLights.size + spotLights.size}"
        }
        require(exposure > 0f) { "exposure must be positive" }
    }

    public val punctualLightCount: Int
        get() = pointLights.size + spotLights.size

    /** Punctual lights flattened for clustered assignment, points first. */
    public fun clusterLights(): List<ClusterLight> =
        pointLights.map { ClusterLight.fromPointLight(it) } +
            spotLights.map { ClusterLight.fromSpotLight(it) }

    public val totalTriangles: Int
        get() = instances.sumOf { it.triangleCount }

    public val totalVertices: Int
        get() = instances.sumOf { it.mesh.vertices.size }

    /**
     * Light uniforms flattened for glUniform3fv: directions and radiance
     * (color * intensity), padded to [MAX_LIGHTS] with zeros.
     */
    public fun packedLightDirections(): FloatArray {
        val out = FloatArray(MAX_LIGHTS * 3)
        lights.forEachIndexed { index, light ->
            val direction = light.directionToLight
            out[index * 3] = direction.x
            out[index * 3 + 1] = direction.y
            out[index * 3 + 2] = direction.z
        }
        return out
    }

    public fun packedLightColors(): FloatArray {
        val out = FloatArray(MAX_LIGHTS * 3)
        lights.forEachIndexed { index, light ->
            val radiance = light.radiance()
            out[index * 3] = radiance.x
            out[index * 3 + 1] = radiance.y
            out[index * 3 + 2] = radiance.z
        }
        return out
    }

    /** Punctual records for the GL uniform-array path (cap 16). */
    public fun packedPunctualArrays(): List<FloatArray> {
        val lights = clusterLights().take(GL_MAX_PUNCTUAL_LIGHTS)
        val posRadius = FloatArray(GL_MAX_PUNCTUAL_LIGHTS * 4)
        val colorIntensity = FloatArray(GL_MAX_PUNCTUAL_LIGHTS * 4)
        val spotDir = FloatArray(GL_MAX_PUNCTUAL_LIGHTS * 4)
        val params = FloatArray(GL_MAX_PUNCTUAL_LIGHTS * 4)
        lights.forEachIndexed { index, light ->
            posRadius[index * 4] = light.position.x
            posRadius[index * 4 + 1] = light.position.y
            posRadius[index * 4 + 2] = light.position.z
            posRadius[index * 4 + 3] = light.radius
            colorIntensity[index * 4] = light.color.r
            colorIntensity[index * 4 + 1] = light.color.g
            colorIntensity[index * 4 + 2] = light.color.b
            colorIntensity[index * 4 + 3] = light.intensity
            val spot = if (light.isSpot) light.spotDirection.normalized() else Vec3.ZERO
            spotDir[index * 4] = spot.x
            spotDir[index * 4 + 1] = spot.y
            spotDir[index * 4 + 2] = spot.z
            spotDir[index * 4 + 3] = light.cosOuterCone
            params[index * 4] = light.cosInnerCone
        }
        return listOf(posRadius, colorIntensity, spotDir, params)
    }

    public companion object {
        public const val MAX_LIGHTS: Int = 4
        public const val GL_MAX_PUNCTUAL_LIGHTS: Int = 16

        /**
         * Built-in demo/capture scene: a metallic sphere, a rough dielectric
         * cube with a checkerboard albedo, a ground plane and a small
         * emissive sphere, under two directional lights. Exercises depth,
         * texturing, metallic/roughness variation and emissive in one frame.
         */
        public fun demo(): PbrScene {
            val checker = RgbaImage.checkerboard(size = 256, cells = 8)
            val instances =
                listOf(
                    PbrInstance(
                        mesh = Mesh.sphere(radius = 1f, widthSegments = 48, heightSegments = 32),
                        material =
                            PbrMaterial(
                                albedo = Color(0.95f, 0.64f, 0.54f),
                                metallic = 1f,
                                roughness = 0.28f,
                            ),
                        modelMatrix =
                            Transform(
                                position = Vec3(-1.35f, 1.0f, 0f),
                            ).toMatrix(),
                        label = "copper-sphere",
                    ),
                    PbrInstance(
                        mesh = Mesh.cube(size = 1.5f),
                        material =
                            PbrMaterial(
                                albedo = Color(0.85f, 0.85f, 0.88f),
                                metallic = 0f,
                                roughness = 0.65f,
                            ),
                        modelMatrix =
                            Transform(
                                position = Vec3(1.25f, 0.75f, -0.3f),
                                rotation = Quat.axisAngle(Vec3.UP, 0.6f),
                            ).toMatrix(),
                        albedoMap = checker,
                        label = "checker-cube",
                        virtualMaterialId = 0,
                    ),
                    PbrInstance(
                        mesh = Mesh.plane(width = 14f, depth = 14f),
                        material =
                            PbrMaterial(
                                albedo = Color(0.32f, 0.34f, 0.38f),
                                metallic = 0f,
                                roughness = 0.9f,
                            ),
                        modelMatrix = Mat4.translation(Vec3(0f, 0f, 0f)),
                        label = "ground",
                        velocityKind = VelocityObjectKind.STATIC,
                    ),
                    PbrInstance(
                        mesh = Mesh.sphere(radius = 0.32f, widthSegments = 28, heightSegments = 20),
                        material =
                            PbrMaterial(
                                albedo = Color(0.1f, 0.1f, 0.1f),
                                metallic = 0f,
                                roughness = 0.4f,
                                emissive = Vec3(0.2f, 0.9f, 1.4f),
                            ),
                        modelMatrix = Transform(position = Vec3(0.15f, 2.15f, -0.8f)).toMatrix(),
                        label = "emissive-orb",
                        reactive = 0.2f,
                        dynamicCaster = true,
                    ),
                    PbrInstance(
                        mesh = Mesh.cylinder(radius = 0.45f, height = 1.6f, radialSegments = 36),
                        material =
                            PbrMaterial(
                                albedo = Color(0.25f, 0.45f, 0.85f),
                                metallic = 0.85f,
                                roughness = 0.35f,
                            ),
                        modelMatrix = Transform(position = Vec3(2.6f, 0.8f, 0.9f)).toMatrix(),
                        label = "blue-cylinder",
                    ),
                )
            return PbrScene(
                camera =
                    PbrCamera(
                        position = Vec3(0f, 2.1f, 7.2f),
                        target = Vec3(0.2f, 0.85f, 0f),
                    ),
                lights =
                    listOf(
                        DirectionalLight(Vec3(0.55f, 1f, 0.4f), Color.WHITE, 3.2f),
                        DirectionalLight(Vec3(-0.7f, 0.35f, -0.4f), Color(0.55f, 0.7f, 1f), 1.1f),
                    ),
                instances = instances,
                pointLights =
                    listOf(
                        PointLight(
                            position = Vec3(0.15f, 2.15f, -0.8f),
                            color = Color(0.2f, 0.9f, 1f),
                            intensity = 6f,
                            range = 7f,
                        ),
                        PointLight(
                            position = Vec3(-2.4f, 0.6f, 1.8f),
                            color = Color(1f, 0.45f, 0.2f),
                            intensity = 4f,
                            range = 6f,
                        ),
                    ),
                spotLights =
                    listOf(
                        SpotLight(
                            position = Vec3(2.6f, 4.2f, 0.9f),
                            direction = Vec3(0f, -1f, 0f),
                            innerConeRadians = 0.35f,
                            outerConeRadians = 0.65f,
                            color = Color.WHITE,
                            intensity = 18f,
                            range = 9f,
                        ),
                    ),
            )
        }
    }
}
