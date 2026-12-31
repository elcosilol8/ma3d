package dev.ma3d.content

import kotlin.math.abs

/*
 * Asset validation: the checks a content pipeline runs BEFORE cooking, so
 * broken assets fail with a readable report instead of a black texture or
 * a NaN-propagating mesh at runtime.
 *
 * - Meshes: degenerate triangles, duplicated vertices, non-manifold and
 *   boundary edges, inconsistent winding, non-unit/zero normals, UVs far
 *   outside [0,1], non-finite positions, triangle/vertex budgets.
 * - Textures: power-of-two expectations, fully transparent / single-colour
 *   images (usually a broken export), alpha that is present but unused,
 *   mip-chain size accounting, byte budgets.
 * - Audio: clipping, silence, DC offset, channel/sample-rate sanity.
 * - Paths/names: the naming rules the cook graph and asset browser rely on
 *   (lowercase, no spaces, known extension, no traversal).
 *
 * Every check returns [ValidationIssue]s with severity and a fix hint; a
 * [ValidationReport] aggregates them. Nothing here mutates the asset.
 */

/** How serious a validation issue is. */
public enum class ValidationSeverity {
    INFO,
    WARNING,
    ERROR,
}

/** One validation finding about one asset. */
public data class ValidationIssue(
    public val severity: ValidationSeverity,
    public val assetId: String,
    public val code: String,
    public val message: String,
    public val fixHint: String = "",
) {
    /** `ERROR mesh/crate [degenerate-triangles] 12 degenerate… (fix: …)` */
    public fun describe(): String {
        val base = "${severity.name} $assetId [$code] $message"
        return if (fixHint.isEmpty()) base else "$base (fix: $fixHint)"
    }
}

/** Aggregated validation result for one or many assets. */
public data class ValidationReport(
    public val issues: List<ValidationIssue>,
) {
    public val errors: List<ValidationIssue>
        get() = issues.filter { it.severity == ValidationSeverity.ERROR }
    public val warnings: List<ValidationIssue>
        get() = issues.filter { it.severity == ValidationSeverity.WARNING }
    public val infos: List<ValidationIssue>
        get() = issues.filter { it.severity == ValidationSeverity.INFO }

    /** True when nothing blocks cooking (warnings allowed). */
    public val isCookable: Boolean
        get() = errors.isEmpty()

    /** Issues for one asset, worst first. */
    public fun forAsset(assetId: String): List<ValidationIssue> = issues.filter { it.assetId == assetId }.sortedByDescending { it.severity }

    /** Asset ids with at least one error, sorted. */
    public fun failingAssets(): List<String> = errors.map { it.assetId }.distinct().sorted()

    /** Counts by issue code, for pipeline dashboards. */
    public fun countsByCode(): Map<String, Int> = issues.groupingBy { it.code }.eachCount().toSortedMap()

    /** Deterministic multi-line report, errors first. */
    public fun describe(): String {
        if (issues.isEmpty()) return "validation: clean"
        val sorted =
            issues.sortedWith(
                compareByDescending<ValidationIssue> { it.severity }
                    .thenBy { it.assetId }
                    .thenBy { it.code },
            )
        val builder = StringBuilder()
        builder.append("validation: ").append(errors.size).append(" error(s), ")
        builder.append(warnings.size).append(" warning(s), ")
        builder.append(infos.size).append(" info\n")
        for (issue in sorted) {
            builder.append(issue.describe()).append('\n')
        }
        return builder.toString()
    }

    /** Merges two reports. */
    public operator fun plus(other: ValidationReport): ValidationReport = ValidationReport(issues + other.issues)

    public companion object {
        public val CLEAN: ValidationReport = ValidationReport(emptyList())
    }
}

/** Budgets a mesh/texture/audio asset is validated against. */
public data class AssetBudgets(
    public val maxTriangles: Int = 250_000,
    public val maxVertices: Int = 500_000,
    public val maxTextureBytes: Long = 64L * 1024 * 1024,
    public val maxTextureDimension: Int = 8192,
    public val requirePowerOfTwoTextures: Boolean = true,
    public val maxAudioSeconds: Double = 600.0,
) {
    init {
        require(maxTriangles > 0 && maxVertices > 0) { "mesh budgets must be positive" }
        require(maxTextureBytes > 0 && maxTextureDimension > 0) { "texture budgets must be positive" }
    }

    public companion object {
        /** Tight budgets for mobile targets. */
        public val MOBILE: AssetBudgets =
            AssetBudgets(
                maxTriangles = 60_000,
                maxVertices = 120_000,
                maxTextureBytes = 16L * 1024 * 1024,
                maxTextureDimension = 2048,
            )

        /** Generous budgets for desktop targets. */
        public val DESKTOP: AssetBudgets = AssetBudgets()
    }
}

/** Mesh validation over [AttributedMesh] (and plain [MeshData] via adapter). */
public object MeshValidator {
    /** Validates [mesh] as asset [assetId] against [budgets]. */
    public fun validate(
        assetId: String,
        mesh: AttributedMesh,
        budgets: AssetBudgets = AssetBudgets.DESKTOP,
    ): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()

        fun issue(
            severity: ValidationSeverity,
            code: String,
            message: String,
            fix: String = "",
        ) {
            issues += ValidationIssue(severity, assetId, code, message, fix)
        }
        if (mesh.positions.isEmpty()) {
            issue(ValidationSeverity.ERROR, "empty-mesh", "mesh has no vertices", "re-export the mesh")
            return ValidationReport(issues)
        }
        if (mesh.indices.isEmpty()) {
            issue(ValidationSeverity.ERROR, "no-triangles", "mesh has vertices but no triangles")
        }
        if (mesh.triangleCount > budgets.maxTriangles) {
            issue(
                ValidationSeverity.ERROR,
                "triangle-budget",
                "${mesh.triangleCount} triangles over budget ${budgets.maxTriangles}",
                "decimate or split the mesh",
            )
        }
        if (mesh.vertexCount > budgets.maxVertices) {
            issue(
                ValidationSeverity.ERROR,
                "vertex-budget",
                "${mesh.vertexCount} vertices over budget ${budgets.maxVertices}",
            )
        }
        val nonFinite = mesh.positions.count { !it.isFinite() }
        if (nonFinite > 0) {
            issue(
                ValidationSeverity.ERROR,
                "non-finite-positions",
                "$nonFinite vertices have NaN/infinite coordinates",
                "check the exporter for unapplied modifiers",
            )
        }
        val degenerate = countDegenerateTriangles(mesh)
        if (degenerate > 0) {
            issue(
                ValidationSeverity.WARNING,
                "degenerate-triangles",
                "$degenerate degenerate (zero-area) triangles",
                "run mesh cleanup / merge by distance",
            )
        }
        val duplicates = countDuplicateVertices(mesh)
        if (duplicates > 0) {
            val ratio = duplicates.toFloat() / mesh.vertexCount
            issue(
                if (ratio > 0.25f) ValidationSeverity.WARNING else ValidationSeverity.INFO,
                "duplicate-vertices",
                "$duplicates vertices duplicate another vertex position",
                "weld vertices before export",
            )
        }
        val edgeStats = edgeStatistics(mesh)
        if (edgeStats.nonManifoldEdges > 0) {
            issue(
                ValidationSeverity.WARNING,
                "non-manifold-edges",
                "${edgeStats.nonManifoldEdges} edges shared by 3+ triangles",
                "fix overlapping geometry",
            )
        }
        if (edgeStats.boundaryEdges > 0) {
            issue(
                ValidationSeverity.INFO,
                "boundary-edges",
                "${edgeStats.boundaryEdges} boundary edges (open mesh)",
                "expected for sheets/terrain; close the mesh for solids",
            )
        }
        if (edgeStats.inconsistentWinding > 0) {
            issue(
                ValidationSeverity.WARNING,
                "inconsistent-winding",
                "${edgeStats.inconsistentWinding} edges wound inconsistently",
                "recalculate normals / make faces consistent",
            )
        }
        validateNormals(assetId, mesh, issues)
        validateUvs(assetId, mesh, issues)
        val (min, max) = mesh.bounds()
        val extent = max - min
        if (extent.x == 0f && extent.y == 0f && extent.z == 0f) {
            issue(ValidationSeverity.ERROR, "zero-extent", "all vertices share one point")
        } else if (maxOf(extent.x, extent.y, extent.z) > 10_000f) {
            issue(
                ValidationSeverity.WARNING,
                "huge-extent",
                "mesh spans ${maxOf(extent.x, extent.y, extent.z)} units",
                "check export scale (cm vs m)",
            )
        }
        return ValidationReport(issues)
    }

    /** Validates a plain [MeshData] (no UVs/colours) by adapting it. */
    public fun validate(
        assetId: String,
        mesh: MeshData,
        budgets: AssetBudgets = AssetBudgets.DESKTOP,
    ): ValidationReport =
        validate(
            assetId,
            AttributedMesh(mesh.positions, mesh.indices, mesh.normals),
            budgets,
        )

    /** Triangles with repeated indices or (near) zero area. */
    public fun countDegenerateTriangles(mesh: AttributedMesh): Int {
        var count = 0
        var i = 0
        while (i + 2 < mesh.indices.size) {
            val a = mesh.indices[i]
            val b = mesh.indices[i + 1]
            val c = mesh.indices[i + 2]
            if (a == b || b == c || a == c) {
                count++
            } else {
                val ab = mesh.positions[b] - mesh.positions[a]
                val ac = mesh.positions[c] - mesh.positions[a]
                if (ab.cross(ac).lengthSquared() < 1e-14f) count++
            }
            i += 3
        }
        return count
    }

    /** Vertices whose exact position already appeared earlier. */
    public fun countDuplicateVertices(mesh: AttributedMesh): Int {
        val seen = HashSet<Triple<Float, Float, Float>>()
        var duplicates = 0
        for (position in mesh.positions) {
            if (!seen.add(Triple(position.x, position.y, position.z))) duplicates++
        }
        return duplicates
    }

    /** Edge topology summary of a mesh. */
    public data class EdgeStatistics(
        public val totalEdges: Int,
        public val boundaryEdges: Int,
        public val nonManifoldEdges: Int,
        public val inconsistentWinding: Int,
    )

    /**
     * Classifies undirected edges: boundary (1 triangle), manifold (2,
     * opposite directions), inconsistent winding (2, same direction),
     * non-manifold (3+).
     */
    public fun edgeStatistics(mesh: AttributedMesh): EdgeStatistics {
        val usesByEdge = mutableMapOf<Pair<Int, Int>, Int>()
        val directionByEdge = mutableMapOf<Pair<Int, Int>, Int>()
        var i = 0
        while (i + 2 < mesh.indices.size) {
            val a = mesh.indices[i]
            val b = mesh.indices[i + 1]
            val c = mesh.indices[i + 2]
            for ((from, to) in listOf(a to b, b to c, c to a)) {
                val key = if (from < to) from to to else to to from
                val direction = if (from < to) 1 else -1
                usesByEdge[key] = (usesByEdge[key] ?: 0) + 1
                directionByEdge[key] = (directionByEdge[key] ?: 0) + direction
            }
            i += 3
        }
        var boundary = 0
        var nonManifold = 0
        var inconsistent = 0
        for ((key, uses) in usesByEdge) {
            when {
                uses == 1 -> boundary++
                uses > 2 -> nonManifold++
                (directionByEdge[key] ?: 0) != 0 -> inconsistent++
            }
        }
        return EdgeStatistics(usesByEdge.size, boundary, nonManifold, inconsistent)
    }

    private fun validateNormals(
        assetId: String,
        mesh: AttributedMesh,
        issues: MutableList<ValidationIssue>,
    ) {
        if (mesh.normals.isEmpty()) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.WARNING,
                    assetId,
                    "missing-normals",
                    "mesh has no normals; lighting will be flat or wrong",
                    "export normals or generate them in the cook step",
                )
            return
        }
        if (mesh.normals.size != mesh.positions.size) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    assetId,
                    "normal-count-mismatch",
                    "${mesh.normals.size} normals for ${mesh.positions.size} vertices",
                )
            return
        }
        var zero = 0
        var nonUnit = 0
        for (normal in mesh.normals) {
            val length = normal.length()
            if (length < 1e-6f) {
                zero++
            } else if (abs(length - 1f) > 0.01f) {
                nonUnit++
            }
        }
        if (zero > 0) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.WARNING,
                    assetId,
                    "zero-normals",
                    "$zero zero-length normals",
                    "recalculate normals",
                )
        }
        if (nonUnit > 0) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.INFO,
                    assetId,
                    "non-unit-normals",
                    "$nonUnit normals are not unit length (renderer normalises)",
                )
        }
    }

    private fun validateUvs(
        assetId: String,
        mesh: AttributedMesh,
        issues: MutableList<ValidationIssue>,
    ) {
        if (mesh.uvs.isEmpty()) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.INFO,
                    assetId,
                    "missing-uvs",
                    "mesh has no UVs; textured materials will not map",
                )
            return
        }
        if (mesh.uvs.size != mesh.positions.size) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    assetId,
                    "uv-count-mismatch",
                    "${mesh.uvs.size} UVs for ${mesh.positions.size} vertices",
                )
            return
        }
        var outside = 0
        var nonFinite = 0
        for (uv in mesh.uvs) {
            if (!uv.isFinite()) {
                nonFinite++
            } else if (uv.x < -0.001f || uv.x > 1.001f || uv.y < -0.001f || uv.y > 1.001f) {
                outside++
            }
        }
        if (nonFinite > 0) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.ERROR,
                    assetId,
                    "non-finite-uvs",
                    "$nonFinite UVs are NaN/infinite",
                )
        }
        if (outside > 0) {
            issues +=
                ValidationIssue(
                    ValidationSeverity.INFO,
                    assetId,
                    "uvs-outside-unit",
                    "$outside UVs outside [0,1] (tiling wrap expected?)",
                )
        }
    }
}

/** Texture validation over [TextureData]. */
public object TextureValidator {
    /** Validates [texture] as asset [assetId] against [budgets]. */
    public fun validate(
        assetId: String,
        texture: TextureData,
        budgets: AssetBudgets = AssetBudgets.DESKTOP,
        expectAlpha: Boolean = false,
    ): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()

        fun issue(
            severity: ValidationSeverity,
            code: String,
            message: String,
            fix: String = "",
        ) {
            issues += ValidationIssue(severity, assetId, code, message, fix)
        }
        if (texture.width > budgets.maxTextureDimension || texture.height > budgets.maxTextureDimension) {
            issue(
                ValidationSeverity.ERROR,
                "texture-dimension-budget",
                "${texture.width}x${texture.height} over max dimension ${budgets.maxTextureDimension}",
                "downscale the source texture",
            )
        }
        val mipBytes = mipChainBytes(texture.width, texture.height)
        if (mipBytes > budgets.maxTextureBytes) {
            issue(
                ValidationSeverity.ERROR,
                "texture-byte-budget",
                "mip chain needs $mipBytes bytes, budget ${budgets.maxTextureBytes}",
                "reduce resolution or use block compression",
            )
        }
        if (budgets.requirePowerOfTwoTextures &&
            (!isPowerOfTwo(texture.width) || !isPowerOfTwo(texture.height))
        ) {
            issue(
                ValidationSeverity.WARNING,
                "non-power-of-two",
                "${texture.width}x${texture.height} is not power-of-two",
                "resize to a power of two for mip/wrap support",
            )
        }
        val stats = alphaStatistics(texture)
        if (stats.fullyTransparent) {
            issue(
                ValidationSeverity.ERROR,
                "fully-transparent",
                "every texel has alpha 0 (broken export?)",
                "check the alpha channel in the source file",
            )
        } else if (expectAlpha && stats.fullyOpaque) {
            issue(
                ValidationSeverity.WARNING,
                "alpha-expected-but-opaque",
                "material expects alpha but the texture is fully opaque",
            )
        } else if (!expectAlpha && !stats.fullyOpaque && stats.minAlpha == stats.maxAlpha) {
            issue(
                ValidationSeverity.INFO,
                "constant-alpha",
                "alpha is a constant ${stats.minAlpha}; an opaque format would be smaller",
            )
        }
        if (isSingleColour(texture)) {
            issue(
                ValidationSeverity.WARNING,
                "single-colour",
                "texture is one flat colour; a material constant would do",
                "replace with a colour parameter",
            )
        }
        return ValidationReport(issues)
    }

    /** True for 1, 2, 4, 8, … (0 and negatives are false). */
    public fun isPowerOfTwo(value: Int): Boolean = value > 0 && (value and (value - 1)) == 0

    /** RGBA8 bytes of the full mip chain for a [width]x[height] texture. */
    public fun mipChainBytes(
        width: Int,
        height: Int,
    ): Long {
        var total = 0L
        var w = width
        var h = height
        while (true) {
            total += w.toLong() * h.toLong() * 4L
            if (w == 1 && h == 1) break
            w = maxOf(1, w / 2)
            h = maxOf(1, h / 2)
        }
        return total
    }

    /** Alpha channel summary. */
    public data class AlphaStatistics(
        public val minAlpha: Int,
        public val maxAlpha: Int,
        public val meanAlpha: Double,
        public val transparentTexels: Int,
        public val totalTexels: Int,
    ) {
        public val fullyTransparent: Boolean
            get() = maxAlpha == 0
        public val fullyOpaque: Boolean
            get() = minAlpha == 255
    }

    /** Scans the alpha channel of [texture]. */
    public fun alphaStatistics(texture: TextureData): AlphaStatistics {
        var min = 255
        var max = 0
        var sum = 0L
        var transparent = 0
        var offset = 3
        while (offset < texture.rgba.size) {
            val alpha = texture.rgba[offset].toInt() and 0xFF
            if (alpha < min) min = alpha
            if (alpha > max) max = alpha
            sum += alpha
            if (alpha == 0) transparent++
            offset += 4
        }
        val total = texture.width * texture.height
        return AlphaStatistics(min, max, sum.toDouble() / total, transparent, total)
    }

    /** True when every texel is identical. */
    public fun isSingleColour(texture: TextureData): Boolean {
        if (texture.rgba.size <= 4) return true
        val r = texture.rgba[0]
        val g = texture.rgba[1]
        val b = texture.rgba[2]
        val a = texture.rgba[3]
        var offset = 4
        while (offset < texture.rgba.size) {
            if (texture.rgba[offset] != r ||
                texture.rgba[offset + 1] != g ||
                texture.rgba[offset + 2] != b ||
                texture.rgba[offset + 3] != a
            ) {
                return false
            }
            offset += 4
        }
        return true
    }
}

/** Audio validation over decoded [WavData]. */
public object AudioValidator {
    /** Validates [audio] as asset [assetId] against [budgets]. */
    public fun validate(
        assetId: String,
        audio: WavData,
        budgets: AssetBudgets = AssetBudgets.DESKTOP,
    ): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()

        fun issue(
            severity: ValidationSeverity,
            code: String,
            message: String,
            fix: String = "",
        ) {
            issues += ValidationIssue(severity, assetId, code, message, fix)
        }
        if (audio.channels !in 1..2) {
            issue(
                ValidationSeverity.WARNING,
                "unusual-channels",
                "${audio.channels} channels (engine mixes mono/stereo)",
            )
        }
        if (audio.sampleRate !in setOf(22050, 32000, 44100, 48000, 96000)) {
            issue(
                ValidationSeverity.INFO,
                "unusual-sample-rate",
                "sample rate ${audio.sampleRate} Hz will be resampled",
            )
        }
        val seconds =
            if (audio.sampleRate > 0) audio.frameCount.toDouble() / audio.sampleRate else 0.0
        if (seconds > budgets.maxAudioSeconds) {
            issue(
                ValidationSeverity.WARNING,
                "audio-too-long",
                "clip is ${seconds.toInt()}s, budget ${budgets.maxAudioSeconds.toInt()}s",
                "stream long audio instead of loading it whole",
            )
        }
        if (audio.samples.isEmpty()) {
            issue(ValidationSeverity.ERROR, "empty-audio", "no samples decoded")
            return ValidationReport(issues)
        }
        var peak = 0f
        var sum = 0.0
        var clipped = 0
        var silent = 0
        for (sample in audio.samples) {
            val magnitude = abs(sample)
            if (magnitude > peak) peak = magnitude
            sum += sample
            if (magnitude >= 0.999f) clipped++
            if (magnitude < 0.0001f) silent++
        }
        val mean = sum / audio.samples.size
        if (peak < 0.0001f) {
            issue(ValidationSeverity.ERROR, "silent-audio", "clip is silent", "check the export")
        } else if (peak < 0.05f) {
            issue(
                ValidationSeverity.WARNING,
                "quiet-audio",
                "peak level is only $peak",
                "normalise the clip",
            )
        }
        if (clipped > audio.samples.size / 1000 + 4) {
            issue(
                ValidationSeverity.WARNING,
                "clipping",
                "$clipped samples at full scale",
                "lower the gain before export",
            )
        }
        if (abs(mean) > 0.01) {
            issue(
                ValidationSeverity.WARNING,
                "dc-offset",
                "mean sample value $mean indicates DC offset",
                "apply a DC-removal filter",
            )
        }
        val silentRatio = silent.toFloat() / audio.samples.size
        if (silentRatio > 0.9f && peak >= 0.0001f) {
            issue(
                ValidationSeverity.INFO,
                "mostly-silence",
                "${(silentRatio * 100).toInt()}% of samples are silent",
                "trim leading/trailing silence",
            )
        }
        return ValidationReport(issues)
    }
}

/**
 * Asset path/name rules shared by the cook graph, the asset browser and
 * reference discovery: forward slashes, lowercase file names, no spaces,
 * known extension, no traversal or absolute paths.
 */
public object AssetPathRules {
    /** Extensions the pipeline knows how to cook. */
    public val KNOWN_EXTENSIONS: Set<String> = ReferenceDiscovery.ASSET_EXTENSIONS

    /** Validates one asset [path]; assetId in issues is the path itself. */
    public fun validate(path: String): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()

        fun issue(
            severity: ValidationSeverity,
            code: String,
            message: String,
            fix: String = "",
        ) {
            issues += ValidationIssue(severity, path, code, message, fix)
        }
        if (path.isBlank()) {
            issue(ValidationSeverity.ERROR, "blank-path", "asset path is blank")
            return ValidationReport(issues)
        }
        if (path.contains('\\')) {
            issue(
                ValidationSeverity.WARNING,
                "backslash-path",
                "path uses backslashes",
                "use forward slashes so references resolve on every OS",
            )
        }
        if (path.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(path)) {
            issue(ValidationSeverity.ERROR, "absolute-path", "asset paths must be project-relative")
        }
        val segments = path.replace('\\', '/').split('/')
        if (segments.any { it == ".." }) {
            issue(ValidationSeverity.ERROR, "path-traversal", "path escapes the project root")
        }
        if (segments.any { it.isEmpty() }) {
            issue(ValidationSeverity.WARNING, "empty-segment", "path has an empty segment (//)")
        }
        val fileName = segments.last()
        if (fileName.any { it.isWhitespace() }) {
            issue(
                ValidationSeverity.WARNING,
                "spaces-in-name",
                "file name contains spaces",
                "rename with underscores",
            )
        }
        if (fileName != fileName.lowercase()) {
            issue(
                ValidationSeverity.INFO,
                "uppercase-name",
                "file name is not lowercase",
                "lowercase names avoid case-sensitivity surprises",
            )
        }
        val extension = fileName.substringAfterLast('.', "")
        if (extension.isEmpty()) {
            issue(ValidationSeverity.ERROR, "missing-extension", "asset has no file extension")
        } else if (extension.lowercase() !in KNOWN_EXTENSIONS) {
            issue(
                ValidationSeverity.WARNING,
                "unknown-extension",
                "no importer registered for .$extension",
            )
        }
        if (fileName.startsWith(".")) {
            issue(ValidationSeverity.WARNING, "hidden-file", "asset file name starts with a dot")
        }
        return ValidationReport(issues)
    }

    /** Validates many paths and also flags case-insensitive collisions. */
    public fun validateAll(paths: List<String>): ValidationReport {
        var report = ValidationReport.CLEAN
        for (path in paths) {
            report += validate(path)
        }
        val byLowercase = paths.groupBy { it.lowercase() }
        for ((lowercase, group) in byLowercase.entries.sortedBy { it.key }) {
            if (group.distinct().size > 1) {
                report +=
                    ValidationReport(
                        listOf(
                            ValidationIssue(
                                ValidationSeverity.ERROR,
                                lowercase,
                                "case-collision",
                                "paths collide case-insensitively: ${group.sorted()}",
                                "rename so paths differ by more than case",
                            ),
                        ),
                    )
            }
        }
        val duplicates = paths.groupingBy { it }.eachCount().filterValues { it > 1 }
        for ((path, count) in duplicates.entries.sortedBy { it.key }) {
            report +=
                ValidationReport(
                    listOf(
                        ValidationIssue(
                            ValidationSeverity.ERROR,
                            path,
                            "duplicate-path",
                            "path appears $count times",
                        ),
                    ),
                )
        }
        return report
    }
}
