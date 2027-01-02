package dev.ma3d.editor

/*
 * Studio report bundle (wave 8): one measured health picture across
 * session diagnostics, profiler, assets and visual script.
 *
 * Each surface already reports its own numbers honestly; the bundle is
 * what a bug report or a milestone check pastes: overall health as the
 * weighted mean of the surfaces that actually have data (an empty
 * profiler window is excluded, not scored zero), every issue from
 * every surface in one severity order, and deterministic
 * recommendations derived from measured thresholds — each one naming
 * the number that triggered it, so it can be argued with.
 *
 * No AI and no telemetry: the bundle is computed locally from the
 * models passed in and rendered as Markdown/JSON text the user copies.
 */

/** One surface's contribution to the bundle. */
public data class SurfaceHealth(
    public val surfaceKey: String,
    public val healthScore: Int?,
    public val weight: Double,
    public val headline: String,
) {
    /** True when the surface had data and counts toward the overall. */
    public val hasData: Boolean get() = healthScore != null
}

/** One issue from any surface, normalised for the merged list. */
public data class BundleIssue(
    public val surfaceKey: String,
    public val severity: DiagnosticSeverity,
    public val code: String,
    public val message: String,
)

/** A deterministic recommendation with the measured trigger value. */
public data class BundleRecommendation(
    public val messageKey: String,
    public val args: Map<String, Any> = emptyMap(),
    public val priority: Int,
) {
    public fun message(locale: StudioLocale): String = StudioStrings.text(locale, messageKey, args)
}

/** The merged report; render with [StudioReportBundle.markdown]. */
public data class ReportBundle(
    public val overallHealth: Int,
    public val surfaces: List<SurfaceHealth>,
    public val issues: List<BundleIssue>,
    public val recommendations: List<BundleRecommendation>,
    public val sceneName: String,
    public val nodeCount: Int,
    public val assetCount: Int,
    public val profilerFrames: Int,
    public val visualNodes: Int,
) {
    public val errorCount: Int
        get() = issues.count { it.severity == DiagnosticSeverity.ERROR }
    public val warningCount: Int
        get() = issues.count { it.severity == DiagnosticSeverity.WARNING }
}

/** Bundle computation over the four measured surfaces. */
@Suppress("TooManyFunctions") // one aggregation surface
public object StudioReportBundle {
    /**
     * Builds the bundle. [profiler] may be an empty report (excluded
     * from the weighted mean); [visual] metrics contribute through
     * their issue/error counts.
     */
    public fun build(
        diagnostics: SessionSnapshot,
        profiler: ProfilerDeepReport,
        assets: AssetInsightsReport,
        visual: VisualGraphMetrics,
        locale: StudioLocale,
    ): ReportBundle {
        val surfaces =
            listOf(
                SurfaceHealth(
                    surfaceKey = "panel.diagnostics",
                    healthScore = diagnostics.healthScore,
                    weight = 3.0,
                    headline =
                        StudioStrings.text(
                            locale,
                            "bundle.headline.diagnostics",
                            mapOf(
                                "nodes" to diagnostics.nodeCount,
                                "issues" to diagnostics.issues.size,
                            ),
                        ),
                ),
                SurfaceHealth(
                    surfaceKey = "panel.profilerDeep",
                    healthScore = profilerHealth(profiler),
                    weight = 2.0,
                    headline =
                        if (profiler.hasData) {
                            StudioStrings.text(
                                locale,
                                "bundle.headline.profiler",
                                mapOf(
                                    "frames" to profiler.frameCount,
                                    "p95" to "%.2f".format(profiler.stats.p95Ms),
                                ),
                            )
                        } else {
                            StudioStrings.text(locale, "profiler.empty")
                        },
                ),
                SurfaceHealth(
                    surfaceKey = "panel.assetInsights",
                    healthScore = if (assets.totalAssets == 0) null else assets.healthScore,
                    weight = 2.0,
                    headline =
                        StudioStrings.text(
                            locale,
                            "bundle.headline.assets",
                            mapOf(
                                "count" to assets.totalAssets,
                                "broken" to assets.broken.size,
                            ),
                        ),
                ),
                SurfaceHealth(
                    surfaceKey = "panel.visualSync",
                    healthScore = visualHealth(visual),
                    weight = 1.0,
                    headline =
                        StudioStrings.text(
                            locale,
                            "bundle.headline.visual",
                            mapOf(
                                "nodes" to visual.nodeCount,
                                "issues" to visual.issueCount,
                            ),
                        ),
                ),
            )
        val issues = mergedIssues(diagnostics, assets, visual, locale)
        return ReportBundle(
            overallHealth = overallHealth(surfaces),
            surfaces = surfaces,
            issues = issues,
            recommendations = recommendations(diagnostics, profiler, assets, visual),
            sceneName = diagnostics.sceneName,
            nodeCount = diagnostics.nodeCount,
            assetCount = assets.totalAssets,
            profilerFrames = profiler.frameCount,
            visualNodes = visual.nodeCount,
        )
    }

    /** Weighted mean over surfaces with data; 100 when none have data. */
    public fun overallHealth(surfaces: List<SurfaceHealth>): Int {
        val active = surfaces.filter { it.hasData }
        if (active.isEmpty()) return 100
        val weighted = active.sumOf { (it.healthScore ?: 0) * it.weight }
        val weights = active.sumOf { it.weight }
        return (weighted / weights).toInt().coerceIn(0, 100)
    }

    /**
     * Profiler health from budget pressure and stability: start at
     * 100, deduct over-budget share and a stability penalty. Null for
     * an empty window (excluded, never scored as failure).
     */
    public fun profilerHealth(profiler: ProfilerDeepReport): Int? {
        if (!profiler.hasData) return null
        val overBudgetPenalty = (profiler.stats.overBudgetPercent * 0.6).toInt()
        val stabilityPenalty =
            when (profiler.stability) {
                FrameStability.LOCKED, FrameStability.STABLE -> 0
                FrameStability.JITTERY -> 8
                FrameStability.SPIKY -> 18
                FrameStability.OVER_BUDGET -> 30
                FrameStability.NO_DATA -> 0
            }
        val streakPenalty = minOf(15, profiler.longestStreak * 2)
        return (100 - overBudgetPenalty - stabilityPenalty - streakPenalty).coerceIn(0, 100)
    }

    /** Visual health: errors cost like diagnostics errors, warnings less. */
    public fun visualHealth(visual: VisualGraphMetrics): Int {
        val warnings = visual.issueCount - visual.errorCount
        val unreachablePenalty = minOf(10, visual.unreachableStatements.size * 2)
        return (
            100 - visual.errorCount * DiagnosticSeverity.ERROR.scoreCost -
                warnings * DiagnosticSeverity.WARNING.scoreCost - unreachablePenalty
        ).coerceIn(0, 100)
    }

    private fun mergedIssues(
        diagnostics: SessionSnapshot,
        assets: AssetInsightsReport,
        visual: VisualGraphMetrics,
        locale: StudioLocale,
    ): List<BundleIssue> {
        val issues = mutableListOf<BundleIssue>()
        for (issue in diagnostics.issues) {
            issues +=
                BundleIssue(
                    "panel.diagnostics",
                    issue.severity,
                    issue.code,
                    issue.message(locale),
                )
        }
        for (issue in assets.issues) {
            issues +=
                BundleIssue(
                    "panel.assetInsights",
                    issue.severity,
                    issue.code,
                    issue.message(locale),
                )
        }
        if (visual.errorCount > 0) {
            issues +=
                BundleIssue(
                    "panel.visualSync",
                    DiagnosticSeverity.ERROR,
                    "visual.errors",
                    StudioStrings.text(
                        locale,
                        "bundle.issue.visualErrors",
                        mapOf("count" to visual.errorCount),
                    ),
                )
        }
        for (nodeId in visual.unreachableStatements) {
            issues +=
                BundleIssue(
                    "panel.visualSync",
                    DiagnosticSeverity.WARNING,
                    "visual.unreachable",
                    StudioStrings.text(
                        locale,
                        "bundle.issue.unreachable",
                        mapOf("node" to nodeId),
                    ),
                )
        }
        return issues.sortedWith(
            compareBy<BundleIssue> { it.severity.ordinal }
                .thenBy { it.surfaceKey }
                .thenBy { it.code }
                .thenBy { it.message },
        )
    }

    /**
     * Deterministic recommendations, highest priority first. Every
     * rule names its measured trigger; no rule fires on absent data.
     */
    public fun recommendations(
        diagnostics: SessionSnapshot,
        profiler: ProfilerDeepReport,
        assets: AssetInsightsReport,
        visual: VisualGraphMetrics,
    ): List<BundleRecommendation> {
        val out = mutableListOf<BundleRecommendation>()
        if (assets.broken.isNotEmpty()) {
            out +=
                BundleRecommendation(
                    "bundle.rec.fixBrokenAssets",
                    mapOf("count" to assets.broken.size),
                    priority = 100,
                )
        }
        if (visual.errorCount > 0) {
            out +=
                BundleRecommendation(
                    "bundle.rec.fixVisualErrors",
                    mapOf("count" to visual.errorCount),
                    priority = 95,
                )
        }
        if (diagnostics.errorCount > 0) {
            out +=
                BundleRecommendation(
                    "bundle.rec.fixSceneErrors",
                    mapOf("count" to diagnostics.errorCount),
                    priority = 90,
                )
        }
        if (profiler.hasData && profiler.stats.overBudgetPercent > 20.0) {
            val hottest = profiler.hottestScope
            out +=
                BundleRecommendation(
                    "bundle.rec.profilerOverBudget",
                    mapOf(
                        "percent" to "%.0f".format(profiler.stats.overBudgetPercent),
                        "scope" to (hottest?.scope ?: "-"),
                    ),
                    priority = 80,
                )
        }
        if (profiler.hasData && profiler.longestStreak >= 5) {
            out +=
                BundleRecommendation(
                    "bundle.rec.profilerStreak",
                    mapOf("count" to profiler.longestStreak),
                    priority = 70,
                )
        }
        if (assets.wastedDuplicateBytes > 0) {
            out +=
                BundleRecommendation(
                    "bundle.rec.dedupeAssets",
                    mapOf("bytes" to AssetInsights.formatBytes(assets.wastedDuplicateBytes)),
                    priority = 60,
                )
        }
        if (assets.orphans.isNotEmpty()) {
            out +=
                BundleRecommendation(
                    "bundle.rec.reviewOrphans",
                    mapOf("count" to assets.orphans.size),
                    priority = 50,
                )
        }
        if (diagnostics.dirtyScriptCount > 0 || diagnostics.isDirty) {
            out +=
                BundleRecommendation(
                    "bundle.rec.saveWork",
                    mapOf("count" to diagnostics.dirtyScriptCount),
                    priority = 40,
                )
        }
        if (!profiler.hasData) {
            out += BundleRecommendation("bundle.rec.recordProfiler", priority = 30)
        }
        if (visual.variablesWrittenNeverRead.isNotEmpty()) {
            out +=
                BundleRecommendation(
                    "bundle.rec.unusedVariables",
                    mapOf("names" to visual.variablesWrittenNeverRead.joinToString()),
                    priority = 20,
                )
        }
        return out.sortedByDescending { it.priority }
    }

    /** Markdown bundle in [locale] for bug reports / milestone checks. */
    public fun markdown(
        bundle: ReportBundle,
        locale: StudioLocale,
    ): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val out = StringBuilder()
        out.appendLine("# ${text("bundle.reportTitle", mapOf("scene" to bundle.sceneName))}")
        out.appendLine()
        out.appendLine("- ${text("diag.health")}: ${bundle.overallHealth}/100")
        out.appendLine("- ${text("diag.nodes")}: ${bundle.nodeCount}")
        out.appendLine("- ${text("assetsDeep.total")}: ${bundle.assetCount}")
        out.appendLine("- ${text("profilerDeep.frames")}: ${bundle.profilerFrames}")
        out.appendLine("- ${text("visual.nodes", mapOf("count" to bundle.visualNodes))}")
        out.appendLine()
        out.appendLine("## ${text("bundle.surfaces")}")
        for (surface in bundle.surfaces) {
            val score = surface.healthScore?.toString() ?: "—"
            out.appendLine("- ${text(surface.surfaceKey)}: $score/100 — ${surface.headline}")
        }
        out.appendLine()
        out.appendLine("## ${text("bundle.recommendations")}")
        if (bundle.recommendations.isEmpty()) {
            out.appendLine(text("diag.noIssues"))
        } else {
            for (recommendation in bundle.recommendations) {
                out.appendLine("- ${recommendation.message(locale)}")
            }
        }
        out.appendLine()
        out.appendLine("## ${text("diag.issues")} (${bundle.issues.size})")
        if (bundle.issues.isEmpty()) {
            out.appendLine(text("diag.noIssues"))
        } else {
            for (issue in bundle.issues) {
                out.appendLine(
                    "- [${issue.severity}] (${text(issue.surfaceKey)}) ${issue.message}",
                )
            }
        }
        return out.toString()
    }

    /** Compact JSON headline for CI artefacts. */
    public fun toJson(bundle: ReportBundle): String {
        val surfaces =
            bundle.surfaces.joinToString(",") { surface ->
                val score = surface.healthScore?.toString() ?: "null"
                "{\"surface\":\"${surface.surfaceKey}\",\"health\":$score}"
            }
        return "{" +
            "\"scene\":\"${bundle.sceneName.replace("\"", "\\\"")}\"," +
            "\"health\":${bundle.overallHealth}," +
            "\"nodes\":${bundle.nodeCount}," +
            "\"assets\":${bundle.assetCount}," +
            "\"profilerFrames\":${bundle.profilerFrames}," +
            "\"errors\":${bundle.errorCount}," +
            "\"warnings\":${bundle.warningCount}," +
            "\"surfaces\":[$surfaces]}"
    }
}
