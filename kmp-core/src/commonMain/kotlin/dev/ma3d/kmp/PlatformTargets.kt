package dev.ma3d.kmp

/*
 * Platform rollout model encoding Emanuel's platform decisions as data:
 * desktop and Android first (Android via Jetpack GameActivity), web after,
 * iOS last with a portable architecture. No consoles. Zero telemetry on
 * every platform, without exception.
 *
 * This is the common model the KMP targets share. The `androidTarget` of
 * this module is prepared but not enabled: it needs the Android Gradle
 * Plugin plus an SDK, neither of which the offline build VM provides, and
 * enabling it without them would break the main build for everyone. The
 * androidMain actuals are written and waiting; see kmp-core/README.md.
 */

/** A platform Ma3d can target. Declaration order is rollout order. */
public enum class PlatformKind {
    DESKTOP_JVM,
    ANDROID,
    WEB_JS,
    WEB_WASM,
    IOS,
    LINUX_NATIVE,
}

/** How much support a platform gets at a given point in the rollout. */
public enum class SupportTier {
    /** Shipping target: CI, docs and flagship games must work here. */
    FIRST_CLASS,

    /** Architecture-ready, target exists or is prepared, not yet shipping. */
    PLANNED,

    /** Deliberately last; portability is maintained but no target yet. */
    FINAL,

    /** Explicitly out of scope (consoles, per decision). */
    UNSUPPORTED,
}

/** Static facts about one platform target. */
public data class PlatformProfile(
    public val kind: PlatformKind,
    public val tier: SupportTier,
    public val hasTouch: Boolean,
    public val hasKeyboardMouse: Boolean,
    public val hasGamepad: Boolean,
    public val hasGyro: Boolean,
    public val fileSystemAccess: Boolean,
    public val gpuApis: List<String>,
    public val notes: String,
)

public object PlatformRollout {
    /** Rollout order: desktop + Android, then web, iOS final. */
    public val order: List<PlatformKind> =
        listOf(
            PlatformKind.DESKTOP_JVM,
            PlatformKind.ANDROID,
            PlatformKind.WEB_WASM,
            PlatformKind.WEB_JS,
            PlatformKind.LINUX_NATIVE,
            PlatformKind.IOS,
        )

    public fun profile(kind: PlatformKind): PlatformProfile =
        when (kind) {
            PlatformKind.DESKTOP_JVM ->
                PlatformProfile(
                    kind = kind,
                    tier = SupportTier.FIRST_CLASS,
                    hasTouch = false,
                    hasKeyboardMouse = true,
                    hasGamepad = true,
                    hasGyro = false,
                    fileSystemAccess = true,
                    gpuApis = listOf("vulkan", "opengl"),
                    notes = "LWJGL OpenGL/Vulkan; Studio and toolchain live here.",
                )
            PlatformKind.ANDROID ->
                PlatformProfile(
                    kind = kind,
                    tier = SupportTier.FIRST_CLASS,
                    hasTouch = true,
                    hasKeyboardMouse = true,
                    hasGamepad = true,
                    hasGyro = true,
                    fileSystemAccess = false,
                    gpuApis = listOf("vulkan", "opengl-es"),
                    notes = "Jetpack GameActivity; scoped storage; Studio also ships here.",
                )
            PlatformKind.WEB_WASM, PlatformKind.WEB_JS ->
                PlatformProfile(
                    kind = kind,
                    tier = SupportTier.PLANNED,
                    hasTouch = true,
                    hasKeyboardMouse = true,
                    hasGamepad = true,
                    hasGyro = false,
                    fileSystemAccess = false,
                    gpuApis = listOf("webgpu", "webgl2"),
                    notes = "After desktop/Android; common code already compiles for js/wasmJs.",
                )
            PlatformKind.LINUX_NATIVE ->
                PlatformProfile(
                    kind = kind,
                    tier = SupportTier.PLANNED,
                    hasTouch = false,
                    hasKeyboardMouse = true,
                    hasGamepad = true,
                    hasGyro = false,
                    fileSystemAccess = true,
                    gpuApis = listOf("vulkan", "opengl"),
                    notes = "Kotlin/Native target gated in build; AOT Rotlang->Rust covers native speed.",
                )
            PlatformKind.IOS ->
                PlatformProfile(
                    kind = kind,
                    tier = SupportTier.FINAL,
                    hasTouch = true,
                    hasKeyboardMouse = false,
                    hasGamepad = true,
                    hasGyro = true,
                    fileSystemAccess = false,
                    gpuApis = listOf("metal"),
                    notes = "Last by decision; architecture stays portable, no target declared yet.",
                )
        }

    public fun firstClassPlatforms(): List<PlatformKind> = order.filter { profile(it).tier == SupportTier.FIRST_CLASS }

    /** True when [kind] ships no later than [other] in the rollout. */
    public fun shipsBeforeOrWith(
        kind: PlatformKind,
        other: PlatformKind,
    ): Boolean = order.indexOf(kind) <= order.indexOf(other)
}

/** Android CPU ABIs Ma3d ships native code for. 64-bit is mandatory on Play. */
public enum class AndroidAbi(
    public val abiName: String,
    public val is64Bit: Boolean,
) {
    ARM64_V8A("arm64-v8a", true),
    ARMEABI_V7A("armeabi-v7a", false),
    X86_64("x86_64", true),
    X86("x86", false),
    ;

    public companion object {
        public fun fromName(name: String): AndroidAbi? = entries.firstOrNull { it.abiName == name }
    }
}

/**
 * What a given Android API level gives the engine. Values follow the public
 * Android platform facts Ma3d depends on: GameActivity needs no special API
 * (it is a library), Vulkan 1.0 is core from API 24, Vulkan 1.1 from API 28,
 * 16 KB page-size devices appear from API 35, and predictive back is the
 * default from API 36. minSdk stays 24 (the android-app build), so every
 * feature above 24 is a runtime check, never an assumption.
 */
public data class AndroidApiCapabilities(
    public val apiLevel: Int,
    public val vulkanVersion: String?,
    public val openglEsVersion: String,
    public val supports16KbPages: Boolean,
    public val predictiveBackDefault: Boolean,
    public val scopedStorageEnforced: Boolean,
    public val perAppLanguagePicker: Boolean,
) {
    public companion object {
        public const val MIN_SDK: Int = 24
        public const val TARGET_SDK: Int = 34

        public fun forApiLevel(apiLevel: Int): AndroidApiCapabilities {
            require(apiLevel >= 21) { "apiLevel below any Ma3d consideration: $apiLevel" }
            return AndroidApiCapabilities(
                apiLevel = apiLevel,
                vulkanVersion =
                    when {
                        apiLevel >= 28 -> "1.1"
                        apiLevel >= 24 -> "1.0"
                        else -> null
                    },
                openglEsVersion = if (apiLevel >= 24) "3.1" else "3.0",
                supports16KbPages = apiLevel >= 35,
                predictiveBackDefault = apiLevel >= 36,
                scopedStorageEnforced = apiLevel >= 30,
                perAppLanguagePicker = apiLevel >= 33,
            )
        }

        /** True when a device at [apiLevel] can run a Ma3d game at all. */
        public fun isSupported(apiLevel: Int): Boolean = apiLevel >= MIN_SDK
    }
}

/** A concrete device, as the platform layer reports it. All fields measured, none guessed. */
public data class DeviceProfile(
    public val platform: PlatformKind,
    public val apiLevel: Int? = null,
    public val abis: List<AndroidAbi> = emptyList(),
    public val ramMegabytes: Int,
    public val gpuName: String = "",
    public val vulkanSupported: Boolean = false,
    public val refreshRateHz: Float = 60f,
    public val hasGyro: Boolean = false,
    public val hasGamepad: Boolean = false,
    public val isChromebook: Boolean = false,
    public val isTv: Boolean = false,
) {
    init {
        require(ramMegabytes > 0) { "ramMegabytes must be positive" }
        require(refreshRateHz > 0f) { "refreshRateHz must be positive" }
    }

    /** Preferred ABI: first 64-bit ABI the device reports, else first reported. */
    public fun preferredAbi(): AndroidAbi? = abis.firstOrNull { it.is64Bit } ?: abis.firstOrNull()
}

/** Renderer backend choice with the reason, so logs and settings can explain it. */
public data class RendererChoice(
    public val backend: String,
    public val reason: String,
    public val fallbackChain: List<String>,
)

public object RendererSelection {
    /**
     * Picks the GPU backend for a device. Vulkan first where it exists
     * (desktop + Android), OpenGL/GLES as the honest fallback, software only
     * as a last resort for the editor viewport on broken drivers.
     */
    public fun choose(device: DeviceProfile): RendererChoice =
        when (device.platform) {
            PlatformKind.DESKTOP_JVM, PlatformKind.LINUX_NATIVE ->
                if (device.vulkanSupported) {
                    RendererChoice("vulkan", "Vulkan available on desktop", listOf("vulkan", "opengl"))
                } else {
                    RendererChoice("opengl", "no Vulkan ICD reported; OpenGL fallback", listOf("opengl"))
                }
            PlatformKind.ANDROID -> {
                val api = device.apiLevel ?: AndroidApiCapabilities.MIN_SDK
                val caps = AndroidApiCapabilities.forApiLevel(api)
                if (device.vulkanSupported && caps.vulkanVersion != null) {
                    RendererChoice(
                        "vulkan",
                        "Vulkan ${caps.vulkanVersion} core at API $api",
                        listOf("vulkan", "opengl-es"),
                    )
                } else {
                    RendererChoice(
                        "opengl-es",
                        "Vulkan not reported by device; GLES ${caps.openglEsVersion} fallback",
                        listOf("opengl-es"),
                    )
                }
            }
            PlatformKind.WEB_WASM, PlatformKind.WEB_JS ->
                RendererChoice("webgpu", "web target, WebGPU preferred", listOf("webgpu", "webgl2"))
            PlatformKind.IOS ->
                RendererChoice("metal", "iOS is Metal-only", listOf("metal"))
        }
}

/** Quality tier a device starts at before adaptive scaling takes over. */
public enum class QualityTier {
    LOW,
    MEDIUM,
    HIGH,
    ULTRA,
}

public data class QualityPreset(
    public val tier: QualityTier,
    public val renderScale: Float,
    public val targetFps: Int,
    public val shadowMapSize: Int,
    public val textureBudgetMegabytes: Int,
    public val anisotropy: Int,
)

public object QualityTiers {
    public fun preset(tier: QualityTier): QualityPreset =
        when (tier) {
            QualityTier.LOW -> QualityPreset(tier, 0.7f, 30, 512, 128, 1)
            QualityTier.MEDIUM -> QualityPreset(tier, 0.85f, 60, 1024, 256, 4)
            QualityTier.HIGH -> QualityPreset(tier, 1f, 60, 2048, 512, 8)
            QualityTier.ULTRA -> QualityPreset(tier, 1f, 120, 4096, 1024, 16)
        }

    /** Starting tier from RAM + refresh rate; adaptive quality refines from frame times. */
    public fun initialTier(device: DeviceProfile): QualityTier =
        when {
            device.ramMegabytes < 3072 -> QualityTier.LOW
            device.ramMegabytes < 6144 -> QualityTier.MEDIUM
            device.refreshRateHz >= 90f && device.ramMegabytes >= 8192 -> QualityTier.ULTRA
            else -> QualityTier.HIGH
        }

    /** Frame budget in milliseconds for a preset, honoring the display refresh cap. */
    public fun frameBudgetMillis(
        preset: QualityPreset,
        refreshRateHz: Float,
    ): Double {
        val effectiveFps = minOf(preset.targetFps.toFloat(), refreshRateHz)
        return 1000.0 / effectiveFps
    }
}

/**
 * Privacy contract as data (decision: zero telemetry, no exception).
 *
 * The engine collects nothing, phones home never, and any data leaving the
 * device is a user-initiated export (save backup, crash report the user
 * chooses to send, package publishing). Platform code asserts against this
 * model instead of re-deciding per feature.
 */
public object PrivacyContract {
    public const val TELEMETRY_ENABLED: Boolean = false
    public const val ANALYTICS_ENDPOINTS: Int = 0
    public const val CRASH_REPORTING_AUTOMATIC: Boolean = false

    /** Data categories that exist on-device; all stay local unless the user exports them. */
    public val localDataCategories: List<String> =
        listOf("save-games", "settings", "input-bindings", "accessibility-settings", "projects", "logs")

    /** True only for transfers the user explicitly started. */
    public fun isAllowedTransfer(
        category: String,
        userInitiated: Boolean,
    ): Boolean = userInitiated && category in localDataCategories

    /** Human-readable statement for settings/about screens, key for i18n. */
    public const val STATEMENT_KEY: String = "privacy.no_telemetry"
}

/**
 * Save-data policy: local first, platform cloud optional (decision).
 * Slots are files the user owns; cloud sync, when a platform offers it, is
 * an adapter over the same bytes, never the source of truth.
 */
public data class SaveSlotPolicy(
    public val slotCount: Int = 8,
    public val autosaveSlotReserved: Boolean = true,
    public val maxSlotMegabytes: Int = 16,
    public val cloudSyncOptional: Boolean = true,
    public val atomicWrites: Boolean = true,
) {
    init {
        require(slotCount in 1..64) { "slotCount must be in [1, 64]" }
        require(maxSlotMegabytes > 0) { "maxSlotMegabytes must be positive" }
    }

    /** File name for a slot; deterministic so backups and sync agree. */
    public fun slotFileName(slot: Int): String {
        require(slot in 0 until slotCount) { "slot $slot outside [0, $slotCount)" }
        return if (autosaveSlotReserved && slot == slotCount - 1) "autosave.ma3dsave" else "slot-$slot.ma3dsave"
    }

    /** Temp name used by the atomic write-then-rename protocol. */
    public fun tempFileName(slot: Int): String = slotFileName(slot) + ".tmp"

    public fun isAutosave(slot: Int): Boolean = autosaveSlotReserved && slot == slotCount - 1
}
