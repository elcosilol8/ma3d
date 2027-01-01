package dev.ma3d.kmp

/*
 * Portable asset/project paths for every KMP target.
 *
 * A Ma3d project authored on Windows desktop must open identically on
 * Android (scoped storage), web (virtual FS) and later iOS. That only
 * works if paths inside the project are a portable format of their own —
 * forward slashes, no drive letters, no escaping the project root — and
 * the platform layer maps them to real storage at the edge. This file is
 * that format plus the audit that catches the classic cross-platform
 * traps before they ship: case-only collisions (`Hero.png` vs `hero.png`
 * collide on macOS/Windows, coexist on Linux/Android), reserved Windows
 * device names, trailing dots/spaces Windows strips, and over-long
 * segments.
 *
 * Pure common code: normalization is lexical, never touches a filesystem,
 * and `..` can never climb above the root of an absolute path or the
 * start of a relative one (sandbox escape is a parse error, not a
 * runtime surprise).
 */

/** A normalized portable path: segments joined by `/`, never empty. */
public data class PortablePath(
    public val segments: List<String>,
    public val absolute: Boolean = false,
) {
    init {
        require(segments.all { it.isNotEmpty() && it != "." && it != ".." && '/' !in it && '\\' !in it }) {
            "segments must be normalized names, was $segments"
        }
    }

    public val isRoot: Boolean get() = segments.isEmpty()

    /** Last segment, or "" for the root. */
    public val name: String get() = segments.lastOrNull() ?: ""

    /** Name without its final extension (`hero.png` -> `hero`). */
    public val stem: String
        get() {
            val dot = name.lastIndexOf('.')
            return if (dot > 0) name.substring(0, dot) else name
        }

    /** Lowercase extension without the dot, or "" when there is none. */
    public val extension: String
        get() {
            val dot = name.lastIndexOf('.')
            return if (dot > 0 && dot < name.length - 1) name.substring(dot + 1).lowercase() else ""
        }

    public fun parent(): PortablePath? =
        when {
            segments.isNotEmpty() -> PortablePath(segments.dropLast(1), absolute)
            else -> null
        }

    public fun child(segment: String): PortablePath {
        require(segment.isNotEmpty() && segment != "." && segment != ".." && '/' !in segment && '\\' !in segment) {
            "child must be one plain segment, was '$segment'"
        }
        return PortablePath(segments + segment, absolute)
    }

    /** Resolves [other] against this path; an absolute [other] wins. */
    public fun resolve(other: PortablePath): PortablePath = if (other.absolute) other else PortablePath(segments + other.segments, absolute)

    /** True when this path is [ancestor] or lives underneath it. */
    public fun isUnder(ancestor: PortablePath): Boolean =
        absolute == ancestor.absolute &&
            segments.size >= ancestor.segments.size &&
            segments.subList(0, ancestor.segments.size) == ancestor.segments

    /**
     * Path from this directory to [target], using `..` segments. Both must
     * share absoluteness; the result is relative and may climb, unlike
     * parsed paths, so it is returned as text for display/tooling.
     */
    public fun relativizeTo(target: PortablePath): String {
        require(absolute == target.absolute) { "cannot relativize across absolute/relative paths" }
        var common = 0
        while (
            common < segments.size &&
            common < target.segments.size &&
            segments[common] == target.segments[common]
        ) {
            common++
        }
        val ups = List(segments.size - common) { ".." }
        val parts = ups + target.segments.drop(common)
        return if (parts.isEmpty()) "." else parts.joinToString("/")
    }

    public fun withExtension(newExtension: String): PortablePath {
        require(segments.isNotEmpty()) { "the root has no extension to replace" }
        require(newExtension.all { it.isLetterOrDigit() }) { "extension must be alphanumeric" }
        val renamed = if (newExtension.isEmpty()) stem else "$stem.${newExtension.lowercase()}"
        return PortablePath(segments.dropLast(1) + renamed, absolute)
    }

    /** Canonical text form: `/a/b` absolute, `a/b` relative, `.` for empty relative. */
    public fun encode(): String =
        when {
            absolute -> "/" + segments.joinToString("/")
            segments.isEmpty() -> "."
            else -> segments.joinToString("/")
        }

    override fun toString(): String = encode()

    public companion object {
        public val ROOT: PortablePath = PortablePath(emptyList(), absolute = true)
        public val EMPTY_RELATIVE: PortablePath = PortablePath(emptyList(), absolute = false)

        /**
         * Parses and normalizes [text]: backslashes become slashes,
         * duplicate separators and `.` vanish, `..` pops one segment.
         * Climbing above the start throws — that is always a bug or an
         * escape attempt in project/asset paths.
         */
        public fun parse(text: String): PortablePath {
            require(text.isNotBlank()) { "path must not be blank" }
            require(!DRIVE_PATTERN.containsMatchIn(text)) {
                "drive letters are not portable: '$text'"
            }
            val unified = text.replace('\\', '/')
            val absolute = unified.startsWith("/")
            val segments = mutableListOf<String>()
            for (part in unified.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> {
                        require(segments.isNotEmpty()) { "path escapes its root: '$text'" }
                        segments.removeLast()
                    }
                    else -> segments += part
                }
            }
            return PortablePath(segments, absolute)
        }

        /** Parses or returns null instead of throwing (user-typed paths). */
        public fun parseOrNull(text: String): PortablePath? =
            try {
                parse(text)
            } catch (error: IllegalArgumentException) {
                null
            }

        private val DRIVE_PATTERN: Regex = Regex("^[A-Za-z]:")
    }
}

/** How a target's storage treats path case. */
public enum class PathCaseSensitivity {
    SENSITIVE,
    INSENSITIVE_PRESERVING,
}

/** Per-target path rules used by the asset audit. */
public object PathPolicy {
    public fun caseSensitivity(kind: PlatformKind): PathCaseSensitivity =
        when (kind) {
            // Desktop covers Windows/macOS defaults; Android/Linux/web
            // virtual stores are case-sensitive. iOS default is
            // case-insensitive-preserving (APFS default).
            PlatformKind.DESKTOP_JVM, PlatformKind.IOS -> PathCaseSensitivity.INSENSITIVE_PRESERVING
            PlatformKind.ANDROID,
            PlatformKind.WEB_JS,
            PlatformKind.WEB_WASM,
            PlatformKind.LINUX_NATIVE,
            -> PathCaseSensitivity.SENSITIVE
        }

    /** Comparison key honouring [kind]'s case rules. */
    public fun comparisonKey(
        path: PortablePath,
        kind: PlatformKind,
    ): String =
        when (caseSensitivity(kind)) {
            PathCaseSensitivity.SENSITIVE -> path.encode()
            PathCaseSensitivity.INSENSITIVE_PRESERVING -> path.encode().lowercase()
        }

    private val reservedWindowsNames: Set<String> =
        setOf(
            "con",
            "prn",
            "aux",
            "nul",
            "com1",
            "com2",
            "com3",
            "com4",
            "com5",
            "com6",
            "com7",
            "com8",
            "com9",
            "lpt1",
            "lpt2",
            "lpt3",
            "lpt4",
            "lpt5",
            "lpt6",
            "lpt7",
            "lpt8",
            "lpt9",
        )

    /** Why [segment] would break on some shipped target, or null if fine. */
    public fun segmentProblem(segment: String): String? =
        when {
            segment.isEmpty() -> "empty segment"
            segment.length > 255 -> "segment longer than 255 characters"
            segment.endsWith('.') || segment.endsWith(' ') ->
                "trailing dot/space is stripped by Windows"
            segment.lowercase().substringBefore('.') in reservedWindowsNames ->
                "reserved Windows device name"
            segment.any { it in "<>:\"|?*" || it.code < 0x20 } ->
                "character illegal on Windows"
            else -> null
        }
}

/** One problem found by [AssetPathAudit]. */
public data class AssetPathIssue(
    public val path: String,
    public val problem: String,
)

/**
 * Audits a project's asset paths against every rollout target at once, so
 * a project that works on the author's Linux box cannot break for players
 * on Windows/macOS/Android.
 */
public object AssetPathAudit {
    public fun audit(paths: List<String>): List<AssetPathIssue> {
        val issues = mutableListOf<AssetPathIssue>()
        val parsed = mutableListOf<Pair<String, PortablePath>>()
        for (raw in paths) {
            val path = PortablePath.parseOrNull(raw)
            if (path == null) {
                issues += AssetPathIssue(raw, "not a portable path")
                continue
            }
            if (path.absolute) {
                issues += AssetPathIssue(raw, "asset paths must be relative to the project")
            }
            for (segment in path.segments) {
                PathPolicy.segmentProblem(segment)?.let { problem ->
                    issues += AssetPathIssue(raw, "$problem: '$segment'")
                }
            }
            if (path.encode().length > 240) {
                issues += AssetPathIssue(raw, "path longer than 240 characters risks Windows MAX_PATH")
            }
            parsed += raw to path
        }
        // Case-only collisions: distinct on Linux/Android, same file on
        // Windows/macOS/iOS defaults.
        val byFolded = parsed.groupBy { it.second.encode().lowercase() }
        for ((folded, group) in byFolded) {
            val distinct = group.map { it.second.encode() }.distinct()
            if (distinct.size > 1) {
                for (entry in group) {
                    issues +=
                        AssetPathIssue(
                            entry.first,
                            "collides case-insensitively as '$folded' with ${distinct - entry.second.encode()}",
                        )
                }
            }
        }
        // Exact duplicates are always a manifest bug.
        val counts = parsed.groupingBy { it.second.encode() }.eachCount()
        for ((encoded, count) in counts) {
            if (count > 1) issues += AssetPathIssue(encoded, "listed $count times in the manifest")
        }
        return issues.sortedWith(compareBy({ it.path }, { it.problem }))
    }

    /** True when [paths] are safe on every rollout target. */
    public fun isPortable(paths: List<String>): Boolean = audit(paths).isEmpty()
}

/**
 * `ma3d://` URIs for referencing cooked assets from Rotlang, scenes and
 * save files without embedding platform paths: `ma3d://assets/hero.png`,
 * `ma3d://saves/slot1`, `ma3d://user/settings`.
 */
public data class Ma3dUri(
    public val area: String,
    public val path: PortablePath,
) {
    init {
        require(area in AREAS) { "unknown ma3d uri area '$area', expected one of $AREAS" }
        require(!path.absolute) { "ma3d uri path must be relative" }
    }

    public fun encode(): String = "ma3d://$area/${path.encode()}"

    override fun toString(): String = encode()

    public companion object {
        public val AREAS: Set<String> = setOf("assets", "saves", "user", "cache", "project")

        public fun parse(text: String): Ma3dUri {
            require(text.startsWith("ma3d://")) { "not a ma3d uri: '$text'" }
            val rest = text.removePrefix("ma3d://")
            val slash = rest.indexOf('/')
            require(slash > 0) { "ma3d uri needs an area and a path: '$text'" }
            val area = rest.substring(0, slash)
            val path = PortablePath.parse(rest.substring(slash + 1))
            require(!path.absolute && path.segments.isNotEmpty()) { "ma3d uri path must name a resource: '$text'" }
            return Ma3dUri(area, path)
        }

        public fun parseOrNull(text: String): Ma3dUri? =
            try {
                parse(text)
            } catch (error: IllegalArgumentException) {
                null
            }
    }
}
