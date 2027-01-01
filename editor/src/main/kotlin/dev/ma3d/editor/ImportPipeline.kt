package dev.ma3d.editor

/**
 * Asset import pipeline model for Studio: per-type import settings,
 * presets, dependency-aware incremental reimport planning, validation,
 * and the UI state model (queue, progress, cancel, errors) the GUI renders.
 *
 * Decisions honored: assets in open formats cooked to Ma3d's own format;
 * zero telemetry (import stats stay local); no AI in Studio (validation is
 * deterministic rules, suggestions are rule-based and explainable).
 */

public enum class AssetKind {
    TEXTURE,
    MESH,
    AUDIO,
    ANIMATION,
    FONT,
    SCRIPT,
    SCENE,
    PREFAB,
    UNKNOWN,
    ;

    public companion object {
        public fun fromExtension(path: String): AssetKind =
            when (path.substringAfterLast('.', "").lowercase()) {
                "png", "jpg", "jpeg", "webp", "ktx2", "basis", "tga", "bmp" -> TEXTURE
                "gltf", "glb", "obj", "fbx", "dae" -> MESH
                "wav", "ogg", "mp3", "flac", "opus" -> AUDIO
                "anim", "bvh" -> ANIMATION
                "ttf", "otf", "woff2" -> FONT
                "rot" -> SCRIPT
                "ma3dscene" -> SCENE
                "ma3dprefab" -> PREFAB
                else -> UNKNOWN
            }
    }
}

public enum class TextureCompression {
    NONE,
    BC7,
    ASTC,
    ETC2,
    BASIS_UNIVERSAL,
}

public enum class TextureColorSpace {
    SRGB,
    LINEAR,
}

public data class TextureImportSettings(
    public val compression: TextureCompression = TextureCompression.BASIS_UNIVERSAL,
    public val colorSpace: TextureColorSpace = TextureColorSpace.SRGB,
    public val generateMipmaps: Boolean = true,
    public val maxSize: Int = 2048,
    public val isNormalMap: Boolean = false,
    public val wrapRepeat: Boolean = true,
) {
    init {
        require(maxSize in listOf(256, 512, 1024, 2048, 4096, 8192)) { "maxSize must be a power-of-two cap" }
        require(!isNormalMap || colorSpace == TextureColorSpace.LINEAR) {
            "normal maps must be linear, not sRGB"
        }
    }

    /** Estimated cooked size for a source of [width]x[height] (rough, for budgets). */
    public fun estimatedCookedBytes(
        width: Int,
        height: Int,
    ): Long {
        val cappedWidth = minOf(width, maxSize)
        val cappedHeight = minOf(height, maxSize)
        val pixels = cappedWidth.toLong() * cappedHeight
        val bytesPerPixel =
            when (compression) {
                TextureCompression.NONE -> 4.0
                TextureCompression.BC7 -> 1.0
                TextureCompression.ASTC -> 1.0
                TextureCompression.ETC2 -> 0.5
                TextureCompression.BASIS_UNIVERSAL -> 0.5
            }
        val mipFactor = if (generateMipmaps) 1.33 else 1.0
        return (pixels * bytesPerPixel * mipFactor).toLong()
    }
}

public data class MeshImportSettings(
    public val scaleFactor: Float = 1f,
    public val generateTangents: Boolean = true,
    public val generateLightmapUvs: Boolean = false,
    public val weldVertices: Boolean = true,
    public val optimizeForCache: Boolean = true,
    public val importAnimations: Boolean = true,
    public val importMaterials: Boolean = true,
    public val lodLevels: Int = 3,
) {
    init {
        require(scaleFactor > 0f) { "scaleFactor must be positive" }
        require(lodLevels in 0..6) { "lodLevels must be in [0, 6]" }
    }
}

public enum class AudioCompression {
    NONE_PCM,
    VORBIS,
    OPUS,
    ADPCM,
}

public data class AudioImportSettings(
    public val compression: AudioCompression = AudioCompression.VORBIS,
    public val quality: Float = 0.7f,
    public val forceMono: Boolean = false,
    public val normalize: Boolean = false,
    public val streamFromDisk: Boolean = false,
    public val loopPointsFromFile: Boolean = true,
) {
    init {
        require(quality in 0f..1f) { "quality must be in [0, 1]" }
    }

    /** Short effects load into memory; long music streams. Rule, explainable. */
    public fun shouldStream(durationSeconds: Double): Boolean = streamFromDisk || durationSeconds > 30.0
}

public data class AssetImportSettings(
    public val texture: TextureImportSettings = TextureImportSettings(),
    public val mesh: MeshImportSettings = MeshImportSettings(),
    public val audio: AudioImportSettings = AudioImportSettings(),
) {
    /** Stable fingerprint: changing any setting changes the hash, forcing reimport. */
    public fun fingerprint(): String =
        "tex:${texture.compression}:${texture.colorSpace}:${texture.generateMipmaps}:${texture.maxSize}:" +
            "${texture.isNormalMap}:${texture.wrapRepeat}|" +
            "mesh:${mesh.scaleFactor}:${mesh.generateTangents}:${mesh.generateLightmapUvs}:${mesh.weldVertices}:" +
            "${mesh.optimizeForCache}:${mesh.importAnimations}:${mesh.importMaterials}:${mesh.lodLevels}|" +
            "audio:${audio.compression}:${audio.quality}:${audio.forceMono}:${audio.normalize}:" +
            "${audio.streamFromDisk}:${audio.loopPointsFromFile}"
}

/** Named settings presets; applying one is an explicit, undoable edit. */
public object ImportPresets {
    public val names: List<String> = listOf("default", "mobile", "desktop-ultra", "pixel-art", "ui")

    public fun preset(name: String): AssetImportSettings =
        when (name) {
            "mobile" ->
                AssetImportSettings(
                    texture = TextureImportSettings(TextureCompression.ASTC, maxSize = 1024),
                    mesh = MeshImportSettings(lodLevels = 4),
                    audio = AudioImportSettings(AudioCompression.OPUS, quality = 0.5f),
                )
            "desktop-ultra" ->
                AssetImportSettings(
                    texture = TextureImportSettings(TextureCompression.BC7, maxSize = 4096),
                    mesh = MeshImportSettings(lodLevels = 2),
                    audio = AudioImportSettings(AudioCompression.VORBIS, quality = 0.9f),
                )
            "pixel-art" ->
                AssetImportSettings(
                    texture =
                        TextureImportSettings(
                            compression = TextureCompression.NONE,
                            generateMipmaps = false,
                            maxSize = 512,
                        ),
                )
            "ui" ->
                AssetImportSettings(
                    texture =
                        TextureImportSettings(
                            compression = TextureCompression.BASIS_UNIVERSAL,
                            generateMipmaps = false,
                            wrapRepeat = false,
                        ),
                )
            else -> AssetImportSettings()
        }

    /** Rule-based preset suggestion from file name hints; always overridable. */
    public fun suggestFor(path: String): String {
        val lower = path.lowercase()
        return when {
            "normal" in lower || "_n." in lower -> "default"
            "ui/" in lower || "icon" in lower -> "ui"
            "pixel" in lower -> "pixel-art"
            else -> "default"
        }
    }

    /** Settings adjusted for a normal-map texture (linear, no sRGB). */
    public fun forNormalMap(base: AssetImportSettings): AssetImportSettings =
        base.copy(
            texture =
                base.texture.copy(
                    colorSpace = TextureColorSpace.LINEAR,
                    isNormalMap = true,
                ),
        )
}

/** One source asset known to the project, with its import state. */
public data class SourceAsset(
    public val path: String,
    public val kind: AssetKind,
    public val contentHash: String,
    public val sizeBytes: Long,
    public val settings: AssetImportSettings = AssetImportSettings(),
    /** Paths this asset depends on (material -> textures, scene -> prefabs). */
    public val dependencies: List<String> = emptyList(),
    /** Hash of source+settings at last successful import; null = never imported. */
    public val lastImportedFingerprint: String? = null,
) {
    init {
        require(path.isNotBlank()) { "asset path must not be blank" }
        require(sizeBytes >= 0) { "sizeBytes must not be negative" }
    }

    public fun currentFingerprint(): String = contentHash + "|" + settings.fingerprint()

    public val isDirty: Boolean get() = lastImportedFingerprint != currentFingerprint()

    public fun cookedPath(): String = "cooked/" + path.substringBeforeLast('.') + ".ma3dasset"
}

public enum class ImportIssueSeverity {
    ERROR,
    WARNING,
    INFO,
}

public data class ImportIssue(
    public val path: String,
    public val severity: ImportIssueSeverity,
    public val problem: String,
    public val fixHint: String? = null,
)

/** Deterministic validation rules; every issue explains itself and its fix. */
public object ImportValidation {
    public fun validate(
        asset: SourceAsset,
        textureWidth: Int? = null,
        textureHeight: Int? = null,
        audioDurationSeconds: Double? = null,
        triangleCount: Long? = null,
    ): List<ImportIssue> {
        val issues = mutableListOf<ImportIssue>()
        val lower = asset.path.lowercase()
        if (asset.kind == AssetKind.UNKNOWN) {
            issues.add(
                ImportIssue(
                    asset.path,
                    ImportIssueSeverity.WARNING,
                    "unknown asset type; it will be copied as-is",
                    "rename with a known extension or remove from the project",
                ),
            )
        }
        if (asset.kind == AssetKind.TEXTURE) {
            if (("normal" in lower || "_n." in lower) && !asset.settings.texture.isNormalMap) {
                issues.add(
                    ImportIssue(
                        asset.path,
                        ImportIssueSeverity.WARNING,
                        "file name suggests a normal map but settings say sRGB color",
                        "enable 'normal map' (linear) in import settings",
                    ),
                )
            }
            if (textureWidth != null && textureHeight != null) {
                if (!isPowerOfTwo(textureWidth) || !isPowerOfTwo(textureHeight)) {
                    issues.add(
                        ImportIssue(
                            asset.path,
                            ImportIssueSeverity.INFO,
                            "non-power-of-two texture ${textureWidth}x$textureHeight",
                            "fine on modern GPUs; mipmaps still generated",
                        ),
                    )
                }
                if (maxOf(textureWidth, textureHeight) > asset.settings.texture.maxSize) {
                    issues.add(
                        ImportIssue(
                            asset.path,
                            ImportIssueSeverity.INFO,
                            "texture will be capped at ${asset.settings.texture.maxSize}px",
                            null,
                        ),
                    )
                }
            }
        }
        if (asset.kind == AssetKind.AUDIO && audioDurationSeconds != null) {
            if (audioDurationSeconds > 30.0 && !asset.settings.audio.shouldStream(audioDurationSeconds)) {
                issues.add(
                    ImportIssue(
                        asset.path,
                        ImportIssueSeverity.WARNING,
                        "long audio loaded fully into memory",
                        "enable streaming",
                    ),
                )
            }
            if (audioDurationSeconds < 0.05) {
                issues.add(
                    ImportIssue(
                        asset.path,
                        ImportIssueSeverity.WARNING,
                        "suspiciously short audio clip",
                        "check the export; it may be truncated",
                    ),
                )
            }
        }
        if (asset.kind == AssetKind.MESH && triangleCount != null && triangleCount > 2_000_000) {
            issues.add(
                ImportIssue(
                    asset.path,
                    ImportIssueSeverity.WARNING,
                    "mesh has $triangleCount triangles",
                    "consider LODs or decimation for mobile targets",
                ),
            )
        }
        if (asset.sizeBytes > 256L * 1024 * 1024) {
            issues.add(
                ImportIssue(
                    asset.path,
                    ImportIssueSeverity.ERROR,
                    "source asset larger than 256 MB",
                    "split or compress the source before importing",
                ),
            )
        }
        return issues
    }

    private fun isPowerOfTwo(value: Int): Boolean = value > 0 && (value and (value - 1)) == 0
}

/** One planned import step, in dependency order. */
public data class ImportStep(
    public val path: String,
    public val reason: String,
    public val estimatedBytes: Long,
)

/**
 * Incremental import planning: only dirty assets and their dependents
 * reimport, dependencies first, deterministic order. This is the plan the
 * UI shows before running ("3 assets to import, 12 MB") and the executor
 * follows; cancelling mid-plan leaves already-imported assets valid.
 */
public object ImportPlanner {
    public fun plan(assets: List<SourceAsset>): List<ImportStep> {
        val byPath = assets.associateBy { it.path }
        val dirty = assets.filter { it.isDirty }.map { it.path }.toMutableSet()
        // Dependents of dirty assets must reimport too (transitively).
        var changed = true
        while (changed) {
            changed = false
            for (asset in assets) {
                if (asset.path !in dirty && asset.dependencies.any { it in dirty }) {
                    dirty.add(asset.path)
                    changed = true
                }
            }
        }
        val ordered = mutableListOf<ImportStep>()
        val visited = mutableSetOf<String>()
        val visiting = mutableSetOf<String>()

        fun visit(path: String) {
            if (path in visited) return
            require(visiting.add(path)) { "asset dependency cycle involving '$path'" }
            val asset = byPath[path]
            if (asset != null) {
                for (dependency in asset.dependencies.sorted()) {
                    visit(dependency)
                }
                if (path in dirty) {
                    val reason =
                        when {
                            asset.lastImportedFingerprint == null -> "never imported"
                            asset.isDirty -> "source or settings changed"
                            else -> "dependency changed"
                        }
                    ordered.add(ImportStep(path, reason, asset.sizeBytes))
                }
            }
            visiting.remove(path)
            visited.add(path)
        }
        for (asset in assets.sortedBy { it.path }) {
            visit(asset.path)
        }
        return ordered
    }

    /** Assets that can be skipped entirely (clean and no dirty dependencies). */
    public fun upToDate(assets: List<SourceAsset>): List<String> {
        val planned = plan(assets).map { it.path }.toSet()
        return assets.map { it.path }.filter { it !in planned }.sorted()
    }

    /** Missing dependency paths referenced but not present in the project. */
    public fun missingDependencies(assets: List<SourceAsset>): List<Pair<String, String>> {
        val present = assets.map { it.path }.toSet()
        return assets
            .flatMap { asset -> asset.dependencies.filter { it !in present }.map { asset.path to it } }
            .sortedWith(compareBy({ it.first }, { it.second }))
    }
}

public enum class ImportJobState {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    SKIPPED,
}

public data class ImportJob(
    public val path: String,
    public val state: ImportJobState = ImportJobState.QUEUED,
    public val progress: Float = 0f,
    public val error: String? = null,
    public val issues: List<ImportIssue> = emptyList(),
) {
    init {
        require(progress in 0f..1f) { "progress must be in [0, 1]" }
    }
}

/**
 * UI model for an import run: job list, overall progress, cancellation,
 * error summary. The GUI renders this; the executor mutates it through
 * these methods only, so state transitions stay legal by construction.
 */
public class ImportRunModel(
    steps: List<ImportStep>,
) {
    private val jobs = LinkedHashMap<String, ImportJob>()
    public var cancelRequested: Boolean = false
        private set

    init {
        for (step in steps) {
            jobs[step.path] = ImportJob(step.path)
        }
    }

    public fun jobs(): List<ImportJob> = jobs.values.toList()

    public fun job(path: String): ImportJob? = jobs[path]

    public val totalJobs: Int get() = jobs.size

    public val finishedJobs: Int
        get() =
            jobs.values.count {
                it.state == ImportJobState.SUCCEEDED ||
                    it.state == ImportJobState.FAILED ||
                    it.state == ImportJobState.CANCELLED ||
                    it.state == ImportJobState.SKIPPED
            }

    /** Overall progress in [0, 1], counting partial progress of running jobs. */
    public val overallProgress: Float
        get() {
            if (jobs.isEmpty()) return 1f
            val sum =
                jobs.values.sumOf { job ->
                    when (job.state) {
                        ImportJobState.SUCCEEDED, ImportJobState.FAILED,
                        ImportJobState.CANCELLED, ImportJobState.SKIPPED,
                        -> 1.0
                        ImportJobState.RUNNING -> job.progress.toDouble()
                        ImportJobState.QUEUED -> 0.0
                    }
                }
            return (sum / jobs.size).toFloat()
        }

    public val isFinished: Boolean get() = finishedJobs == jobs.size

    public val hasFailures: Boolean get() = jobs.values.any { it.state == ImportJobState.FAILED }

    public fun startJob(path: String) {
        val job = jobs[path] ?: return
        check(job.state == ImportJobState.QUEUED) { "job '$path' is not queued" }
        jobs[path] = job.copy(state = ImportJobState.RUNNING, progress = 0f)
    }

    public fun reportProgress(
        path: String,
        progress: Float,
    ) {
        val job = jobs[path] ?: return
        if (job.state != ImportJobState.RUNNING) return
        jobs[path] = job.copy(progress = progress.coerceIn(0f, 1f))
    }

    public fun succeedJob(
        path: String,
        issues: List<ImportIssue> = emptyList(),
    ) {
        val job = jobs[path] ?: return
        jobs[path] = job.copy(state = ImportJobState.SUCCEEDED, progress = 1f, issues = issues)
    }

    public fun failJob(
        path: String,
        error: String,
        issues: List<ImportIssue> = emptyList(),
    ) {
        val job = jobs[path] ?: return
        jobs[path] = job.copy(state = ImportJobState.FAILED, error = error, issues = issues)
    }

    /** Dependents of a failed job are skipped, with the reason recorded. */
    public fun skipDependentsOf(
        failedPath: String,
        assets: List<SourceAsset>,
    ): List<String> {
        val skipped = mutableListOf<String>()
        var changed = true
        val blocked = mutableSetOf(failedPath)
        while (changed) {
            changed = false
            for (asset in assets) {
                val job = jobs[asset.path] ?: continue
                if (job.state == ImportJobState.QUEUED && asset.dependencies.any { it in blocked }) {
                    jobs[asset.path] =
                        job.copy(
                            state = ImportJobState.SKIPPED,
                            error = "dependency failed: ${asset.dependencies.first { it in blocked }}",
                        )
                    blocked.add(asset.path)
                    skipped.add(asset.path)
                    changed = true
                }
            }
        }
        return skipped
    }

    /** Requests cancellation: queued jobs cancel immediately, running ones finish their step. */
    public fun requestCancel() {
        cancelRequested = true
        for ((path, job) in jobs) {
            if (job.state == ImportJobState.QUEUED) {
                jobs[path] = job.copy(state = ImportJobState.CANCELLED)
            }
        }
    }

    public fun summary(): String {
        val succeeded = jobs.values.count { it.state == ImportJobState.SUCCEEDED }
        val failed = jobs.values.count { it.state == ImportJobState.FAILED }
        val cancelled = jobs.values.count { it.state == ImportJobState.CANCELLED }
        val skipped = jobs.values.count { it.state == ImportJobState.SKIPPED }
        return "imported $succeeded, failed $failed, skipped $skipped, cancelled $cancelled of ${jobs.size}"
    }

    public fun allIssues(): List<ImportIssue> =
        jobs.values
            .flatMap { it.issues }
            .sortedWith(compareBy({ it.severity.ordinal }, { it.path }))
}
