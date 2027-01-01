package dev.ma3d.android

/**
 * Display decisions for the GameActivity runtime: immersive mode,
 * orientation, refresh-rate preference and render scale. Pure policy
 * — the activity translates these into WindowInsetsController /
 * WindowManager calls — so the rules are JVM-tested and Studio's
 * Android export can reuse them.
 */
public object DisplayPolicy {
    /** SDK level where WindowInsetsController replaces systemUiVisibility. */
    public const val INSETS_CONTROLLER_MIN_SDK: Int = 30

    /** SDK level where display cutout modes exist. */
    public const val CUTOUT_MIN_SDK: Int = 28

    /** SDK level where preferredRefreshRate is honored per-window. */
    public const val REFRESH_RATE_MIN_SDK: Int = 23

    public enum class ImmersiveMode {
        /** Hide status/navigation bars, reveal transiently on swipe. */
        STICKY,

        /** Keep system bars visible (Studio-on-Android editing). */
        NONE,
    }

    /**
     * Games run sticky-immersive when focused; losing window focus
     * (multi-window, picture-in-picture) restores the bars so the
     * user is never trapped.
     */
    public fun immersiveMode(
        hasWindowFocus: Boolean,
        isGame: Boolean = true,
    ): ImmersiveMode = if (isGame && hasWindowFocus) ImmersiveMode.STICKY else ImmersiveMode.NONE

    public fun usesInsetsController(sdkInt: Int): Boolean = sdkInt >= INSETS_CONTROLLER_MIN_SDK

    public fun supportsCutoutMode(sdkInt: Int): Boolean = sdkInt >= CUTOUT_MIN_SDK

    /**
     * Preferred refresh rate: match the fixed simulation rate when the
     * display offers it (or a multiple), otherwise take the highest
     * available — the FrameClock accumulator absorbs any rate.
     */
    public fun preferredRefreshRate(
        supportedRates: List<Float>,
        simulationHz: Int = 60,
    ): Float {
        if (supportedRates.isEmpty()) return simulationHz.toFloat()
        val exact =
            supportedRates.filter { rate ->
                val ratio = rate / simulationHz
                ratio >= 1f && kotlin.math.abs(ratio - kotlin.math.round(ratio)) < 0.01f
            }
        return exact.minOrNull() ?: supportedRates.max()
    }

    /**
     * Render scale for the software/GPU surface: full resolution up to
     * [maxPixels], scaled down proportionally beyond it so 4K tablets
     * do not tank the frame rate. Never upscales.
     */
    public fun renderScale(
        width: Int,
        height: Int,
        maxPixels: Long = DEFAULT_MAX_PIXELS,
    ): Float {
        if (width <= 0 || height <= 0) return 1f
        val pixels = width.toLong() * height.toLong()
        if (pixels <= maxPixels) return 1f
        return kotlin.math.sqrt(maxPixels.toDouble() / pixels.toDouble()).toFloat()
    }

    public fun scaledSize(
        width: Int,
        height: Int,
        maxPixels: Long = DEFAULT_MAX_PIXELS,
    ): Pair<Int, Int> {
        val scale = renderScale(width, height, maxPixels)
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    /** 2560x1440: beyond this, extra pixels buy little on a phone. */
    public const val DEFAULT_MAX_PIXELS: Long = 2560L * 1440L
}
