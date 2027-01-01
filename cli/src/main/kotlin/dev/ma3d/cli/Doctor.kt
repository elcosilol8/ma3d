package dev.ma3d.cli

import java.io.File

/** Outcome of one `ma3d doctor` check. Only [FAIL] fails the command. */
public enum class DoctorStatus {
    OK,
    WARN,
    FAIL,
    INFO,
    ;

    public fun label(): String = name.lowercase()
}

/** One environment or project health check with a human explanation. */
public data class DoctorCheck(
    public val name: String,
    public val status: DoctorStatus,
    public val detail: String,
) {
    public fun render(): String = "[${status.label()}] $name: $detail"

    public fun toJson(): JsonValue =
        jsonObj(
            "name" to JsonValue.Str(name),
            "status" to JsonValue.Str(status.label()),
            "detail" to JsonValue.Str(detail),
        )
}

/**
 * `ma3d doctor`: verifies everything the toolchain and Ma3d Studio
 * need on this machine — JDK, writable working directory, project
 * discovery, Gradle wrapper, Android SDK for the GameActivity runtime
 * (ADR-0009) and free disk for cooks/builds. Environment and system
 * properties are injectable so the checks are unit-testable without
 * touching the real machine.
 */
public object Doctor {
    public const val MIN_JAVA: Int = 17
    public const val RECOMMENDED_JAVA: Int = 21
    private const val LOW_DISK_BYTES: Long = 100L * 1024 * 1024

    public fun checks(
        workingDir: File,
        env: Map<String, String> = System.getenv(),
        properties: Map<String, String> =
            System
                .getProperties()
                .stringPropertyNames()
                .associateWith { System.getProperty(it) ?: "" },
    ): List<DoctorCheck> {
        val checks = mutableListOf<DoctorCheck>()
        checks += toolchainCheck()
        checks += javaCheck(properties["java.version"])
        checks += osCheck(properties)
        checks += workingDirCheck(workingDir)
        checks += projectCheck(workingDir)
        checks += gradleWrapperCheck(workingDir)
        checks += androidSdkCheck(env)
        checks += rustcCheck(env)
        checks += javaHomeCheck(env)
        checks += diskCheck(workingDir)
        return checks
    }

    public fun run(
        workingDir: File,
        json: Boolean,
        env: Map<String, String> = System.getenv(),
    ): CliResult {
        val checks = checks(workingDir, env)
        val failed = checks.any { it.status == DoctorStatus.FAIL }
        val warnings = checks.count { it.status == DoctorStatus.WARN }
        if (json) {
            return CliResult(
                if (failed) ExitCodes.FAILURE else ExitCodes.OK,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str("doctor"),
                        "ok" to JsonValue.Bool(!failed),
                        "warnings" to JsonValue.Num(warnings.toLong()),
                        "checks" to JsonValue.Arr(checks.map { it.toJson() }),
                    ).render(),
                ),
            )
        }
        val summary =
            when {
                failed -> "doctor: problems found — fix the [fail] checks above"
                warnings > 0 -> "doctor: usable, with $warnings warning(s)"
                else -> "doctor: everything looks good"
            }
        return CliResult(
            if (failed) ExitCodes.FAILURE else ExitCodes.OK,
            checks.map { it.render() } + summary,
        )
    }

    private fun toolchainCheck(): DoctorCheck =
        DoctorCheck(
            "toolchain",
            DoctorStatus.OK,
            "${Toolchain.NAME} ${Toolchain.VERSION} (${Toolchain.STUDIO_NAME} companion)",
        )

    /** Parses `21.0.13`, `17`, legacy `1.8.0_412` into a major version. */
    public fun javaMajor(version: String?): Int? {
        if (version.isNullOrBlank()) return null
        val parts = version.split('.', '-', '_', '+')
        val first = parts.firstOrNull()?.toIntOrNull() ?: return null
        return if (first == 1 && parts.size > 1) parts[1].toIntOrNull() else first
    }

    private fun javaCheck(version: String?): DoctorCheck {
        val major = javaMajor(version)
        return when {
            major == null ->
                DoctorCheck("java", DoctorStatus.WARN, "could not detect Java version")
            major < MIN_JAVA ->
                DoctorCheck(
                    "java",
                    DoctorStatus.FAIL,
                    "Java $version is too old; Ma3d needs JDK $MIN_JAVA+ " +
                        "(Studio/toolchain target $RECOMMENDED_JAVA)",
                )
            major < RECOMMENDED_JAVA ->
                DoctorCheck(
                    "java",
                    DoctorStatus.WARN,
                    "Java $version works, JDK $RECOMMENDED_JAVA is the supported toolchain",
                )
            else -> DoctorCheck("java", DoctorStatus.OK, "Java $version")
        }
    }

    private fun osCheck(properties: Map<String, String>): DoctorCheck =
        DoctorCheck(
            "os",
            DoctorStatus.INFO,
            "${properties["os.name"] ?: "unknown"} ${properties["os.version"] ?: ""} " +
                "(${properties["os.arch"] ?: "unknown arch"})".trim(),
        )

    private fun workingDirCheck(workingDir: File): DoctorCheck =
        when {
            !workingDir.isDirectory ->
                DoctorCheck("working-dir", DoctorStatus.FAIL, "does not exist: ${workingDir.path}")
            !workingDir.canWrite() ->
                DoctorCheck("working-dir", DoctorStatus.FAIL, "not writable: ${workingDir.path}")
            else -> DoctorCheck("working-dir", DoctorStatus.OK, workingDir.path)
        }

    private fun projectCheck(workingDir: File): DoctorCheck {
        val projectDir =
            ProjectLayout.discover(workingDir)
                ?: return DoctorCheck(
                    "project",
                    DoctorStatus.WARN,
                    "no Ma3d project found from ${workingDir.path} upward; " +
                        "create one with `ma3d new <name>`",
                )
        val sink = DiagnosticSink()
        val project = Ma3dProject.load(projectDir, sink)
        val name = project?.name ?: projectDir.name
        return DoctorCheck(
            "project",
            DoctorStatus.OK,
            "$name at ${projectDir.path} " +
                "(${project?.scripts()?.size ?: 0} scripts, ${project?.assets()?.size ?: 0} assets)",
        )
    }

    private fun gradleWrapperCheck(workingDir: File): DoctorCheck {
        var current: File? = workingDir.absoluteFile
        while (current != null) {
            if (File(current, "gradlew").isFile || File(current, "gradlew.bat").isFile) {
                return DoctorCheck("gradle", DoctorStatus.OK, "wrapper at ${current.path}")
            }
            current = current.parentFile
        }
        return DoctorCheck(
            "gradle",
            DoctorStatus.INFO,
            "no Gradle wrapper above ${workingDir.path}; " +
                "only needed to build the engine itself, not to use the toolchain",
        )
    }

    private fun androidSdkCheck(env: Map<String, String>): DoctorCheck {
        val sdk =
            env["ANDROID_HOME"]?.takeIf { it.isNotBlank() }
                ?: env["ANDROID_SDK_ROOT"]?.takeIf { it.isNotBlank() }
        return when {
            sdk == null ->
                DoctorCheck(
                    "android-sdk",
                    DoctorStatus.WARN,
                    "ANDROID_HOME/ANDROID_SDK_ROOT unset; needed only for the " +
                        "Android GameActivity runtime build (android-app)",
                )
            !File(sdk).isDirectory ->
                DoctorCheck("android-sdk", DoctorStatus.FAIL, "SDK directory does not exist: $sdk")
            !File(sdk, "platform-tools").isDirectory ->
                DoctorCheck(
                    "android-sdk",
                    DoctorStatus.WARN,
                    "$sdk has no platform-tools/; install Android SDK Platform-Tools",
                )
            else -> DoctorCheck("android-sdk", DoctorStatus.OK, sdk)
        }
    }

    /**
     * rustc is needed only for `ma3d export` (AOT); missing is a
     * warning with the same guidance the export E602 diagnostic gives.
     */
    private fun rustcCheck(env: Map<String, String>): DoctorCheck {
        val rustc = RustcLocator.locate(null, env)
        return if (rustc != null) {
            DoctorCheck("rustc", DoctorStatus.OK, "${rustc.path} (AOT export ready)")
        } else {
            DoctorCheck(
                "rustc",
                DoctorStatus.WARN,
                "not found; only needed for `ma3d export` AOT " +
                    "(install via rustup, or use `ma3d export --emit-only`)",
            )
        }
    }

    private fun javaHomeCheck(env: Map<String, String>): DoctorCheck {
        val javaHome =
            env["JAVA_HOME"]?.takeIf { it.isNotBlank() }
                ?: return DoctorCheck(
                    "java-home",
                    DoctorStatus.INFO,
                    "JAVA_HOME unset; Gradle and Studio will use java from PATH",
                )
        val javaBin = File(javaHome, "bin/java")
        val javaExe = File(javaHome, "bin/java.exe")
        return if (javaBin.isFile || javaExe.isFile) {
            DoctorCheck("java-home", DoctorStatus.OK, javaHome)
        } else {
            DoctorCheck("java-home", DoctorStatus.FAIL, "no bin/java under JAVA_HOME: $javaHome")
        }
    }

    private fun diskCheck(workingDir: File): DoctorCheck {
        val usable = workingDir.usableSpace
        val megabytes = usable / (1024 * 1024)
        return if (usable in 1 until LOW_DISK_BYTES) {
            DoctorCheck(
                "disk",
                DoctorStatus.WARN,
                "only ${megabytes}MB free; cooks and builds may not fit",
            )
        } else {
            DoctorCheck("disk", DoctorStatus.OK, "${megabytes}MB free")
        }
    }
}
