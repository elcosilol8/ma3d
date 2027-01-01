package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostError
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue

/**
 * Kotlin callbacks callable from AOT-compiled Rotlang as first-class
 * function values, the reverse direction of script closures crossing
 * to the host as handles (see [AotHostBridge]).
 *
 * Register a callback, hand its [functionValue] to the script (as a
 * host function result, or inside a list/map), and script code calls
 * it like any closure: `val twice = makeTwice(); print(twice(21))`.
 * The call dispatches through the host bridge with the reserved id
 * [AotHostBridge.CALLBACK_HOST_ID]; arguments and results marshal as
 * tagged JSON, function values included, so callbacks can receive
 * script closures and call them back through
 * [AotNativeLibrary.callFunction] while the script is suspended in
 * the callback call. That re-entrancy is deliberate and single
 * threaded, matching the rest of the bridge.
 *
 * Errors are typed data: a throwing callback becomes a
 * [HostError.HostThrew] reply, which native code rethrows as a
 * catchable Rotlang error, exactly like a failing host function.
 */
public class AotCallbackRegistry {
    private val callbacks: MutableMap<Long, (List<RotValue>) -> RotValue> = mutableMapOf()
    private var nextHandle: Long = 1

    /** Number of registered callbacks. */
    public val size: Int
        get() = callbacks.size

    /**
     * Registers [callback] and returns its handle. Handles are stable
     * for the life of this registry and never reused after [unregister].
     */
    public fun register(callback: (List<RotValue>) -> RotValue): Long {
        val handle = nextHandle++
        callbacks[handle] = callback
        return handle
    }

    /** Removes a callback; true when one existed. */
    public fun unregister(handle: Long): Boolean = callbacks.remove(handle) != null

    /** Drops every callback (scene exit, hot reload, shutdown). */
    public fun clear() {
        callbacks.clear()
    }

    /** True when [handle] names a live callback. */
    public fun isRegistered(handle: Long): Boolean = handle in callbacks

    /**
     * The script-visible function value for [handle]: return it from a
     * host function or embed it in a list/map crossing the bridge.
     */
    public fun functionValue(handle: Long): RotValue = AotHostBridge.callbackFunctionValue(handle)

    /** Registers [callback] and returns its script-visible value. */
    public fun registerValue(callback: (List<RotValue>) -> RotValue): RotValue = functionValue(register(callback))

    /**
     * Invokes a callback by handle with typed results; null when the
     * handle is unknown, so the bridge can report it precisely.
     */
    public fun call(
        handle: Long,
        arguments: List<RotValue>,
    ): HostResult? {
        val callback = callbacks[handle] ?: return null
        return try {
            HostResult.Ok(callback(arguments))
        } catch (error: Exception) {
            HostResult.Err(
                HostError.HostThrew(
                    "callback:$handle",
                    error.message ?: error::class.simpleName ?: "error",
                ),
            )
        }
    }
}
