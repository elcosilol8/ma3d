package dev.ma3d.cli

/**
 * Project templates for `ma3d new --template <id>`, the same starters
 * Ma3d Studio offers in its new-project dialog. Every template is a
 * complete, checkable, cookable, runnable project: descriptor, Rotlang
 * package manifest, entry script with `main()` and `update(dt)`,
 * a test script and a README with the toolchain commands.
 */
public enum class ProjectTemplate(
    public val id: String,
    public val description: String,
) {
    EMPTY("empty", "minimal project: one entry script, no gameplay code"),
    TWO_D("2d", "2D starter: player movement, gravity and a HUD counter"),
    THREE_D("3d", "3D starter: camera orbit, entity transform and lighting values"),
    ;

    /** All files of the template as project-relative path to content. */
    public fun files(projectName: String): Map<String, String> {
        val files = LinkedHashMap<String, String>()
        files[ProjectLayout.DESCRIPTOR_FILE] =
            """
            # Ma3d project descriptor. Edited by Ma3d Studio and the toolchain.
            name=$projectName
            version=${Toolchain.PROJECT_FORMAT_VERSION}
            entry=${ProjectDescriptor.DEFAULT_ENTRY}
            template=$id
            """.trimIndent() + "\n"
        files[ProjectLayout.PACKAGE_FILE] =
            """
            [package]
            name = "$projectName"
            version = "0.1.0"
            entry = "${ProjectDescriptor.DEFAULT_ENTRY}"
            """.trimIndent() + "\n"
        files[ProjectLayout.PROJECT_FILE] = projectFile(projectName).render()
        files[".gitignore"] = "cooked/\nbuild/\n"
        files["README.md"] = readme(projectName)
        files["tests/main_test.rot"] = testScript()
        when (this) {
            EMPTY -> files[ProjectDescriptor.DEFAULT_ENTRY] = emptyMain(projectName)
            TWO_D -> {
                files[ProjectDescriptor.DEFAULT_ENTRY] = twoDMain(projectName)
                files["scripts/player.rot"] = twoDPlayer()
            }
            THREE_D -> {
                files[ProjectDescriptor.DEFAULT_ENTRY] = threeDMain(projectName)
                files["scripts/camera.rot"] = threeDCamera()
            }
        }
        return files
    }

    /**
     * The ma3d.rot project file for this template (ADR-0011):
     * declarative, schema-validated, generated — never hand-maintained
     * boilerplate. Studio edits the same sections in its settings UI.
     */
    public fun projectFile(projectName: String): Ma3dProjectFile =
        when (this) {
            EMPTY ->
                Ma3dProjectFile(
                    name = projectName,
                    window = WindowSettings(title = projectName),
                )
            TWO_D ->
                Ma3dProjectFile(
                    name = projectName,
                    window = WindowSettings(title = projectName, width = 1280, height = 720),
                    render = RenderSettings(backend = "auto", msaa = 4),
                    physics = PhysicsSettings(gravity = listOf(0.0, -980.0, 0.0), tickRate = 60),
                    targets =
                        TargetsSettings(
                            desktop = DesktopTarget(enabled = true),
                            android =
                                AndroidTarget(
                                    enabled = true,
                                    orientation = "landscape",
                                    applicationId = "dev.ma3d.$projectName",
                                ),
                        ),
                    build = BuildSettings(exportDesktop = true, exportAndroid = true),
                )
            THREE_D ->
                Ma3dProjectFile(
                    name = projectName,
                    window = WindowSettings(title = projectName, width = 1920, height = 1080),
                    render = RenderSettings(backend = "auto", msaa = 4, hdr = true),
                    physics = PhysicsSettings(gravity = listOf(0.0, -9.8, 0.0), tickRate = 60),
                    targets =
                        TargetsSettings(
                            desktop = DesktopTarget(enabled = true),
                            android =
                                AndroidTarget(
                                    enabled = true,
                                    orientation = "landscape",
                                    applicationId = "dev.ma3d.$projectName",
                                ),
                        ),
                    build = BuildSettings(exportDesktop = true, exportAndroid = true),
                )
        }

    private fun readme(projectName: String): String =
        """
        # $projectName

        A Ma3d project (template: $id), created with the Ma3d Toolchain.
        Open it in Ma3d Studio, or drive it from the terminal:

        ```sh
        ma3d check .          # validate layout and compile every script
        ma3d run .            # run the entry script headlessly
        ma3d run . --frames 60  # also step update(dt) 60 fixed frames
        ma3d cook .           # deterministic manifest + asset package
        ma3d build .          # check + cook + build/$projectName.ma3dpak
        ma3d doctor .         # environment and project health
        ```

        Layout: `ma3d.rot` declarative project file (window/render/physics/
        targets/dependencies/profiles), `scripts/` Rotlang gameplay code,
        `assets/` cooked content, `tests/` Rotlang tests
        (`ma3d rot test tests/main_test.rot`).
        """.trimIndent() + "\n"

    private fun testScript(): String =
        """
        // Rotlang tests: run with `ma3d rot test tests/main_test.rot`.
        fn testSanity() { assertTrue(4.0 > 0.0) }
        fn testClamp() { assertTrue(clamp(15, 0, 10) == 10.0) }
        """.trimIndent() + "\n"

    private fun emptyMain(projectName: String): String =
        """
        // $projectName entry script.
        // Ma3d Studio runs main() once, then update(dt) every fixed step.
        let speed = 4.0

        fn update(dt: Float) -> Float { return speed * dt }

        fn main() { print("hello from $projectName") }
        """.trimIndent() + "\n"

    private fun twoDMain(projectName: String): String =
        """
        // $projectName — 2D starter.
        // A player with gravity, ground collision and a score counter,
        // stepped deterministically by update(dt) at a fixed timestep.
        let gravity = -980.0
        let jumpSpeed = 420.0
        let moveSpeed = 240.0
        let groundY = 0.0

        var playerX = 0.0
        var playerY = 0.0
        var velocityY = 0.0
        var score = 0

        fn update(dt: Float) -> Float {
            velocityY = velocityY + gravity * dt
            playerY = playerY + velocityY * dt
            playerX = playerX + moveSpeed * dt
            if (playerY < groundY) {
                playerY = groundY
                velocityY = jumpSpeed
                score = score + 1
            }
            return playerY
        }

        fn main() {
            print("hello from $projectName (2d)")
            print(gravity)
        }
        """.trimIndent() + "\n"

    private fun twoDPlayer(): String =
        """
        // Player tuning shared by gameplay scripts.
        export let maxHealth = 100
        export let coyoteTime = 0.12

        export fn clampHealth(health: Float) -> Float {
            return clamp(health, 0.0, 100.0)
        }
        """.trimIndent() + "\n"

    private fun threeDMain(projectName: String): String =
        """
        // $projectName — 3D starter.
        // Camera orbit plus a spinning entity, stepped by update(dt).
        let orbitRadius = 8.0
        let orbitSpeed = 0.5
        let spinSpeed = 90.0
        let sunIntensity = 3.0

        var angle = 0.0
        var entityYaw = 0.0

        fn cameraDistance() -> Float { return orbitRadius + angle * 0.0 }

        fn update(dt: Float) -> Float {
            angle = angle + orbitSpeed * dt
            entityYaw = entityYaw + spinSpeed * dt
            if (entityYaw >= 360.0) { entityYaw = entityYaw - 360.0 }
            return entityYaw
        }

        fn main() {
            print("hello from $projectName (3d)")
            print(sunIntensity)
        }
        """.trimIndent() + "\n"

    private fun threeDCamera(): String =
        """
        // Camera tuning shared by gameplay scripts.
        export let fieldOfView = 60.0
        export let nearPlane = 0.1
        export let farPlane = 1000.0

        export fn clampedFov(fov: Float) -> Float {
            return clamp(fov, 30.0, 120.0)
        }
        """.trimIndent() + "\n"

    public companion object {
        public fun byId(id: String): ProjectTemplate? = entries.firstOrNull { it.id == id.lowercase() }

        public fun ids(): List<String> = entries.map { it.id }
    }
}
