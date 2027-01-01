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
 * (recursive). Function values cannot cross (a closure has no
 * native counterpart); passing one is a typed host error, matching
 * the sandbox rule that only the VM invokes script functions.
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
    /** Encodes one value as tagged JSON; null when it cannot cross (Function). */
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
            is RotValue.FunctionValue -> null
        }
    }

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
    ): String {
        val ordered = signatures.sortedBy { it.name }
        val signature =
            ordered.getOrNull(id)
                ?: return errorReply("unknown host function id $id (table has ${ordered.size} entries)")
        val parsed =
            when (val result = RotJson.parse(argsJson)) {
                is RotJson.ParseResult.Ok -> result.value
                is RotJson.ParseResult.Failed -> return errorReply("malformed host arguments: ${result.error}")
            }
        val taggedArgs =
            (parsed as? RotValue.ListValue)?.values
                ?: return errorReply("host arguments must be a JSON array")
        val args = taggedArgs.map { decodeValue(it) ?: return errorReply("malformed host argument value") }
        return when (val result = registry.call(signature.name, args)) {
            is HostResult.Ok -> {
                val encoded =
                    encodeValue(result.value)
                        ?: return errorReply(
                            "host function '${signature.name}' returned a Function value, which cannot cross the AOT bridge",
                        )
                RotJson.stringify(RotValue.MapValue(mapOf("ok" to encoded)))
            }
            is HostResult.Err -> errorReply(result.error.message)
        }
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
