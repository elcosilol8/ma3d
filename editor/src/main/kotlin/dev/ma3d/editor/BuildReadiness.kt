package dev.ma3d.editor

import kotlin.math.roundToInt

/*
 * Wave-9 build readiness: a deterministic pre-build audit over the live
 * session (scene, scripts, assets, visual graph, profiler window).
 *
 * Emanuel's decisions honoured here: desktop and Android first, web
 * later (the three profiles exist so budgets can be compared, web is
 * not a shipping target yet); assets cook from open formats to Ma3d's
 * own; zero telemetry — this report never leaves the machine; no AI in
 * Studio — every check is a documented rule over measured data, and an
 * empty profiler window reports "unverified" instead of inventing a
 * frame time.
 */

/** Export targets Studio budgets against; web is comparison-only for now. */
public enum class BuildPlatform(
    public val labelKey: String,
    public val maxNodes: Int,
    public val maxCookedBytes: Long,
    public val frameBudgetMs: Double,
    public val maxMeanDrawCalls: Double,
    public val runtimeOverheadBytes: Long,
) {
    DESKTOP("build.platform.desktop", 20_000, 2_147_483_648L, 16.7, 2_000.0, 48L * 1024 * 1024),
    ANDROID("build.platform.android", 8_000, 512L * 1024 * 1024, 16.7, 800.0, 32L * 1024 * 1024),
    WEB("build.platform.web", 4_000, 128L * 1024 * 1024, 16.7, 400.0, 24L * 1024 * 1024),
    ;

    public fun label(locale: StudioLocale): String = StudioStrings.text(locale, labelKey)

    public companion object {
        public fun fromName(name: String): BuildPlatform? = entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }
}

/** Severity of one readiness check; blockers stop the build. */
public enum class BuildCheckSeverity(
    public val scoreCost: Int,
) {
    BLOCKER(25),
    WARNING(6),
    INFO(0),
    PASS(0),
}

/** One measured readiness check with a localised message. */
public data class BuildCheck(
    public val code: String,
    public val severity: BuildCheckSeverity,
    public val messageKey: String,
    public val args: Map<String, Any> = emptyMap(),
    public val measured: Double? = null,
    public val limit: Double? = null,
) {
    /** Measured/limit when both exist (1.0 = exactly at budget). */
    public val budgetRatio: Double?
        get() = if (measured != null && limit != null && limit > 0.0) measured / limit else null

    public val isOverBudget: Boolean get() = (budgetRatio ?: 0.0) > 1.0

    public fun message(locale: StudioLocale): String = StudioStrings.text(locale, messageKey, args)
}

/** Overall build verdict derived from the worst check severity. */
public enum class BuildVerdict(
    public val labelKey: String,
) {
    READY("build.verdict.ready"),
    WARNINGS("build.verdict.warnings"),
    BLOCKED("build.verdict.blocked"),
    ;

    public fun label(locale: StudioLocale): String = StudioStrings.text(locale, labelKey)
}

/** Cooked-size estimate for one asset kind, from measured source bytes. */
public data class CookedKindEstimate(
    public val kind: AssetKind,
    public val assetCount: Int,
    public val sourceBytes: Long,
    public val cookedBytes: Long,
) {
    public val ratio: Double get() = if (sourceBytes == 0L) 0.0 else cookedBytes.toDouble() / sourceBytes
}

/** Full readiness report for one platform over one live session. */
public data class BuildReadinessReport(
    public val sceneName: String,
    public val projectName: String,
    public val platform: BuildPlatform,
    public val checks: List<BuildCheck>,
    public val cookedByKind: List<CookedKindEstimate>,
    public val nodeCount: Int,
    public val assetCount: Int,
    public val scriptLineCount: Int,
    public val profilerFrameCount: Int,
    public val profilerP95Ms: Double?,
) {
    public val blockers: List<BuildCheck> get() = checks.filter { it.severity == BuildCheckSeverity.BLOCKER }
    public val warnings: List<BuildCheck> get() = checks.filter { it.severity == BuildCheckSeverity.WARNING }
    public val passed: List<BuildCheck> get() = checks.filter { it.severity == BuildCheckSeverity.PASS }

    public val verdict: BuildVerdict
        get() =
            when {
                blockers.isNotEmpty() -> BuildVerdict.BLOCKED
                warnings.isNotEmpty() -> BuildVerdict.WARNINGS
                else -> BuildVerdict.READY
            }

    /** 0..100, blockers cost more than warnings; never negative. */
    public val score: Int
        get() = (100 - checks.sumOf { it.severity.scoreCost }).coerceIn(0, 100)

    public val cookedBytes: Long get() = cookedByKind.sumOf { it.cookedBytes }
    public val sourceBytes: Long get() = cookedByKind.sumOf { it.sourceBytes }
    public val packageBytes: Long get() = cookedBytes + platform.runtimeOverheadBytes
    public val cookedBudgetRatio: Double get() = cookedBytes.toDouble() / platform.maxCookedBytes

    /** Deterministic next actions, most valuable first, localised. */
    public fun recommendations(locale: StudioLocale): List<String> {
        val codes = checks.map { it.code }.toSet()
        val out = mutableListOf<String>()
        if ("assets.broken" in codes || "visual.errors" in codes) {
            out.add(StudioStrings.text(locale, "build.rec.fixVisual"))
        }
        if ("assets.dirty" in codes) out.add(StudioStrings.text(locale, "build.rec.reimport"))
        if ("scene.dirty" in codes || "scripts.dirty" in codes) {
            out.add(StudioStrings.text(locale, "build.rec.save"))
        }
        if ("profiler.empty" in codes) out.add(StudioStrings.text(locale, "build.rec.recordProfiler"))
        return out
    }

    /** Worst checks first: blockers, warnings, then passes by code. */
    public fun checksBySeverity(): List<BuildCheck> = checks.sortedWith(compareBy<BuildCheck> { it.severity.ordinal }.thenBy { it.code })

    public fun markdown(locale: StudioLocale): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val lines = mutableListOf<String>()
        lines.add(
            "# " +
                text(
                    "build.reportTitle",
                    mapOf("scene" to sceneName, "platform" to platform.label(locale)),
                ),
        )
        lines.add("")
        lines.add("- ${text("build.score")}: $score/100 — ${verdict.label(locale)}")
        lines.add("- ${text("diag.nodes")}: $nodeCount")
        lines.add("- ${text("assetsDeep.total")}: $assetCount")
        lines.add("- ${text("build.cookedEstimate")}: ${formatBytes(cookedBytes)}")
        lines.add("- ${text("build.packageEstimate")}: ${formatBytes(packageBytes)}")
        if (profilerP95Ms != null) {
            lines.add("- p95: ${formatDecimal(profilerP95Ms)} ms ($profilerFrameCount)")
        } else {
            lines.add("- ${text("build.noProfiler")}")
        }
        lines.add("")
        lines.add("## ${text("build.checks")}")
        for (check in checksBySeverity()) {
            val mark =
                when (check.severity) {
                    BuildCheckSeverity.BLOCKER -> "✗"
                    BuildCheckSeverity.WARNING -> "!"
                    BuildCheckSeverity.INFO -> "i"
                    BuildCheckSeverity.PASS -> "✓"
                }
            lines.add("- [$mark] ${check.message(locale)}")
        }
        val recs = recommendations(locale)
        if (recs.isNotEmpty()) {
            lines.add("")
            lines.add("## ${text("bundle.recommendations")}")
            for (rec in recs) lines.add("- $rec")
        }
        return lines.joinToString("\n") + "\n"
    }

    /** Machine-readable report; keys are stable English identifiers. */
    public fun json(): String {
        val checkJson =
            checksBySeverity().joinToString(",") { check ->
                "{\"code\":\"${check.code}\",\"severity\":\"${check.severity.name}\"," +
                    "\"measured\":${check.measured ?: "null"},\"limit\":${check.limit ?: "null"}}"
            }
        return "{" +
            "\"scene\":\"${escapeJson(sceneName)}\"," +
            "\"project\":\"${escapeJson(projectName)}\"," +
            "\"platform\":\"${platform.name}\"," +
            "\"verdict\":\"${verdict.name}\",\"score\":$score," +
            "\"nodes\":$nodeCount,\"assets\":$assetCount," +
            "\"scriptLines\":$scriptLineCount," +
            "\"cookedBytes\":$cookedBytes,\"packageBytes\":$packageBytes," +
            "\"profilerFrames\":$profilerFrameCount," +
            "\"profilerP95Ms\":${profilerP95Ms ?: "null"}," +
            "\"checks\":[$checkJson]}"
    }
}

/** Delta between two readiness reports (same or different platform). */
public data class BuildReadinessDelta(
    public val scoreDelta: Int,
    public val blockerDelta: Int,
    public val warningDelta: Int,
    public val cookedBytesDelta: Long,
    public val nodeDelta: Int,
    public val fixedCodes: List<String>,
    public val newCodes: List<String>,
) {
    public val improved: Boolean get() = scoreDelta > 0 && blockerDelta <= 0
}

/**
 * The audit itself. All inputs are the live models the panels already
 * hold; nothing is sampled, seeded or fetched.
 */
public object BuildReadiness {
    /** Cooked/source byte factor per kind (documented estimate, not a cook). */
    public fun cookedFactor(kind: AssetKind): Double =
        when (kind) {
            AssetKind.TEXTURE -> 0.50
            AssetKind.MESH -> 0.80
            AssetKind.AUDIO -> 0.35
            AssetKind.ANIMATION -> 0.70
            AssetKind.FONT -> 0.90
            AssetKind.SCRIPT -> 0.60
            AssetKind.SCENE -> 0.85
            AssetKind.PREFAB -> 0.85
            AssetKind.UNKNOWN -> 1.00
        }

    public fun estimateCooked(assets: List<SourceAsset>): List<CookedKindEstimate> =
        assets
            .groupBy { it.kind }
            .entries
            .map { (kind, group) ->
                val source = group.sumOf { it.sizeBytes }
                CookedKindEstimate(
                    kind = kind,
                    assetCount = group.size,
                    sourceBytes = source,
                    cookedBytes = (source * cookedFactor(kind)).roundToInt().toLong(),
                )
            }.sortedByDescending { it.cookedBytes }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // audit rule table: one block per surface
    public fun audit(
        session: EditorSession,
        assets: AssetStudioSession,
        platform: BuildPlatform = BuildPlatform.DESKTOP,
        visualGraph: VisualGraph? = null,
        profiler: LiveProfiler? = null,
        componentStore: EntityComponentStore? = null,
    ): BuildReadinessReport {
        val snapshot = SessionDiagnostics.snapshot(session, componentStore)
        val allAssets = assets.allAssets()
        val cooked = estimateCooked(allAssets)
        val cookedBytes = cooked.sumOf { it.cookedBytes }
        val checks = mutableListOf<BuildCheck>()

        // Scene shape.
        if (snapshot.nodeCount <= 1) {
            checks.add(
                BuildCheck("scene.empty", BuildCheckSeverity.WARNING, "build.issue.emptyScene"),
            )
        } else {
            checks.add(
                BuildCheck(
                    "scene.nodes",
                    if (snapshot.nodeCount > platform.maxNodes) {
                        BuildCheckSeverity.WARNING
                    } else {
                        BuildCheckSeverity.PASS
                    },
                    "build.issue.nodeBudget",
                    mapOf(
                        "measured" to snapshot.nodeCount,
                        "limit" to platform.maxNodes,
                        "platform" to platform.name.lowercase(),
                    ),
                    measured = snapshot.nodeCount.toDouble(),
                    limit = platform.maxNodes.toDouble(),
                ),
            )
        }
        if (snapshot.isDirty) {
            checks.add(
                BuildCheck(
                    "scene.dirty",
                    BuildCheckSeverity.WARNING,
                    "build.issue.sceneDirty",
                    mapOf("scene" to snapshot.sceneName),
                ),
            )
        }
        if (snapshot.duplicateNames.isNotEmpty()) {
            checks.add(
                BuildCheck(
                    "scene.duplicateNames",
                    BuildCheckSeverity.WARNING,
                    "build.issue.duplicateNames",
                    mapOf("count" to snapshot.duplicateNames.size),
                    measured = snapshot.duplicateNames.size.toDouble(),
                ),
            )
        }

        // Scripts.
        val dirtyScripts = snapshot.scripts.count { it.isDirty }
        if (dirtyScripts > 0) {
            checks.add(
                BuildCheck(
                    "scripts.dirty",
                    BuildCheckSeverity.WARNING,
                    "build.issue.dirtyScripts",
                    mapOf("count" to dirtyScripts),
                    measured = dirtyScripts.toDouble(),
                ),
            )
        }
        for (script in snapshot.scripts.filter { it.lineCount > LARGE_SCRIPT_LINES }) {
            checks.add(
                BuildCheck(
                    "scripts.large",
                    BuildCheckSeverity.INFO,
                    "build.issue.largeScript",
                    mapOf("path" to script.path, "count" to script.lineCount),
                    measured = script.lineCount.toDouble(),
                    limit = LARGE_SCRIPT_LINES.toDouble(),
                ),
            )
        }

        // Assets.
        val broken = assets.brokenAssets().size
        val dirty = allAssets.count { it.isDirty }
        val unknown = allAssets.count { it.kind == AssetKind.UNKNOWN }
        if (allAssets.isEmpty()) {
            checks.add(
                BuildCheck("assets.empty", BuildCheckSeverity.WARNING, "build.issue.noAssets"),
            )
        }
        if (broken > 0) {
            checks.add(
                BuildCheck(
                    "assets.broken",
                    BuildCheckSeverity.BLOCKER,
                    "build.issue.brokenAssets",
                    mapOf("count" to broken),
                    measured = broken.toDouble(),
                ),
            )
        }
        if (dirty > 0) {
            checks.add(
                BuildCheck(
                    "assets.dirty",
                    BuildCheckSeverity.WARNING,
                    "build.issue.dirtyAssets",
                    mapOf("count" to dirty),
                    measured = dirty.toDouble(),
                ),
            )
        }
        if (unknown > 0) {
            checks.add(
                BuildCheck(
                    "assets.unknown",
                    BuildCheckSeverity.INFO,
                    "build.issue.unknownAssets",
                    mapOf("count" to unknown),
                    measured = unknown.toDouble(),
                ),
            )
        }
        checks.add(
            BuildCheck(
                "assets.cookedBudget",
                if (cookedBytes > platform.maxCookedBytes) {
                    BuildCheckSeverity.BLOCKER
                } else {
                    BuildCheckSeverity.PASS
                },
                "build.issue.assetBudget",
                mapOf(
                    "measured" to formatBytes(cookedBytes),
                    "limit" to formatBytes(platform.maxCookedBytes),
                    "platform" to platform.name.lowercase(),
                ),
                measured = cookedBytes.toDouble(),
                limit = platform.maxCookedBytes.toDouble(),
            ),
        )

        // Visual graph.
        if (visualGraph != null) {
            val issues = visualGraph.validate()
            val errors = issues.count { it.isError }
            if (errors > 0) {
                checks.add(
                    BuildCheck(
                        "visual.errors",
                        BuildCheckSeverity.BLOCKER,
                        "build.issue.visualErrors",
                        mapOf("count" to errors),
                        measured = errors.toDouble(),
                    ),
                )
            }
            val reachable = visualGraph.execReachable()
            val unreachable =
                visualGraph.nodes.count { it.kind.isStatement && it.id !in reachable }
            if (unreachable > 0) {
                checks.add(
                    BuildCheck(
                        "visual.unreachable",
                        BuildCheckSeverity.WARNING,
                        "build.issue.visualUnreachable",
                        mapOf("count" to unreachable),
                        measured = unreachable.toDouble(),
                    ),
                )
            }
            if (errors == 0 && unreachable == 0) {
                checks.add(
                    BuildCheck(
                        "visual.clean",
                        BuildCheckSeverity.PASS,
                        "visual.noIssues",
                        measured = visualGraph.nodes.size.toDouble(),
                    ),
                )
            }
        }

        // Profiler: honest empty state, never an invented frame time.
        val frameCount = profiler?.size ?: 0
        val p95 = if (profiler != null && !profiler.isEmpty) profiler.stats().p95Ms else null
        if (profiler == null || profiler.isEmpty) {
            checks.add(
                BuildCheck("profiler.empty", BuildCheckSeverity.WARNING, "build.noProfiler"),
            )
        } else {
            val stats = profiler.stats()
            checks.add(
                BuildCheck(
                    "profiler.frameBudget",
                    if (stats.p95Ms > platform.frameBudgetMs) {
                        BuildCheckSeverity.WARNING
                    } else {
                        BuildCheckSeverity.PASS
                    },
                    "build.issue.frameBudget",
                    mapOf(
                        "measured" to formatDecimal(stats.p95Ms),
                        "limit" to formatDecimal(platform.frameBudgetMs),
                        "platform" to platform.name.lowercase(),
                    ),
                    measured = stats.p95Ms,
                    limit = platform.frameBudgetMs,
                ),
            )
            val meanDraw = profiler.meanDrawCalls()
            checks.add(
                BuildCheck(
                    "profiler.drawCalls",
                    if (meanDraw > platform.maxMeanDrawCalls) {
                        BuildCheckSeverity.WARNING
                    } else {
                        BuildCheckSeverity.PASS
                    },
                    "build.issue.drawCalls",
                    mapOf(
                        "measured" to formatDecimal(meanDraw),
                        "limit" to formatDecimal(platform.maxMeanDrawCalls),
                        "platform" to platform.name.lowercase(),
                    ),
                    measured = meanDraw,
                    limit = platform.maxMeanDrawCalls,
                ),
            )
        }

        return BuildReadinessReport(
            sceneName = snapshot.sceneName,
            projectName = snapshot.projectName,
            platform = platform,
            checks = checks,
            cookedByKind = cooked,
            nodeCount = snapshot.nodeCount,
            assetCount = allAssets.size,
            scriptLineCount = snapshot.scripts.sumOf { it.lineCount },
            profilerFrameCount = frameCount,
            profilerP95Ms = p95,
        )
    }

    /** Audits every platform over the same live inputs, desktop first. */
    public fun auditAllPlatforms(
        session: EditorSession,
        assets: AssetStudioSession,
        visualGraph: VisualGraph? = null,
        profiler: LiveProfiler? = null,
        componentStore: EntityComponentStore? = null,
    ): List<BuildReadinessReport> =
        BuildPlatform.entries.map { platform ->
            audit(session, assets, platform, visualGraph, profiler, componentStore)
        }

    public fun compare(
        before: BuildReadinessReport,
        after: BuildReadinessReport,
    ): BuildReadinessDelta {
        val beforeProblems =
            before.checks
                .filter { it.severity == BuildCheckSeverity.BLOCKER || it.severity == BuildCheckSeverity.WARNING }
                .map { it.code }
                .toSet()
        val afterProblems =
            after.checks
                .filter { it.severity == BuildCheckSeverity.BLOCKER || it.severity == BuildCheckSeverity.WARNING }
                .map { it.code }
                .toSet()
        return BuildReadinessDelta(
            scoreDelta = after.score - before.score,
            blockerDelta = after.blockers.size - before.blockers.size,
            warningDelta = after.warnings.size - before.warnings.size,
            cookedBytesDelta = after.cookedBytes - before.cookedBytes,
            nodeDelta = after.nodeCount - before.nodeCount,
            fixedCodes = (beforeProblems - afterProblems).sorted(),
            newCodes = (afterProblems - beforeProblems).sorted(),
        )
    }

    public const val LARGE_SCRIPT_LINES: Int = 2_000
}

/** Bounded history of readiness audits, for trend display in Studio. */
public class BuildReadinessHistory(
    public val capacity: Int = 32,
) {
    private val reports = ArrayDeque<BuildReadinessReport>()

    init {
        require(capacity > 0) { "history capacity must be positive" }
    }

    public val size: Int get() = reports.size

    public fun record(report: BuildReadinessReport): BuildReadinessReport {
        reports.addLast(report)
        while (reports.size > capacity) reports.removeFirst()
        return report
    }

    public fun latest(): BuildReadinessReport? = reports.lastOrNull()

    public fun latestFor(platform: BuildPlatform): BuildReadinessReport? = reports.lastOrNull { it.platform == platform }

    public fun all(): List<BuildReadinessReport> = reports.toList()

    /** Score series for [platform], oldest first (sparkline data). */
    public fun scoreSeries(platform: BuildPlatform): List<Int> = reports.filter { it.platform == platform }.map { it.score }

    /** Delta of the two most recent audits for [platform], if both exist. */
    public fun lastDelta(platform: BuildPlatform): BuildReadinessDelta? {
        val series = reports.filter { it.platform == platform }
        if (series.size < 2) return null
        return BuildReadiness.compare(series[series.size - 2], series.last())
    }

    public fun clear() {
        reports.clear()
    }
}

/** Human byte size with one decimal, shared by wave-9 panels/reports. */
public fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KiB", "MiB", "GiB", "TiB")
    var value = bytes.toDouble()
    var unit = "B"
    for (candidate in units) {
        value /= 1024.0
        unit = candidate
        if (value < 1024.0) break
    }
    return "${formatDecimal(value)} $unit"
}

/** Locale-independent decimal with at most two fraction digits. */
public fun formatDecimal(value: Double): String {
    if (!value.isFinite()) return "—"
    val rounded = (value * 100).roundToInt() / 100.0
    return if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        rounded.toString()
    }
}

internal fun escapeJson(text: String): String =
    text
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
