package dev.ma3d.platformjvm

import java.io.File
import kotlin.math.max
import kotlin.math.min

/*
 * Desktop (JVM) platform models: fixed-timestep game loop accumulator,
 * file-watch polling for hot reload, standard directory resolution and
 * window state. Pure logic; SwingWindow owns the actual AWT surface.
 */

/** Fixed-timestep loop with spiral-of-death protection and interpolation alpha. */
public class FixedTimestepLoop(
    public val fixedDtSeconds: Double = 1.0 / 60.0,
    public val maxFrameSeconds: Double = 0.25,
) {
    private var accumulator: Double = 0.0

    public var totalSteps: Long = 0L
        private set
    public var droppedSeconds: Double = 0.0
        private set

    /** Interpolation factor in [0,1) between the last two fixed states. */
    public val alpha: Double get() = accumulator / fixedDtSeconds

    /**
     * Feeds a frame duration; returns how many fixed steps to simulate now.
     * Excess time beyond [maxFrameSeconds] is dropped (and accounted).
     */
    public fun advance(frameSeconds: Double): Int {
        require(frameSeconds >= 0.0) { "frameSeconds must be >= 0" }
        var frame = frameSeconds
        if (frame > maxFrameSeconds) {
            droppedSeconds += frame - maxFrameSeconds
            frame = maxFrameSeconds
        }
        accumulator += frame
        var steps = 0
        while (accumulator >= fixedDtSeconds) {
            accumulator -= fixedDtSeconds
            steps++
            totalSteps++
        }
        return steps
    }

    public fun reset() {
        accumulator = 0.0
        totalSteps = 0L
        droppedSeconds = 0.0
    }
}

/** Polling file watcher (mtime+size) for asset/script hot reload. */
public class PollingFileWatcher {
    private data class Stamp(
        val modifiedMs: Long,
        val sizeBytes: Long,
    )

    private val watched = mutableMapOf<File, Stamp?>()

    public fun watch(file: File) {
        watched[file] = stampOf(file)
    }

    public fun unwatch(file: File) {
        watched.remove(file)
    }

    public val watchedCount: Int get() = watched.size

    private fun stampOf(file: File): Stamp? = if (file.exists()) Stamp(file.lastModified(), file.length()) else null

    /** Files changed/created/deleted since the last poll. */
    public fun poll(): List<File> {
        val changed = mutableListOf<File>()
        for ((file, previous) in watched) {
            val current = stampOf(file)
            if (current != previous) {
                changed.add(file)
                watched[file] = current
            }
        }
        return changed
    }
}

/** Standard per-OS directories (XDG on Linux, AppData on Windows, Library on macOS). */
public object StandardDirectories {
    public enum class Os { LINUX, WINDOWS, MACOS, OTHER }

    public fun detectOs(osName: String = System.getProperty("os.name") ?: ""): Os {
        val lower = osName.lowercase()
        return when {
            lower.contains("win") -> Os.WINDOWS
            lower.contains("mac") || lower.contains("darwin") -> Os.MACOS
            lower.contains("linux") || lower.contains("unix") -> Os.LINUX
            else -> Os.OTHER
        }
    }

    public fun configDir(
        appName: String,
        home: String,
        os: Os,
        env: Map<String, String> = emptyMap(),
    ): String =
        when (os) {
            Os.WINDOWS -> "${env["APPDATA"] ?: "$home/AppData/Roaming"}/$appName"
            Os.MACOS -> "$home/Library/Application Support/$appName"
            Os.LINUX, Os.OTHER -> "${env["XDG_CONFIG_HOME"] ?: "$home/.config"}/$appName"
        }

    public fun dataDir(
        appName: String,
        home: String,
        os: Os,
        env: Map<String, String> = emptyMap(),
    ): String =
        when (os) {
            Os.WINDOWS -> "${env["LOCALAPPDATA"] ?: "$home/AppData/Local"}/$appName"
            Os.MACOS -> "$home/Library/Application Support/$appName"
            Os.LINUX, Os.OTHER -> "${env["XDG_DATA_HOME"] ?: "$home/.local/share"}/$appName"
        }

    public fun cacheDir(
        appName: String,
        home: String,
        os: Os,
        env: Map<String, String> = emptyMap(),
    ): String =
        when (os) {
            Os.WINDOWS -> "${env["LOCALAPPDATA"] ?: "$home/AppData/Local"}/$appName/cache"
            Os.MACOS -> "$home/Library/Caches/$appName"
            Os.LINUX, Os.OTHER -> "${env["XDG_CACHE_HOME"] ?: "$home/.cache"}/$appName"
        }
}

/** Window state model: size, fullscreen, vsync, DPI scale, aspect handling. */
public data class WindowState(
    public var width: Int = 1280,
    public var height: Int = 720,
    public var fullscreen: Boolean = false,
    public var vsync: Boolean = true,
    public var dpiScale: Float = 1f,
    public var focused: Boolean = true,
) {
    public val aspectRatio: Float get() = width.toFloat() / max(height, 1)
    public val framebufferWidth: Int get() = (width * dpiScale).toInt()
    public val framebufferHeight: Int get() = (height * dpiScale).toInt()

    public fun resize(
        newWidth: Int,
        newHeight: Int,
    ) {
        width = max(1, newWidth)
        height = max(1, newHeight)
    }

    /** Letterbox viewport preserving [targetAspect] inside the window. */
    public fun letterboxViewport(targetAspect: Float): IntArray {
        val windowAspect = aspectRatio
        return if (windowAspect > targetAspect) {
            val viewportWidth = (height * targetAspect).toInt()
            intArrayOf((width - viewportWidth) / 2, 0, viewportWidth, height)
        } else {
            val viewportHeight = (width / targetAspect).toInt()
            intArrayOf(0, (height - viewportHeight) / 2, width, viewportHeight)
        }
    }
}

/** Clipboard/history model: bounded undoable text clipboard for editor fields. */
public class ClipboardHistory(
    public val capacity: Int = 20,
) {
    private val entries = ArrayDeque<String>()

    public fun push(text: String) {
        if (text.isEmpty() || entries.lastOrNull() == text) return
        entries.addLast(text)
        while (entries.size > capacity) entries.removeFirst()
    }

    public fun current(): String? = entries.lastOrNull()

    public fun history(): List<String> = entries.toList().reversed()

    public fun clear() {
        entries.clear()
    }
}

/** Key repeat model: initial delay then repeat rate (for editor text fields). */
public class KeyRepeatModel(
    public val initialDelayMs: Long = 400L,
    public val repeatIntervalMs: Long = 33L,
) {
    private var pressedAtMs: Long = -1L
    private var lastRepeatMs: Long = -1L

    public fun keyDown(nowMs: Long) {
        pressedAtMs = nowMs
        lastRepeatMs = nowMs
    }

    public fun keyUp() {
        pressedAtMs = -1L
        lastRepeatMs = -1L
    }

    /** True when a repeat event should fire at [nowMs]. */
    public fun poll(nowMs: Long): Boolean {
        if (pressedAtMs < 0L) return false
        if (nowMs - pressedAtMs < initialDelayMs) return false
        if (nowMs - lastRepeatMs >= repeatIntervalMs) {
            lastRepeatMs = nowMs
            return true
        }
        return false
    }

    public fun clampRepeatCount(elapsedMs: Long): Int {
        if (elapsedMs < initialDelayMs) return 0
        return 1 + ((elapsedMs - initialDelayMs) / max(repeatIntervalMs, 1L)).toInt()
    }

    public fun minInterval(): Long = min(initialDelayMs, repeatIntervalMs)
}
