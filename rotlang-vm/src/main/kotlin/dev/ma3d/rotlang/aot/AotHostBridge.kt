package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue

/**
 * Host-function bridge for AOT exports: how the 237 engine host
 * functions (input, ECS, audio, net, UI, ...) stay callable when the
 * game logic runs as native Rust instead of VM bytecode.
 *
 * ## Design
 * At export time the toolchain declares the host table
 * ([AotOptions.hostFunctions], normally every signature in the
 * engine registry). Codegen sorts it by name and assigns each
 * function a stable integer id; a call to a host function in Rotlang
 * compiles to `rot_host_call(id, args)` in the generated Rust.
 *
 * At load time Kotlin registers one callback with the native
 * library (`ma3d_rot_register_host` in the C ABI; the JNI loaders
 * register a trampoline that calls back into
 * [AotNativeLibrary.hostDispatch]). When native code calls a host
 * function it invokes that callback with the id and the arguments
 * marshaled as tagged JSON; Kotlin decodes, runs the real
 * [HostRegistry] implementation (arity/type checks included, exactly
 * as the VM does), and returns the result marshaled the same way.
 * One callback for the whole table keeps the ABI tiny and lets the
 * host table grow without changing the native boundary.
 *
 * ## Marshaling (typed, lossless for the value model)
 * Every value crosses as `{"t": <type>, "v": <payload>}`:
 * Int (JSON number, i64-exact), Float (decimal string, so NaN and
 * infinities survive), Bool, String, Unit, Null, List and Map
 * (recursive). Function values cross as handles:
 * `{"t": "Function", "v": <handle>}`. A positive handle is a script
 * closure registered natively; the host receives it as
 * `FunctionValue("@aot:<handle>")`, can call it back through
 * [AotNativeLibrary.callFunction], and can pass it back into the
 * script, where it becomes the same closure again. A negative handle
 * is a Kotlin callback from [AotCallbackRegistry] travelling into the
 * script as a callable value; script calls to it dispatch through
 * the reserved host id -2. Handles live until the next native init,
 * matching global lifetime. A VM closure that never crossed the
 * bridge still cannot cross: it has no native counterpart.
 * Arguments cross as a JSON array of tagged values; the reply is
 * `{"ok": <tagged value>}` or `{"error": "<message>"}`. A host
 * error becomes a thrown Rotlang error in native code, the same
 * observable behavior as a host failure under the VM.
 *
 * ## Threading and lifetime
 * The callback runs on the thread that called into native code
 * (the game thread), synchronously, and may be re-entered only
 * through Rotlang code the host itself triggers — hosts must not
 * call back into the same AOT library from inside a host function.
 * Registration replaces any previous callback; registering before
 * `init()` is required when the initializer itself calls hosts.
 */
public object AotHostBridge {
    /**
     * Encodes one value as tagged JSON; null when it cannot cross (a
     * function value that is neither an AOT handle nor a registered
     * Kotlin callback handle).
     */
    public fun encodeValue(value: RotValue): RotValue? {
        return when (value) {
            is RotValue.IntValue -> tagged("Int", value)
            is RotValue.FloatValue -> tagged("Float", RotValue.StringValue(encodeFloat(value.value)))
            is RotValue.BoolValue -> tagged("Bool", value)
            is RotValue.StringValue -> tagged("String", value)
            RotValue.UnitValue -> tagged("Unit", RotValue.NullValue)
            RotValue.NullValue -> tagged("Null", RotValue.NullValue)
            is RotValue.ListValue -> {
                val items = value.values.map { encodeValue(it) ?: return null }
                tagged("List", RotValue.ListValue(items))
            }
            is RotValue.MapValue -> {
                val entries = LinkedHashMap<String, RotValue>()
                for ((key, entry) in value.entries) {
                    entries[key] = encodeValue(entry) ?: return null
                }
                tagged("Map", RotValue.MapValue(entries))
            }
            is RotValue.FunctionValue -> {
                val handle = functionHandle(value) ?: return null
                tagged("Function", RotValue.IntValue(handle))
            }
        }
    }

    /**
     * Bridge handle of a function value: positive for a script closure
     * that crossed from native code (`@aot:<handle>`), negative for a
     * Kotlin callback (`@host-callback:<handle>`), null otherwise.
     */
    public fun functionHandle(value: RotValue): Long? {
        val function = value as? RotValue.FunctionValue ?: return null
        return when {
            function.functionName.startsWith(AOT_HANDLE_PREFIX) ->
                function.functionName.removePrefix(AOT_HANDLE_PREFIX).toLongOrNull()
            function.functionName.startsWith(CALLBACK_HANDLE_PREFIX) ->
                function.functionName
                    .removePrefix(CALLBACK_HANDLE_PREFIX)
                    .toLongOrNull()
                    ?.let { -it }
            else -> null
        }
    }

    /** Function value for a native script-closure [handle] (positive). */
    public fun aotFunctionValue(handle: Long): RotValue = RotValue.FunctionValue("$AOT_HANDLE_PREFIX$handle", emptyList())

    /** Function value for a Kotlin callback [handle] (positive). */
    public fun callbackFunctionValue(handle: Long): RotValue = RotValue.FunctionValue("$CALLBACK_HANDLE_PREFIX$handle", emptyList())

    /** Reserved host id for Kotlin callback invocation. */
    public const val CALLBACK_HOST_ID: Int = -2

    private const val AOT_HANDLE_PREFIX: String = "@aot:"
    private const val CALLBACK_HANDLE_PREFIX: String = "@host-callback:"

    /** Decodes one tagged-JSON value; null when malformed. */
    public fun decodeValue(tagged: RotValue): RotValue? {
        val map = tagged as? RotValue.MapValue ?: return null
        val type = (map.entries["t"] as? RotValue.StringValue)?.value ?: return null
        val payload = map.entries["v"] ?: return null
        return when (type) {
            "Int" -> payload as? RotValue.IntValue
            "Float" -> (payload as? RotValue.StringValue)?.value?.let { decodeFloat(it) }
            "Bool" -> payload as? RotValue.BoolValue
            "String" -> payload as? RotValue.StringValue
            "Unit" -> RotValue.UnitValue
            "Null" -> RotValue.NullValue
            "Function" -> {
                val handle = (payload as? RotValue.IntValue)?.value ?: return null
                when {
                    handle > 0 -> aotFunctionValue(handle)
                    handle < 0 -> callbackFunctionValue(-handle)
                    else -> null
                }
            }
            "List" -> {
                val items = (payload as? RotValue.ListValue)?.values ?: return null
                val decoded = items.map { decodeValue(it) ?: return null }
                RotValue.ListValue(decoded)
            }
            "Map" -> {
                val entries = (payload as? RotValue.MapValue)?.entries ?: return null
                val decoded = LinkedHashMap<String, RotValue>()
                for ((key, entry) in entries) {
                    decoded[key] = decodeValue(entry) ?: return null
                }
                RotValue.MapValue(decoded)
            }
            else -> null
        }
    }

    /**
     * Stable id of [name] in the export-time table (signatures
     * sorted by name), or null when the table has no such function.
     * This is the id codegen embeds and [dispatch] resolves.
     */
    public fun tableId(
        signatures: List<HostSignature>,
        name: String,
    ): Int? =
        signatures
            .sortedBy { it.name }
            .indexOfFirst { it.name == name }
            .takeIf { it >= 0 }

    /**
     * Validates an export-time host table against the live
     * [registry] before native code starts calling through it:
     * duplicate names (ids would be ambiguous), table entries the
     * registry does not implement (every call would fail at
     * runtime), and signature drift between export time and load
     * time (parameter names/types or return type changed, so
     * marshaled arguments no longer mean what native code thinks).
     * Returns every problem found; empty means the table is safe
     * to dispatch through. Registry functions missing from the
     * table are not a problem: native code simply cannot call
     * them, which is how a game exports a reduced host surface.
     */
    public fun validateTable(
        registry: HostRegistry,
        signatures: List<HostSignature>,
    ): List<String> {
        val problems = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (signature in signatures) {
            if (!seen.add(signature.name)) {
                problems +=
                    "duplicate host function '${signature.name}' in the " +
                    "export table; ids would be ambiguous"
                continue
            }
            val live = registry.signature(signature.name)
            when {
                live == null ->
                    problems +=
                        "host function '${signature.name}' is in the export " +
                        "table but not registered at load time"
                live.parameters != signature.parameters ->
                    problems +=
                        "host function '${signature.name}' parameters drifted: " +
                        "export table has ${renderParameters(signature)}, " +
                        "registry has ${renderParameters(live)}"
                live.returnTypeName != signature.returnTypeName ->
                    problems +=
                        "host function '${signature.name}' return type drifted: " +
                        "export table has ${signature.returnTypeName}, " +
                        "registry has ${live.returnTypeName}"
            }
        }
        return problems
    }

    private fun renderParameters(signature: HostSignature): String =
        signature.parameters.joinToString(", ", "(", ")") { parameter ->
            "${parameter.name}: ${parameter.typeName}"
        }

    /**
     * Dispatches one native host call: [id] indexes [signatures]
     * sorted by name (the export-time table), [argsJson] is the
     * tagged-JSON argument array. Returns the reply envelope JSON.
     * Never throws: every failure is an `{"error": ...}` reply.
     */
    public fun dispatch(
        registry: HostRegistry,
        signatures: List<HostSignature>,
        id: Int,
        argsJson: String,
        callbacks: AotCallbackRegistry? = null,
    ): String {
        val parsed =
            when (val result = RotJson.parse(argsJson)) {
                is RotJson.ParseResult.Ok -> result.value
                is RotJson.ParseResult.Failed -> return errorReply("malformed host arguments: ${result.error}")
            }
        val taggedArgs =
            (parsed as? RotValue.ListValue)?.values
                ?: return errorReply("host arguments must be a JSON array")
        val args = taggedArgs.map { decodeValue(it) ?: return errorReply("malformed host argument value") }
        if (id == CALLBACK_HOST_ID) {
            val handle =
                (args.firstOrNull() as? RotValue.IntValue)?.value
                    ?: return errorReply("callback invocation without a handle")
            val callbackArgs = args.drop(1)
            val result =
                callbacks?.call(handle, callbackArgs)
                    ?: return errorReply("unknown Kotlin callback handle $handle")
            return when (result) {
                is HostResult.Ok -> {
                    val encoded =
                        encodeValue(result.value)
                            ?: return errorReply(
                                "Kotlin callback $handle returned a Function value " +
                                    "that cannot cross the AOT bridge",
                            )
                    RotJson.stringify(RotValue.MapValue(mapOf("ok" to encoded)))
                }
                is HostResult.Err -> errorReply(result.error.message)
            }
        }
        val ordered = signatures.sortedBy { it.name }
        val signature =
            ordered.getOrNull(id)
                ?: return errorReply("unknown host function id $id (table has ${ordered.size} entries)")
        return when (val result = registry.call(signature.name, args)) {
            is HostResult.Ok -> {
                val encoded =
                    encodeValue(result.value)
                        ?: return errorReply(
                            "host function '${signature.name}' returned a Function value " +
                                "that cannot cross the AOT bridge; register a Kotlin " +
                                "callback and return its handle value instead",
                        )
                RotJson.stringify(RotValue.MapValue(mapOf("ok" to encoded)))
            }
            is HostResult.Err -> errorReply(result.error.message)
        }
    }

    /**
     * Encodes call arguments as the tagged-JSON array the native
     * `ma3d_rot_call_function` expects; null when an argument cannot
     * cross the bridge.
     */
    public fun encodeArguments(arguments: List<RotValue>): String? {
        val tagged = arguments.map { encodeValue(it) ?: return null }
        return RotJson.stringify(RotValue.ListValue(tagged))
    }

    /**
     * Decodes a reply envelope (`{"ok": tagged}` / `{"error": msg}`)
     * from native code into a typed result.
     */
    public fun decodeReply(replyJson: String): HostResult {
        val parsed =
            when (val result = RotJson.parse(replyJson)) {
                is RotJson.ParseResult.Ok -> result.value
                is RotJson.ParseResult.Failed ->
                    return HostResult.Err(
                        dev.ma3d.rotlang.HostError.HostThrew(
                            "aot",
                            "malformed native reply: ${result.error}",
                        ),
                    )
            }
        val map =
            parsed as? RotValue.MapValue
                ?: return HostResult.Err(
                    dev.ma3d.rotlang.HostError
                        .HostThrew("aot", "native reply is not an envelope"),
                )
        (map.entries["error"] as? RotValue.StringValue)?.let { error ->
            return HostResult.Err(
                dev.ma3d.rotlang.HostError
                    .HostThrew("aot", error.value),
            )
        }
        val tagged =
            map.entries["ok"]
                ?: return HostResult.Err(
                    dev.ma3d.rotlang.HostError.HostThrew(
                        "aot",
                        "native reply has neither ok nor error",
                    ),
                )
        val value =
            decodeValue(tagged)
                ?: return HostResult.Err(
                    dev.ma3d.rotlang.HostError
                        .HostThrew("aot", "malformed native reply value"),
                )
        return HostResult.Ok(value)
    }

    private fun tagged(
        type: String,
        payload: RotValue,
    ): RotValue =
        RotValue.MapValue(
            linkedMapOf("t" to RotValue.StringValue(type), "v" to payload),
        )

    private fun errorReply(message: String): String = RotJson.stringify(RotValue.MapValue(mapOf("error" to RotValue.StringValue(message))))

    private fun encodeFloat(value: Double): String =
        when {
            value.isNaN() -> "NaN"
            value == Double.POSITIVE_INFINITY -> "inf"
            value == Double.NEGATIVE_INFINITY -> "-inf"
            else -> value.toString()
        }

    private fun decodeFloat(text: String): RotValue? =
        when (text) {
            "NaN" -> RotValue.FloatValue(Double.NaN)
            "inf" -> RotValue.FloatValue(Double.POSITIVE_INFINITY)
            "-inf" -> RotValue.FloatValue(Double.NEGATIVE_INFINITY)
            else -> text.toDoubleOrNull()?.let { RotValue.FloatValue(it) }
        }
}
