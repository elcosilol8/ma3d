package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/*
 * Script-facing result/error maps for the coroutine scheduler, split out
 * of Coroutines.kt. Pure builders over RotValue.
 */

internal fun resultMap(
    ok: Boolean,
    value: RotValue?,
    error: RotValue?,
): RotValue =
    RotValue.MapValue(
        linkedMapOf(
            "ok" to RotValue.BoolValue(ok),
            "value" to (value ?: RotValue.NullValue),
            "error" to (error ?: RotValue.NullValue),
        ),
    )

internal fun errorMap(
    kind: String,
    message: String,
    taskId: Long,
): RotValue =
    RotValue.MapValue(
        linkedMapOf(
            "kind" to RotValue.StringValue(kind),
            "message" to RotValue.StringValue(message),
            "task" to RotValue.IntValue(taskId),
        ),
    )

internal fun cancelledMap(
    taskId: Long,
    reason: String,
): RotValue =
    RotValue.MapValue(
        linkedMapOf(
            "kind" to RotValue.StringValue("Cancelled"),
            "message" to RotValue.StringValue("task $taskId cancelled ($reason)"),
            "task" to RotValue.IntValue(taskId),
            "reason" to RotValue.StringValue(reason),
        ),
    )

internal fun channelClosedMap(channelId: Long): RotValue =
    RotValue.MapValue(
        linkedMapOf(
            "kind" to RotValue.StringValue("ChannelClosed"),
            "message" to RotValue.StringValue("channel $channelId is closed"),
            "channel" to RotValue.IntValue(channelId),
        ),
    )
