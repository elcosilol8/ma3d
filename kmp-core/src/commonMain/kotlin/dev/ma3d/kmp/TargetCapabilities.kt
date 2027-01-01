package dev.ma3d.kmp

/*
 * Capability negotiation across KMP targets.
 *
 * [PlatformProfile] answers "what is this platform like"; this file answers
 * the question feature code actually asks: "can I use X here, and if not,
 * what do I fall back to?" The same common code compiles for jvm, js,
 * wasmJs, linuxX64 and androidTarget (iOS is modelled, not declared, per
 * the rollout decision), so every feature that is not universal needs an
 * explicit, testable answer instead of an `expect` that explodes on web.
 *
 * Support is graded, not boolean: a feature can be FULL (native), EMULATED
 * (correct but slower or restricted, e.g. threads via workers on web),
 * PLANNED (architecture ready, target not shipping it yet) or UNAVAILABLE
 * (decision or platform forbids it: subprocesses on Android, dynamic
 * loading on iOS). Negotiation distinguishes required features (missing one
 * is a hard failure the caller must surface) from optional ones (missing
 * one degrades quality and is reported, never silently swallowed).
 *
 * Everything is pure common code with stable text encoding, so a capability
 * report captured on a device can be pasted into a bug report and decoded
 * on desktop. No telemetry: the report only leaves the device if the
 * player chooses to share it.
 */

/** An engine capability whose availability differs per target. */
public enum class EngineFeature {
    /** Real OS threads sharing memory. Web emulates with workers. */
    THREADS,

    /** SIMD vector types (NEON / AVX / wasm SIMD). */
    SIMD,

    /** Direct filesystem paths. Web/Android use scoped/virtual storage. */
    FILE_SYSTEM,

    /** Loading native libraries at runtime (AOT .so/.dll/.dylib). */
    DYNAMIC_LOADING,

    /** Spawning child processes (toolchain helpers). */
    SUBPROCESS,

    /** Raw TCP/UDP sockets for multiplayer. */
    SOCKETS,

    /** TLS client stack provided by the platform. */
    TLS,

    GAMEPAD,
    GYRO,
    TOUCH,
    HAPTICS,

    /** OpenXR-style immersive session (architecture-ready everywhere). */
    XR,

    /** Low-latency audio callback (AAudio / WASAPI / ALSA period). */
    AUDIO_LOW_LATENCY,

    /** GPU compute shaders (Vulkan compute / WebGPU). */
    GPU_COMPUTE,

    /** Rotlang bytecode hot reload while the game runs. */
    HOT_RELOAD,

    /** Rotlang AOT to native code through Rust. */
    AOT_NATIVE,

    /** JIT compilation of Rotlang bytecode. */
    JIT,

    /** Runtime reflection over game types. */
    REFLECTION,

    /** Memory-mapped asset packs. */
    MEMORY_MAPPING,

    /** Shared memory between processes/workers. */
    SHARED_MEMORY,

    CLIPBOARD,

    /** Input method editor composition (CJK, dead keys). */
    IME,

    /** Bridge to the platform screen reader (TalkBack/VoiceOver/Narrator). */
    ACCESSIBILITY_BRIDGE,

    /** Per-app language picker integration (Android 13+, iOS). */
    PER_APP_LANGUAGE,

    /** Pointer lock / mouse capture for FPS controls. */
    POINTER_LOCK,

    /** Variable refresh rate display control. */
    VARIABLE_REFRESH_RATE,
}

/** How well one target supports one [EngineFeature]. */
public enum class FeatureSupport(
    public val rank: Int,
) {
    UNAVAILABLE(0),
    PLANNED(1),
    EMULATED(2),
    FULL(3),
    ;

    /** True when feature code may run (possibly through an emulation layer). */
    public val isUsable: Boolean get() = this == FULL || this == EMULATED

    public companion object {
        public fun bestOf(
            first: FeatureSupport,
            second: FeatureSupport,
        ): FeatureSupport = if (first.rank >= second.rank) first else second

        public fun worstOf(
            first: FeatureSupport,
            second: FeatureSupport,
        ): FeatureSupport = if (first.rank <= second.rank) first else second
    }
}

/** Resource ceilings a target imposes; null means "no engine-imposed cap". */
public data class ResourceLimits(
    public val maxWorkerThreads: Int,
    public val maxHeapMegabytes: Int?,
    public val maxAssetPackMegabytes: Int?,
    public val maxOpenFiles: Int?,
    public val maxTextureDimension: Int,
) {
    init {
        require(maxWorkerThreads >= 0) { "maxWorkerThreads must not be negative" }
        require(maxTextureDimension >= 256) { "maxTextureDimension is implausibly small" }
        require(maxHeapMegabytes == null || maxHeapMegabytes > 0) { "heap cap must be positive" }
        require(maxAssetPackMegabytes == null || maxAssetPackMegabytes > 0) { "pack cap must be positive" }
        require(maxOpenFiles == null || maxOpenFiles > 0) { "open-file cap must be positive" }
    }

    /** Worker count for a device reporting [availableProcessors] cores. */
    public fun workerThreadsFor(availableProcessors: Int): Int {
        require(availableProcessors >= 1) { "a device reports at least one processor" }
        // Keep one core for the main/render thread when there is a spare.
        val spare = if (availableProcessors > 2) availableProcessors - 1 else availableProcessors
        return minOf(maxWorkerThreads, spare).coerceAtLeast(0)
    }
}

/** Capability profile of one KMP target. Missing features are UNAVAILABLE. */
public data class TargetCapabilityProfile(
    public val kind: PlatformKind,
    public val wordBits: Int,
    public val limits: ResourceLimits,
    public val features: Map<EngineFeature, FeatureSupport>,
    public val notes: String,
) {
    init {
        require(wordBits == 32 || wordBits == 64) { "wordBits must be 32 or 64, was $wordBits" }
    }

    public fun support(feature: EngineFeature): FeatureSupport = features[feature] ?: FeatureSupport.UNAVAILABLE

    public fun isUsable(feature: EngineFeature): Boolean = support(feature).isUsable

    /** Features usable here, in declaration order (stable for reports). */
    public fun usableFeatures(): List<EngineFeature> = EngineFeature.entries.filter { isUsable(it) }

    /**
     * Stable one-line-per-feature encoding for bug reports:
     * `ma3d-capabilities 1 android 64` then `threads=full` lines.
     */
    public fun encode(): String {
        val out = StringBuilder()
        out
            .append("ma3d-capabilities 1 ")
            .append(kind.name.lowercase())
            .append(' ')
            .append(wordBits)
        for (feature in EngineFeature.entries) {
            out
                .append('\n')
                .append(feature.name.lowercase())
                .append('=')
                .append(support(feature).name.lowercase())
        }
        return out.toString()
    }

    public companion object {
        /** Decodes [encode] output; limits/notes come from the built-in profile. */
        public fun decode(text: String): TargetCapabilityProfile {
            val lines =
                text
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toList()
            require(lines.isNotEmpty()) { "empty capability report" }
            val header = lines.first().split(' ')
            require(header.size == 4 && header[0] == "ma3d-capabilities" && header[1] == "1") {
                "bad capability header: '${lines.first()}'"
            }
            val kind =
                PlatformKind.entries.firstOrNull { it.name.lowercase() == header[2] }
                    ?: throw IllegalArgumentException("unknown platform kind '${header[2]}'")
            val wordBits = header[3].toIntOrNull() ?: throw IllegalArgumentException("bad word bits '${header[3]}'")
            val features = LinkedHashMap<EngineFeature, FeatureSupport>()
            for (line in lines.drop(1)) {
                val separator = line.indexOf('=')
                require(separator > 0) { "bad capability line: '$line'" }
                val feature =
                    EngineFeature.entries.firstOrNull { it.name.lowercase() == line.substring(0, separator) }
                        ?: throw IllegalArgumentException("unknown feature in '$line'")
                val support =
                    FeatureSupport.entries.firstOrNull { it.name.lowercase() == line.substring(separator + 1) }
                        ?: throw IllegalArgumentException("unknown support in '$line'")
                require(feature !in features) { "duplicate feature in capability report: '$line'" }
                features[feature] = support
            }
            val builtIn = TargetCapabilities.profile(kind)
            return TargetCapabilityProfile(kind, wordBits, builtIn.limits, features, builtIn.notes)
        }
    }
}

/** One feature a system wants, and whether it can live without it. */
public data class FeatureRequest(
    public val feature: EngineFeature,
    public val required: Boolean,
    public val fallbackDescription: String = "",
) {
    init {
        require(required || fallbackDescription.isNotBlank()) {
            "optional feature ${feature.name} must describe its fallback"
        }
    }
}

/** Outcome of negotiating [FeatureRequest]s against one target. */
public data class NegotiationResult(
    public val kind: PlatformKind,
    public val satisfied: List<EngineFeature>,
    public val degraded: List<FeatureRequest>,
    public val missingRequired: List<EngineFeature>,
) {
    /** True when every required feature is usable; degraded ones use fallbacks. */
    public val canRun: Boolean get() = missingRequired.isEmpty()

    /**
     * Quality score in [0, 1]: full support counts 1, emulated 0.7,
     * degraded optional 0.25, missing required 0. Used to rank targets,
     * never to hide a missing required feature (see [canRun]).
     */
    public fun score(profile: TargetCapabilityProfile): Double {
        val total = satisfied.size + degraded.size + missingRequired.size
        if (total == 0) return 1.0
        var points = 0.0
        for (feature in satisfied) {
            points += if (profile.support(feature) == FeatureSupport.FULL) 1.0 else 0.7
        }
        points += degraded.size * 0.25
        return points / total
    }

    /** Human-readable lines for logs/settings UI, worst news first. */
    public fun describe(): List<String> {
        val lines = mutableListOf<String>()
        for (feature in missingRequired) {
            lines += "${feature.name.lowercase()}: required but unavailable on ${kind.name.lowercase()}"
        }
        for (request in degraded) {
            lines += "${request.feature.name.lowercase()}: using fallback (${request.fallbackDescription})"
        }
        if (lines.isEmpty()) lines += "all requested features available on ${kind.name.lowercase()}"
        return lines
    }
}

/** Built-in capability profiles and negotiation across targets. */
public object TargetCapabilities {
    private fun profileOf(
        kind: PlatformKind,
        wordBits: Int,
        limits: ResourceLimits,
        full: Set<EngineFeature>,
        emulated: Set<EngineFeature> = emptySet(),
        planned: Set<EngineFeature> = emptySet(),
        notes: String,
    ): TargetCapabilityProfile {
        val features = LinkedHashMap<EngineFeature, FeatureSupport>()
        for (feature in EngineFeature.entries) {
            features[feature] =
                when (feature) {
                    in full -> FeatureSupport.FULL
                    in emulated -> FeatureSupport.EMULATED
                    in planned -> FeatureSupport.PLANNED
                    else -> FeatureSupport.UNAVAILABLE
                }
        }
        return TargetCapabilityProfile(kind, wordBits, limits, features, notes)
    }

    private val profiles: Map<PlatformKind, TargetCapabilityProfile> =
        listOf(
            profileOf(
                kind = PlatformKind.DESKTOP_JVM,
                wordBits = 64,
                limits = ResourceLimits(64, null, null, 4096, 16384),
                full =
                    setOf(
                        EngineFeature.THREADS,
                        EngineFeature.SIMD,
                        EngineFeature.FILE_SYSTEM,
                        EngineFeature.DYNAMIC_LOADING,
                        EngineFeature.SUBPROCESS,
                        EngineFeature.SOCKETS,
                        EngineFeature.TLS,
                        EngineFeature.GAMEPAD,
                        EngineFeature.GPU_COMPUTE,
                        EngineFeature.HOT_RELOAD,
                        EngineFeature.AOT_NATIVE,
                        EngineFeature.JIT,
                        EngineFeature.REFLECTION,
                        EngineFeature.MEMORY_MAPPING,
                        EngineFeature.SHARED_MEMORY,
                        EngineFeature.CLIPBOARD,
                        EngineFeature.IME,
                        EngineFeature.POINTER_LOCK,
                        EngineFeature.VARIABLE_REFRESH_RATE,
                        EngineFeature.AUDIO_LOW_LATENCY,
                    ),
                emulated = setOf(EngineFeature.TOUCH, EngineFeature.HAPTICS),
                planned = setOf(EngineFeature.XR, EngineFeature.ACCESSIBILITY_BRIDGE),
                notes = "LWJGL desktop; Studio/toolchain host; first-class.",
            ),
            profileOf(
                kind = PlatformKind.ANDROID,
                wordBits = 64,
                limits = ResourceLimits(16, 512, 2048, 1024, 8192),
                full =
                    setOf(
                        EngineFeature.THREADS,
                        EngineFeature.SIMD,
                        EngineFeature.DYNAMIC_LOADING,
                        EngineFeature.SOCKETS,
                        EngineFeature.TLS,
                        EngineFeature.GAMEPAD,
                        EngineFeature.GYRO,
                        EngineFeature.TOUCH,
                        EngineFeature.HAPTICS,
                        EngineFeature.GPU_COMPUTE,
                        EngineFeature.HOT_RELOAD,
                        EngineFeature.AOT_NATIVE,
                        EngineFeature.MEMORY_MAPPING,
                        EngineFeature.CLIPBOARD,
                        EngineFeature.IME,
                        EngineFeature.ACCESSIBILITY_BRIDGE,
                        EngineFeature.PER_APP_LANGUAGE,
                        EngineFeature.POINTER_LOCK,
                        EngineFeature.VARIABLE_REFRESH_RATE,
                        EngineFeature.AUDIO_LOW_LATENCY,
                    ),
                emulated = setOf(EngineFeature.FILE_SYSTEM, EngineFeature.REFLECTION),
                planned = setOf(EngineFeature.XR, EngineFeature.JIT),
                notes = "GameActivity; scoped storage; no subprocess by policy.",
            ),
            profileOf(
                kind = PlatformKind.WEB_WASM,
                wordBits = 32,
                limits = ResourceLimits(8, 2048, 512, 256, 8192),
                full =
                    setOf(
                        EngineFeature.SIMD,
                        EngineFeature.TLS,
                        EngineFeature.GAMEPAD,
                        EngineFeature.TOUCH,
                        EngineFeature.GPU_COMPUTE,
                        EngineFeature.CLIPBOARD,
                        EngineFeature.IME,
                        EngineFeature.POINTER_LOCK,
                    ),
                emulated =
                    setOf(
                        EngineFeature.THREADS,
                        EngineFeature.FILE_SYSTEM,
                        EngineFeature.SOCKETS,
                        EngineFeature.HAPTICS,
                        EngineFeature.HOT_RELOAD,
                        EngineFeature.SHARED_MEMORY,
                        EngineFeature.AUDIO_LOW_LATENCY,
                    ),
                planned = setOf(EngineFeature.XR, EngineFeature.ACCESSIBILITY_BRIDGE, EngineFeature.GYRO),
                notes = "wasmJs after desktop/Android; workers + OPFS emulation.",
            ),
            profileOf(
                kind = PlatformKind.WEB_JS,
                wordBits = 32,
                limits = ResourceLimits(8, 1024, 512, 256, 8192),
                full =
                    setOf(
                        EngineFeature.TLS,
                        EngineFeature.GAMEPAD,
                        EngineFeature.TOUCH,
                        EngineFeature.CLIPBOARD,
                        EngineFeature.IME,
                        EngineFeature.POINTER_LOCK,
                    ),
                emulated =
                    setOf(
                        EngineFeature.THREADS,
                        EngineFeature.FILE_SYSTEM,
                        EngineFeature.SOCKETS,
                        EngineFeature.HAPTICS,
                        EngineFeature.HOT_RELOAD,
                        EngineFeature.GPU_COMPUTE,
                        EngineFeature.AUDIO_LOW_LATENCY,
                    ),
                planned = setOf(EngineFeature.XR, EngineFeature.ACCESSIBILITY_BRIDGE, EngineFeature.GYRO),
                notes = "js target for tooling/preview; wasm is the shipping web path.",
            ),
            profileOf(
                kind = PlatformKind.LINUX_NATIVE,
                wordBits = 64,
                limits = ResourceLimits(64, null, null, 4096, 16384),
                full =
                    setOf(
                        EngineFeature.THREADS,
                        EngineFeature.SIMD,
                        EngineFeature.FILE_SYSTEM,
                        EngineFeature.DYNAMIC_LOADING,
                        EngineFeature.SUBPROCESS,
                        EngineFeature.SOCKETS,
                        EngineFeature.TLS,
                        EngineFeature.GAMEPAD,
                        EngineFeature.GPU_COMPUTE,
                        EngineFeature.AOT_NATIVE,
                        EngineFeature.MEMORY_MAPPING,
                        EngineFeature.SHARED_MEMORY,
                        EngineFeature.POINTER_LOCK,
                        EngineFeature.VARIABLE_REFRESH_RATE,
                        EngineFeature.AUDIO_LOW_LATENCY,
                    ),
                emulated = setOf(EngineFeature.CLIPBOARD, EngineFeature.IME),
                planned =
                    setOf(
                        EngineFeature.XR,
                        EngineFeature.HOT_RELOAD,
                        EngineFeature.ACCESSIBILITY_BRIDGE,
                    ),
                notes = "linuxX64 Kotlin/Native; no JIT/reflection by design.",
            ),
            profileOf(
                kind = PlatformKind.IOS,
                wordBits = 64,
                limits = ResourceLimits(16, 1024, 2048, 1024, 8192),
                full =
                    setOf(
                        EngineFeature.THREADS,
                        EngineFeature.SIMD,
                        EngineFeature.SOCKETS,
                        EngineFeature.TLS,
                        EngineFeature.GAMEPAD,
                        EngineFeature.GYRO,
                        EngineFeature.TOUCH,
                        EngineFeature.HAPTICS,
                        EngineFeature.GPU_COMPUTE,
                        EngineFeature.AOT_NATIVE,
                        EngineFeature.MEMORY_MAPPING,
                        EngineFeature.CLIPBOARD,
                        EngineFeature.IME,
                        EngineFeature.ACCESSIBILITY_BRIDGE,
                        EngineFeature.PER_APP_LANGUAGE,
                        EngineFeature.VARIABLE_REFRESH_RATE,
                        EngineFeature.AUDIO_LOW_LATENCY,
                    ),
                emulated = setOf(EngineFeature.FILE_SYSTEM),
                planned = setOf(EngineFeature.XR),
                notes = "Last by decision; modelled so common code stays portable. No JIT/dynamic loading (store rules).",
            ),
        ).associateBy { it.kind }

    public fun profile(kind: PlatformKind): TargetCapabilityProfile = profiles.getValue(kind)

    public fun allProfiles(): List<TargetCapabilityProfile> = PlatformRollout.order.map { profile(it) }

    /** Negotiates [requests] against [kind]; duplicate features keep the strictest request. */
    public fun negotiate(
        kind: PlatformKind,
        requests: List<FeatureRequest>,
    ): NegotiationResult {
        val profile = profile(kind)
        val strictest = LinkedHashMap<EngineFeature, FeatureRequest>()
        for (request in requests) {
            val previous = strictest[request.feature]
            if (previous == null || (request.required && !previous.required)) {
                strictest[request.feature] = request
            }
        }
        val satisfied = mutableListOf<EngineFeature>()
        val degraded = mutableListOf<FeatureRequest>()
        val missing = mutableListOf<EngineFeature>()
        for (request in strictest.values) {
            when {
                profile.isUsable(request.feature) -> satisfied += request.feature
                request.required -> missing += request.feature
                else -> degraded += request
            }
        }
        return NegotiationResult(kind, satisfied, degraded, missing)
    }

    /**
     * Best target for [requests] among [candidates]: runnable targets first,
     * then highest score, then rollout order as the deterministic tie-break.
     */
    public fun bestTarget(
        requests: List<FeatureRequest>,
        candidates: List<PlatformKind> = PlatformRollout.order,
    ): NegotiationResult? {
        require(candidates.isNotEmpty()) { "at least one candidate target is required" }
        return candidates
            .map { negotiate(it, requests) }
            .sortedWith(
                compareByDescending<NegotiationResult> { it.canRun }
                    .thenByDescending { it.score(profile(it.kind)) }
                    .thenBy { PlatformRollout.order.indexOf(it.kind) },
            ).firstOrNull()
    }

    /** Features usable on every one of [kinds] — the safe common denominator. */
    public fun commonUsable(kinds: List<PlatformKind>): List<EngineFeature> {
        require(kinds.isNotEmpty()) { "at least one target is required" }
        return EngineFeature.entries.filter { feature -> kinds.all { profile(it).isUsable(feature) } }
    }

    /** Features whose support differs between two targets, with both grades. */
    public fun differences(
        first: PlatformKind,
        second: PlatformKind,
    ): List<Triple<EngineFeature, FeatureSupport, FeatureSupport>> =
        EngineFeature.entries.mapNotNull { feature ->
            val a = profile(first).support(feature)
            val b = profile(second).support(feature)
            if (a == b) null else Triple(feature, a, b)
        }

    /**
     * Merges a runtime-probed profile over the built-in one: probing can
     * downgrade (device lacks a gyro) but never upgrade past what the
     * target supports, so a buggy probe cannot enable impossible code paths.
     */
    public fun mergeProbed(
        kind: PlatformKind,
        probed: Map<EngineFeature, FeatureSupport>,
    ): TargetCapabilityProfile {
        val builtIn = profile(kind)
        val merged =
            EngineFeature.entries.associateWith { feature ->
                val probedSupport = probed[feature]
                if (probedSupport == null) {
                    builtIn.support(feature)
                } else {
                    FeatureSupport.worstOf(builtIn.support(feature), probedSupport)
                }
            }
        return builtIn.copy(features = merged)
    }
}

/**
 * Engine version with Ma3d's compatibility rule: semantic versioning where
 * 0.x may break on minor bumps (with migration), stable from 1.0.
 */
public data class EngineVersion(
    public val major: Int,
    public val minor: Int,
    public val patch: Int,
    public val prerelease: String = "",
) : Comparable<EngineVersion> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "version components must not be negative" }
        require(prerelease.isEmpty() || PRERELEASE_PATTERN.matches(prerelease)) {
            "prerelease must be dot-separated identifiers, was '$prerelease'"
        }
    }

    public val isStable: Boolean get() = major >= 1 && prerelease.isEmpty()

    override fun compareTo(other: EngineVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        // A release outranks any of its prereleases (semver rule).
        if (prerelease.isEmpty() && other.prerelease.isNotEmpty()) return 1
        if (prerelease.isNotEmpty() && other.prerelease.isEmpty()) return -1
        val mine = prerelease.split('.')
        val theirs = other.prerelease.split('.')
        for (index in 0 until minOf(mine.size, theirs.size)) {
            val a = mine[index]
            val b = theirs[index]
            val aNumber = a.toLongOrNull()
            val bNumber = b.toLongOrNull()
            val compared =
                when {
                    aNumber != null && bNumber != null -> aNumber.compareTo(bNumber)
                    aNumber != null -> -1 // numeric identifiers rank below alphanumeric
                    bNumber != null -> 1
                    else -> a.compareTo(b)
                }
            if (compared != 0) return compared
        }
        return mine.size.compareTo(theirs.size)
    }

    /**
     * True when a project saved by [savedBy] opens in this version without
     * migration: same major once stable; same major+minor while 0.x.
     */
    public fun canOpenProjectSavedBy(savedBy: EngineVersion): Boolean =
        when {
            savedBy > this -> false
            major >= 1 -> savedBy.major == major
            else -> savedBy.major == 0 && savedBy.minor == minor
        }

    override fun toString(): String = if (prerelease.isEmpty()) "$major.$minor.$patch" else "$major.$minor.$patch-$prerelease"

    public companion object {
        private val PRERELEASE_PATTERN: Regex = Regex("[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*")

        public fun parse(text: String): EngineVersion {
            val trimmed = text.trim().removePrefix("v")
            val dash = trimmed.indexOf('-')
            val core = if (dash >= 0) trimmed.substring(0, dash) else trimmed
            val prerelease = if (dash >= 0) trimmed.substring(dash + 1) else ""
            val parts = core.split('.')
            require(parts.size == 3) { "version must be major.minor.patch, was '$text'" }
            val numbers =
                parts.map { part ->
                    part.toIntOrNull()?.takeIf { it >= 0 && part == it.toString() }
                        ?: throw IllegalArgumentException("bad version component '$part' in '$text'")
                }
            return EngineVersion(numbers[0], numbers[1], numbers[2], prerelease)
        }
    }
}
