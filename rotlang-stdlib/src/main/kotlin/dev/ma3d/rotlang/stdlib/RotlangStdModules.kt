package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.vm.InMemoryModuleSource
import dev.ma3d.rotlang.vm.ModuleSource

/**
 * Source-level standard library: Rotlang modules a game imports with
 * `import { ok, err } from "std/result"`, complementing the host
 * functions of [RotlangStdlib]. These live in Rotlang itself on
 * purpose: combinators that take closures (result chaining, sequence
 * folds, suspend helpers over channels) cannot be host functions,
 * because a host function cannot invoke a script closure. Writing
 * them in the language also exercises the one-path rule: the same
 * code runs on the VM in development and AOT-compiles for export
 * through `RotlangAot.generateLinked`.
 *
 * Errors are typed data everywhere: results are the same
 * `{ok, value, error}` maps the coroutine intrinsics produce, so
 * `awaitResult` output feeds straight into `std/result` combinators.
 *
 * Wire it into compilation with [moduleSource] (optionally chained
 * over the game's own module source), or read [sources] directly.
 */
public object RotlangStdModules {
    /** Module name -> Rotlang source, in documentation order. */
    public val sources: Map<String, String> by lazy {
        linkedMapOf(
            "std/result" to RESULT_SOURCE,
            "std/seq" to SEQ_SOURCE,
            "std/async" to ASYNC_SOURCE,
            "std/option" to OPTION_SOURCE,
            "std/math" to MATH_SOURCE,
            "std/text" to TEXT_SOURCE,
            "std/grid" to GRID_SOURCE,
            "std/easing" to EASING_SOURCE,
            "std/vec" to VEC_SOURCE,
            "std/random" to RANDOM_SOURCE,
            "std/color" to COLOR_SOURCE,
            "std/fsm" to FSM_SOURCE,
            "std/timer" to TIMER_SOURCE,
            "std/inventory" to INVENTORY_SOURCE,
            "std/hex" to HEX_SOURCE,
            "std/quest" to QUEST_SOURCE,
            "std/dialogue" to DIALOGUE_SOURCE,
            "std/save" to SAVE_SOURCE,
            "std/turn" to TURN_SOURCE,
            "std/behavior" to BEHAVIOR_SOURCE,
        )
    }

    /** Importable module names, sorted. */
    public val names: List<String> =
        listOf(
            "std/async",
            "std/behavior",
            "std/color",
            "std/dialogue",
            "std/easing",
            "std/fsm",
            "std/grid",
            "std/hex",
            "std/inventory",
            "std/math",
            "std/option",
            "std/quest",
            "std/random",
            "std/result",
            "std/save",
            "std/seq",
            "std/text",
            "std/timer",
            "std/turn",
            "std/vec",
        )

    /**
     * Module source serving the std modules, falling through to
     * [fallback] (the game's files) for everything else. Std names
     * win, so a game cannot shadow `std/result` by accident.
     */
    public fun moduleSource(fallback: ModuleSource? = null): ModuleSource {
        val std = InMemoryModuleSource(sources)
        return ModuleSource { name -> std.load(name) ?: fallback?.load(name) }
    }

    /**
     * Documentation catalog for every exported std function, in the
     * same shape as the host catalog ([RotlangStdlib.catalog]) so
     * Studio, the LSP and docs tooling list source-level std next to
     * host functions. Category is the module name.
     */
    @Suppress("LongMethod") // documentation data table
    public fun catalog(): List<HostFunctionDoc> =
        listOf(
            doc(
                "std/result",
                "ok",
                "Wraps a value in a success result",
                "ok(value) -> Result",
            ),
            doc(
                "std/result",
                "err",
                "Wraps an error in a failure result",
                "err(error) -> Result",
            ),
            doc(
                "std/result",
                "isOk",
                "True when the result succeeded",
                "isOk(result) -> Bool",
            ),
            doc(
                "std/result",
                "isErr",
                "True when the result failed",
                "isErr(result) -> Bool",
            ),
            doc(
                "std/result",
                "valueOr",
                "Result value, or the fallback on failure",
                "valueOr(result, fallback)",
            ),
            doc(
                "std/result",
                "errorOr",
                "Result error, or the fallback on success",
                "errorOr(result, fallback)",
            ),
            doc(
                "std/result",
                "mapResult",
                "Transforms the value of an ok result",
                "mapResult(result) { transform }",
            ),
            doc(
                "std/result",
                "mapError",
                "Transforms the error of a failed result",
                "mapError(result) { transform }",
            ),
            doc(
                "std/result",
                "andThen",
                "Chains a result-returning step",
                "andThen(result) { step }",
            ),
            doc(
                "std/result",
                "orElse",
                "Recovers from an error with a result-returning step",
                "orElse(result) { recover }",
            ),
            doc(
                "std/result",
                "catching",
                "Runs a block, capturing a throw as a typed error",
                "catching { block } -> Result",
            ),
            doc(
                "std/result",
                "firstOk",
                "First ok result, or the last error",
                "firstOk(results) -> Result",
            ),
            doc(
                "std/result",
                "collectResults",
                "All values as one ok, or the first error",
                "collectResults(results) -> Result",
            ),
            doc(
                "std/result",
                "partitionResults",
                "Splits results into values and errors",
                "partitionResults(results) -> {values, errors}",
            ),
            doc("std/seq", "fold", "Folds a list with an accumulator", "fold(list, initial) { acc, item -> }"),
            doc("std/seq", "scan", "Fold keeping every intermediate", "scan(list, initial) { acc, item -> }"),
            doc("std/seq", "countWhere", "Counts items matching a predicate", "countWhere(list) { predicate }"),
            doc(
                "std/seq",
                "firstWhere",
                "First matching item or the fallback",
                "firstWhere(list, predicate, fallback)",
            ),
            doc(
                "std/seq",
                "lastWhere",
                "Last matching item or the fallback",
                "lastWhere(list, predicate, fallback)",
            ),
            doc("std/seq", "sumBy", "Sums a numeric selector over a list", "sumBy(list) { selector }"),
            doc(
                "std/seq",
                "sumByInt",
                "Sums an Int selector over a list",
                "sumByInt(list) { selector } -> Int",
            ),
            doc(
                "std/seq",
                "sumByFloat",
                "Sums a Float selector over a list",
                "sumByFloat(list) { selector } -> Float",
            ),
            doc(
                "std/seq",
                "maxByOr",
                "Item with the greatest key, or the fallback",
                "maxByOr(list, selector, fallback)",
            ),
            doc(
                "std/seq",
                "minByOr",
                "Item with the smallest key, or the fallback",
                "minByOr(list, selector, fallback)",
            ),
            doc("std/seq", "zipWith", "Pairs two lists element-wise", "zipWith(left, right) { a, b -> }"),
            doc("std/seq", "windows", "Overlapping windows of a size", "windows(list, size)"),
            doc("std/seq", "chunked", "Consecutive chunks of a size", "chunked(list, size)"),
            doc(
                "std/seq",
                "distinctBy",
                "First occurrence of each key wins",
                "distinctBy(list) { selector }",
            ),
            doc(
                "std/seq",
                "groupBy",
                "Groups items by string-rendered key",
                "groupBy(list) { selector } -> Map",
            ),
            doc(
                "std/seq",
                "partition",
                "Splits by predicate into matching and rest",
                "partition(list) { predicate }",
            ),
            doc("std/seq", "flatMap", "Maps then flattens one level", "flatMap(list) { transform }"),
            doc(
                "std/async",
                "afterTicks",
                "Waits ticks, then runs a suspend block",
                "suspend afterTicks(ticks, block)",
            ),
            doc(
                "std/async",
                "retryTimes",
                "Retries a suspend block with tick backoff",
                "suspend retryTimes(times, backoffTicks, block) -> Result",
            ),
            doc(
                "std/async",
                "timeoutResult",
                "withTimeout as a typed result",
                "suspend timeoutResult(ticks, block) -> Result",
            ),
            doc(
                "std/async",
                "awaitAllResults",
                "Awaits tasks as results, in order",
                "suspend awaitAllResults(tasks)",
            ),
            doc(
                "std/async",
                "sendAll",
                "Sends every value, then closes the channel",
                "suspend sendAll(channel, values)",
            ),
            doc(
                "std/async",
                "receiveAll",
                "Receives until the channel closes",
                "suspend receiveAll(channel)",
            ),
            doc(
                "std/async",
                "repeatEvery",
                "Runs a suspend block every period until false",
                "suspend repeatEvery(periodTicks, block)",
            ),
            doc(
                "std/async",
                "race",
                "First of two suspend blocks wins; loser cancelled",
                "suspend race(left, right) -> Result",
            ),
            doc(
                "std/option",
                "some",
                "Wraps a value in a some option",
                "some(value) -> Option",
            ),
            doc(
                "std/option",
                "none",
                "The empty option",
                "none() -> Option",
            ),
            doc(
                "std/option",
                "isSome",
                "True when the option holds a value",
                "isSome(option) -> Bool",
            ),
            doc(
                "std/option",
                "isNone",
                "True when the option is empty",
                "isNone(option) -> Bool",
            ),
            doc(
                "std/option",
                "optionOf",
                "Nullable to option: null is none",
                "optionOf(value) -> Option",
            ),
            doc(
                "std/option",
                "optionValueOr",
                "Option value, or the fallback on none",
                "optionValueOr(option, fallback)",
            ),
            doc(
                "std/option",
                "mapOption",
                "Transforms the value of a some",
                "mapOption(option) { transform }",
            ),
            doc(
                "std/option",
                "andThenOption",
                "Chains an option-returning step",
                "andThenOption(option) { step }",
            ),
            doc(
                "std/option",
                "filterOption",
                "Keeps a some only when the predicate holds",
                "filterOption(option) { predicate }",
            ),
            doc(
                "std/option",
                "firstSome",
                "First some, or none",
                "firstSome(options) -> Option",
            ),
            doc(
                "std/option",
                "collectOptions",
                "All values as one some, or none",
                "collectOptions(options) -> Option",
            ),
            doc(
                "std/option",
                "zipOptions",
                "Pairs two options",
                "zipOptions(left, right) -> Option",
            ),
            doc(
                "std/option",
                "tapOption",
                "Runs a block for a some value",
                "tapOption(option) { block }",
            ),
            doc(
                "std/option",
                "toResult",
                "Option to result with the given error",
                "toResult(option, error) -> Result",
            ),
            doc(
                "std/option",
                "fromResult",
                "Result to option, dropping the error",
                "fromResult(result) -> Option",
            ),
            doc(
                "std/option",
                "optionEquals",
                "Equality by value",
                "optionEquals(left, right) -> Bool",
            ),
            doc("std/math", "wrapInt", "Wraps an Int into [low, high)", "wrapInt(value, low, high) -> Int"),
            doc("std/math", "modPositive", "Positive modulo for ring buffers", "modPositive(value, modulus) -> Int"),
            doc("std/math", "signInt", "-1, 0 or 1 for an Int", "signInt(value) -> Int"),
            doc("std/math", "approachInt", "Moves toward a target by at most maxDelta", "approachInt(current, target, maxDelta) -> Int"),
            doc("std/math", "gcdInt", "Greatest common divisor", "gcdInt(a, b) -> Int"),
            doc("std/math", "lcmInt", "Least common multiple", "lcmInt(a, b) -> Int"),
            doc("std/math", "divRound", "Integer division rounding to nearest", "divRound(a, b) -> Int"),
            doc("std/math", "isPowerOfTwo", "True for 1, 2, 4, ...", "isPowerOfTwo(value) -> Bool"),
            doc("std/math", "nextPowerOfTwo", "Smallest power of two >= value", "nextPowerOfTwo(value) -> Int"),
            doc("std/math", "bitCount", "Number of set bits", "bitCount(value) -> Int"),
            doc("std/math", "factorialResult", "Factorial as a typed result", "factorialResult(value) -> Result"),
            doc("std/math", "fibonacci", "The n-th Fibonacci number", "fibonacci(value) -> Int"),
            doc("std/math", "clamp01", "Clamps a Float into [0, 1]", "clamp01(value) -> Float"),
            doc("std/math", "inverseLerp", "Where a value sits between low and high", "inverseLerp(low, high, value) -> Float"),
            doc("std/math", "quantize", "Snaps a Float to a multiple of step", "quantize(value, step) -> Float"),
            doc("std/math", "percentOf", "Value as a percentage of total", "percentOf(value, total) -> Float"),
            doc("std/math", "approxEqual", "Floats within epsilon", "approxEqual(a, b, epsilon) -> Bool"),
            doc("std/math", "triangular", "Sum of 1..value", "triangular(value) -> Int"),
            doc(
                "std/text",
                "words",
                "Whitespace-separated words",
                "words(text) -> List<String>",
            ),
            doc(
                "std/text",
                "lines",
                "Lines split on newline, CRLF tolerant",
                "lines(text) -> List<String>",
            ),
            doc(
                "std/text",
                "slugify",
                "Lowercase dash slug for save slots",
                "slugify(text) -> String",
            ),
            doc(
                "std/text",
                "titleCase",
                "Capitalises every word",
                "titleCase(text) -> String",
            ),
            doc(
                "std/text",
                "wrapText",
                "Greedy word wrap to a width",
                "wrapText(text, width) -> List<String>",
            ),
            doc(
                "std/text",
                "formatIntGrouped",
                "Groups an Int's digits",
                "formatIntGrouped(value, separator) -> String",
            ),
            doc(
                "std/text",
                "plural",
                "Count plus the right noun form",
                "plural(count, singular, pluralForm) -> String",
            ),
            doc(
                "std/text",
                "truncate",
                "Shortens with an ellipsis marker",
                "truncate(text, maxLength) -> String",
            ),
            doc(
                "std/text",
                "initials",
                "Initials of every word",
                "initials(text) -> String",
            ),
            doc(
                "std/text",
                "levenshtein",
                "Edit distance for fuzzy matching",
                "levenshtein(a, b) -> Int",
            ),
            doc(
                "std/text",
                "isBlank",
                "Empty or all whitespace",
                "isBlank(text) -> Bool",
            ),
            doc(
                "std/text",
                "repeatJoin",
                "Separator-joined repetitions",
                "repeatJoin(part, separator, count) -> String",
            ),
            doc("std/grid", "makeGrid", "A width x height grid filled with one value", "makeGrid(width, height, fill) -> Grid"),
            doc("std/grid", "gridWidth", "Grid width in cells", "gridWidth(grid) -> Int"),
            doc("std/grid", "gridHeight", "Grid height in cells", "gridHeight(grid) -> Int"),
            doc("std/grid", "gridInBounds", "True when (x, y) is inside the grid", "gridInBounds(grid, x, y) -> Bool"),
            doc("std/grid", "gridGet", "Cell value, or fallback outside", "gridGet(grid, x, y, fallback)"),
            doc("std/grid", "gridSet", "Fresh grid with one cell replaced", "gridSet(grid, x, y, value) -> Grid"),
            doc("std/grid", "neighbors4", "Orthogonal in-bounds neighbours", "neighbors4(grid, x, y) -> List"),
            doc("std/grid", "neighbors8", "Neighbours including diagonals", "neighbors8(grid, x, y) -> List"),
            doc("std/grid", "gridMap", "Maps every cell with (value, x, y)", "gridMap(grid) { transform } -> Grid"),
            doc("std/grid", "gridCountWhere", "Cells satisfying the predicate", "gridCountWhere(grid) { predicate } -> Int"),
            doc("std/grid", "gridFindAll", "Every [x, y] whose cell equals value", "gridFindAll(grid, value) -> List"),
            doc("std/grid", "floodFill", "Connected region of equal cells", "floodFill(grid, startX, startY) -> List"),
            doc("std/grid", "bfsPath", "Shortest 4-connected path, or []", "bfsPath(grid, startX, startY, goalX, goalY) { passable }"),
            doc("std/grid", "gridRows", "Rows as lists, top first", "gridRows(grid) -> List"),
            doc("std/easing", "linear", "Identity curve, clamped", "linear(t) -> Float"),
            doc("std/easing", "easeInQuad", "Quadratic ease-in", "easeInQuad(t) -> Float"),
            doc("std/easing", "easeOutQuad", "Quadratic ease-out", "easeOutQuad(t) -> Float"),
            doc("std/easing", "easeInOutQuad", "Quadratic ease in-out", "easeInOutQuad(t) -> Float"),
            doc("std/easing", "easeInCubic", "Cubic ease-in", "easeInCubic(t) -> Float"),
            doc("std/easing", "easeOutCubic", "Cubic ease-out", "easeOutCubic(t) -> Float"),
            doc("std/easing", "easeInOutCubic", "Cubic ease in-out", "easeInOutCubic(t) -> Float"),
            doc("std/easing", "easeOutQuart", "Quartic ease-out", "easeOutQuart(t) -> Float"),
            doc("std/easing", "easeOutBack", "Overshoot then settle (UI pop-in)", "easeOutBack(t) -> Float"),
            doc("std/easing", "easeInBack", "Pull back then accelerate", "easeInBack(t) -> Float"),
            doc("std/easing", "easeOutBounce", "Bouncing landing curve", "easeOutBounce(t) -> Float"),
            doc("std/easing", "smoothstep", "Hermite smoothstep", "smoothstep(t) -> Float"),
            doc("std/easing", "smootherstep", "Quintic smootherstep", "smootherstep(t) -> Float"),
            doc("std/easing", "pingPong", "Triangle wave 0-1-0", "pingPong(t) -> Float"),
            doc("std/easing", "step", "0 before edge, 1 after", "step(edge, t) -> Float"),
            doc("std/easing", "pulse", "Smooth rise-and-fall pulse", "pulse(t) -> Float"),
            doc("std/easing", "tweenValue", "Applies a curve to a value range", "tweenValue(from, to, t) { curve } -> Float"),
            doc("std/vec", "vec2", "Builds a 2D vector", "vec2(...)"),
            doc("std/vec", "vecZero", "Zero vector", "vecZero(...)"),
            doc("std/vec", "vecAdd", "Vector sum", "vecAdd(...)"),
            doc("std/vec", "vecSub", "Vector difference", "vecSub(...)"),
            doc("std/vec", "vecScale", "Scales a vector", "vecScale(...)"),
            doc("std/vec", "vecNegate", "Opposite vector", "vecNegate(...)"),
            doc("std/vec", "vecDot", "Dot product", "vecDot(...)"),
            doc("std/vec", "vecCross", "2D cross product (z)", "vecCross(...)"),
            doc("std/vec", "vecLengthSquared", "Squared length", "vecLengthSquared(...)"),
            doc("std/vec", "vecLength", "Length", "vecLength(...)"),
            doc("std/vec", "vecDistance", "Distance between points", "vecDistance(...)"),
            doc("std/vec", "vecDistanceSquared", "Squared distance", "vecDistanceSquared(...)"),
            doc("std/vec", "vecNormalize", "Unit vector; zero stays zero", "vecNormalize(...)"),
            doc("std/vec", "vecIsZero", "True for the zero vector", "vecIsZero(...)"),
            doc("std/vec", "vecLerp", "Interpolates vectors, t clamped", "vecLerp(...)"),
            doc("std/vec", "vecMoveToward", "Moves toward a target, capped", "vecMoveToward(...)"),
            doc("std/vec", "vecClampLength", "Caps vector length", "vecClampLength(...)"),
            doc("std/vec", "vecPerp", "90-degree counter-clockwise", "vecPerp(...)"),
            doc("std/vec", "vecRotate", "Rotates by radians", "vecRotate(...)"),
            doc("std/vec", "vecAngle", "Angle in radians", "vecAngle(...)"),
            doc("std/vec", "vecFromAngle", "Vector from angle and length", "vecFromAngle(...)"),
            doc("std/vec", "vecReflect", "Reflects off a normal", "vecReflect(...)"),
            doc("std/vec", "vecProject", "Projection onto another vector", "vecProject(...)"),
            doc("std/vec", "vecEquals", "Approximate vector equality", "vecEquals(...)"),
            doc("std/random", "rng", "Seeded deterministic generator", "rng(...) -> {value, rng}"),
            doc("std/random", "nextInt32", "Raw 32-bit draw", "nextInt32(...) -> {value, rng}"),
            doc("std/random", "nextInt", "Uniform Int in [0, bound)", "nextInt(...) -> {value, rng}"),
            doc("std/random", "nextIntIn", "Uniform Int in [low, high]", "nextIntIn(...) -> {value, rng}"),
            doc("std/random", "nextFloat", "Uniform Float in [0, 1)", "nextFloat(...) -> {value, rng}"),
            doc("std/random", "nextFloatIn", "Uniform Float in [low, high)", "nextFloatIn(...) -> {value, rng}"),
            doc("std/random", "nextBool", "Random Bool", "nextBool(...) -> {value, rng}"),
            doc("std/random", "chance", "True with given probability", "chance(...) -> {value, rng}"),
            doc("std/random", "pick", "Picks an element (typed result)", "pick(...) -> {value, rng}"),
            doc("std/random", "shuffle", "Fisher-Yates shuffle", "shuffle(...) -> {value, rng}"),
            doc("std/random", "weightedPick", "Weighted pick (typed result)", "weightedPick(...) -> {value, rng}"),
            doc("std/random", "splitRng", "Splits into two streams", "splitRng(...) -> {value, rng}"),
            doc("std/color", "rgba", "RGBA color, channels clamped", "rgba(...)"),
            doc("std/color", "rgb", "Opaque RGB color", "rgb(...)"),
            doc("std/color", "colorBlack", "Black", "colorBlack(...)"),
            doc("std/color", "colorWhite", "White", "colorWhite(...)"),
            doc("std/color", "colorTransparent", "Transparent black", "colorTransparent(...)"),
            doc("std/color", "withAlpha", "Copy with new alpha", "withAlpha(...)"),
            doc("std/color", "colorLerp", "Interpolates colors", "colorLerp(...)"),
            doc("std/color", "colorScale", "Scales RGB brightness", "colorScale(...)"),
            doc("std/color", "colorMix", "Midpoint mix", "colorMix(...)"),
            doc("std/color", "colorOver", "Source-over composite", "colorOver(...)"),
            doc("std/color", "luminance", "Rec. 709 luminance", "luminance(...)"),
            doc("std/color", "isDark", "True when luminance < 0.5", "isDark(...)"),
            doc("std/color", "toHex", "#rrggbb text form", "toHex(...)"),
            doc("std/color", "toHexAlpha", "#rrggbbaa text form", "toHexAlpha(...)"),
            doc("std/color", "parseHex", "Parses hex color (typed result)", "parseHex(...)"),
            doc("std/color", "hsl", "HSL to RGB", "hsl(...)"),
            doc("std/color", "colorEquals", "Approximate color equality", "colorEquals(...)"),
            doc("std/fsm", "fsm", "New machine in initial state", "fsm(...)"),
            doc("std/fsm", "fsmOn", "Declares a transition", "fsmOn(...)"),
            doc("std/fsm", "fsmState", "Current state", "fsmState(...)"),
            doc("std/fsm", "fsmCan", "True when event is accepted", "fsmCan(...)"),
            doc("std/fsm", "fsmEvents", "Events accepted now, sorted", "fsmEvents(...)"),
            doc("std/fsm", "fsmStates", "All known states, sorted", "fsmStates(...)"),
            doc("std/fsm", "fsmSend", "Sends event (typed result)", "fsmSend(...)"),
            doc("std/fsm", "fsmSendAll", "Sends a sequence (typed result)", "fsmSendAll(...)"),
            doc("std/fsm", "fsmHistory", "Visited states", "fsmHistory(...)"),
            doc("std/fsm", "fsmReset", "Back to initial state", "fsmReset(...)"),
            doc("std/fsm", "fsmIs", "True in the given state", "fsmIs(...)"),
            doc("std/timer", "cooldown", "Tick cooldown, ready now", "cooldown(...)"),
            doc("std/timer", "cooldownReady", "True when usable", "cooldownReady(...)"),
            doc("std/timer", "cooldownStart", "Starts the cooldown", "cooldownStart(...)"),
            doc("std/timer", "cooldownTick", "Advances; reports justReady", "cooldownTick(...)"),
            doc("std/timer", "cooldownProgress", "Elapsed fraction [0,1]", "cooldownProgress(...)"),
            doc("std/timer", "cooldownUse", "Use or typed cooldown error", "cooldownUse(...)"),
            doc("std/timer", "countdown", "Second countdown", "countdown(...)"),
            doc("std/timer", "countdownDone", "True when finished", "countdownDone(...)"),
            doc("std/timer", "countdownTick", "Advances; reports justDone", "countdownTick(...)"),
            doc("std/timer", "countdownProgress", "Elapsed fraction [0,1]", "countdownProgress(...)"),
            doc("std/timer", "interval", "Repeating tick interval", "interval(...)"),
            doc("std/timer", "intervalTick", "Advances; counts firings", "intervalTick(...)"),
            doc("std/inventory", "inventory", "Empty slot inventory", "inventory(...)"),
            doc("std/inventory", "inventoryCount", "Units of an item", "inventoryCount(...)"),
            doc("std/inventory", "inventoryHas", "True when count available", "inventoryHas(...)"),
            doc("std/inventory", "inventoryFreeSlots", "Empty slots", "inventoryFreeSlots(...)"),
            doc("std/inventory", "inventoryUsedSlots", "Occupied slots", "inventoryUsedSlots(...)"),
            doc("std/inventory", "inventoryAdd", "Adds with stacking (typed result)", "inventoryAdd(...)"),
            doc("std/inventory", "inventoryRemove", "Removes across stacks (typed result)", "inventoryRemove(...)"),
            doc("std/inventory", "inventoryItems", "Distinct items, sorted", "inventoryItems(...)"),
            doc("std/inventory", "inventoryTotal", "Total units held", "inventoryTotal(...)"),
            doc("std/hex", "hex", "Axial hex coordinate [q, r]", "hex(...)"),
            doc("std/hex", "hexQ", "Hex q coordinate", "hexQ(...)"),
            doc("std/hex", "hexR", "Hex r coordinate", "hexR(...)"),
            doc("std/hex", "hexS", "Implicit cube s coordinate", "hexS(...)"),
            doc("std/hex", "hexAdd", "Hex vector addition", "hexAdd(...)"),
            doc("std/hex", "hexSubtract", "Hex vector subtraction", "hexSubtract(...)"),
            doc("std/hex", "hexScale", "Scale a hex vector", "hexScale(...)"),
            doc("std/hex", "hexEqual", "Hex equality", "hexEqual(...)"),
            doc("std/hex", "hexDirection", "Unit step for direction 0..5 (result)", "hexDirection(...)"),
            doc("std/hex", "hexNeighbor", "Neighbour in one direction", "hexNeighbor(...)"),
            doc("std/hex", "hexNeighbors", "All six neighbours", "hexNeighbors(...)"),
            doc("std/hex", "hexLength", "Steps from origin", "hexLength(...)"),
            doc("std/hex", "hexDistance", "Steps between hexes", "hexDistance(...)"),
            doc("std/hex", "hexAdjacent", "True when one step apart", "hexAdjacent(...)"),
            doc("std/hex", "hexRing", "Ring at exact radius", "hexRing(...)"),
            doc("std/hex", "hexRange", "All hexes within radius", "hexRange(...)"),
            doc("std/hex", "hexRound", "Round fractional cube coords", "hexRound(...)"),
            doc("std/hex", "hexLine", "Hex line between two cells", "hexLine(...)"),
            doc("std/hex", "hexRotateLeft", "Rotate 60 degrees CCW", "hexRotateLeft(...)"),
            doc("std/hex", "hexRotateRight", "Rotate 60 degrees CW", "hexRotateRight(...)"),
            doc("std/hex", "hexRotateAround", "Rotate around a center", "hexRotateAround(...)"),
            doc("std/hex", "hexToPixelPointy", "Pointy-top pixel center", "hexToPixelPointy(...)"),
            doc("std/hex", "hexToPixelFlat", "Flat-top pixel center", "hexToPixelFlat(...)"),
            doc("std/hex", "pixelToHexPointy", "Hex under pointy-top pixel", "pixelToHexPointy(...)"),
            doc("std/hex", "pixelToHexFlat", "Hex under flat-top pixel", "pixelToHexFlat(...)"),
            doc("std/hex", "hexKey", "Stable q,r map key", "hexKey(...)"),
            doc("std/hex", "hexFromKey", "Parse a hex key (result)", "hexFromKey(...)"),
            doc("std/quest", "makeQuest", "Build a quest (typed result)", "makeQuest(...)"),
            doc("std/quest", "questStart", "Start when prerequisites met", "questStart(...)"),
            doc("std/quest", "questAdvance", "Advance an objective", "questAdvance(...)"),
            doc("std/quest", "questCompleteObjective", "Complete one objective", "questCompleteObjective(...)"),
            doc("std/quest", "questFail", "Fail a quest", "questFail(...)"),
            doc("std/quest", "questProgress", "Completion fraction [0,1]", "questProgress(...)"),
            doc("std/quest", "questIsComplete", "True when completed", "questIsComplete(...)"),
            doc("std/quest", "questObjective", "Objective by id or null", "questObjective(...)"),
            doc("std/quest", "questRemaining", "Open objectives", "questRemaining(...)"),
            doc("std/quest", "questSummary", "One-line journal summary", "questSummary(...)"),
            doc("std/quest", "makeQuestLog", "Empty quest log", "makeQuestLog(...)"),
            doc("std/quest", "questLogAdd", "Add a quest to the log", "questLogAdd(...)"),
            doc("std/quest", "questLogGet", "Quest by id or null", "questLogGet(...)"),
            doc("std/quest", "questLogReplace", "Replace a quest in the log", "questLogReplace(...)"),
            doc("std/quest", "questLogAdvance", "Advance inside the log", "questLogAdvance(...)"),
            doc("std/quest", "questLogActive", "Active quests", "questLogActive(...)"),
            doc("std/quest", "questLogCompletedIds", "Completed quest ids", "questLogCompletedIds(...)"),
            doc("std/dialogue", "dialogueChoice", "Choice spec with flag gates", "dialogueChoice(...)"),
            doc("std/dialogue", "makeDialogue", "Build and validate a graph", "makeDialogue(...)"),
            doc("std/dialogue", "dialogueStart", "Fresh dialogue session", "dialogueStart(...)"),
            doc("std/dialogue", "dialogueCurrent", "Current node or null", "dialogueCurrent(...)"),
            doc("std/dialogue", "dialogueIsEnded", "True when conversation ended", "dialogueIsEnded(...)"),
            doc("std/dialogue", "dialogueHasFlag", "Session flag check", "dialogueHasFlag(...)"),
            doc("std/dialogue", "dialogueHasVisited", "Node visited check", "dialogueHasVisited(...)"),
            doc("std/dialogue", "dialogueChoices", "Available choices", "dialogueChoices(...)"),
            doc("std/dialogue", "dialogueChoose", "Take a choice (typed result)", "dialogueChoose(...)"),
            doc("std/dialogue", "dialogueSetFlag", "Set a session flag", "dialogueSetFlag(...)"),
            doc("std/dialogue", "dialogueUnreachable", "Unreachable node ids", "dialogueUnreachable(...)"),
            doc("std/save", "saveCanonical", "Key-sorted canonical value", "saveCanonical(...)"),
            doc("std/save", "saveChecksumText", "FNV-1a checksum", "saveChecksumText(...)"),
            doc("std/save", "saveWrap", "Versioned save envelope", "saveWrap(...)"),
            doc("std/save", "saveVersion", "Envelope schema version", "saveVersion(...)"),
            doc("std/save", "savePayload", "Envelope payload", "savePayload(...)"),
            doc("std/save", "saveValidate", "Shape and checksum validation", "saveValidate(...)"),
            doc("std/save", "saveMigrate", "Migration chain to target version", "saveMigrate(...)"),
            doc("std/save", "saveNeedsMigration", "Older than current schema", "saveNeedsMigration(...)"),
            doc("std/turn", "makeTurnOrder", "Initiative order from [id, speed] pairs", "makeTurnOrder(...)"),
            doc("std/turn", "turnCurrent", "Whose turn it is", "turnCurrent(...)"),
            doc("std/turn", "turnRound", "Current round", "turnRound(...)"),
            doc("std/turn", "turnOrderIds", "Ids in acting order", "turnOrderIds(...)"),
            doc("std/turn", "turnAdvance", "End current turn", "turnAdvance(...)"),
            doc("std/turn", "turnPeek", "Upcoming turns", "turnPeek(...)"),
            doc("std/turn", "turnAdd", "Add entrant mid-combat", "turnAdd(...)"),
            doc("std/turn", "turnRemove", "Remove entrant", "turnRemove(...)"),
            doc("std/turn", "turnDelay", "Delay entrant by positions", "turnDelay(...)"),
            doc("std/turn", "turnSetSpeed", "Change speed and re-sort", "turnSetSpeed(...)"),
            doc("std/behavior", "btCondition", "Condition leaf", "btCondition(...)"),
            doc("std/behavior", "btAction", "Action leaf", "btAction(...)"),
            doc("std/behavior", "btSequence", "Sequence composite", "btSequence(...)"),
            doc("std/behavior", "btSelector", "Selector composite", "btSelector(...)"),
            doc("std/behavior", "btParallel", "Parallel composite with threshold", "btParallel(...)"),
            doc("std/behavior", "btInvert", "Invert decorator", "btInvert(...)"),
            doc("std/behavior", "btSucceed", "Always-succeed decorator", "btSucceed(...)"),
            doc("std/behavior", "btRepeatUntilFail", "Repeat until failure", "btRepeatUntilFail(...)"),
            doc("std/behavior", "btValidate", "Validate tree and handlers", "btValidate(...)"),
            doc("std/behavior", "btTick", "Tick tree against a blackboard", "btTick(...)"),
            doc("std/behavior", "btNodeCount", "Tree node count", "btNodeCount(...)"),
            doc("std/behavior", "btLeafNames", "Leaf names in tick order", "btLeafNames(...)"),
        )

    private fun doc(
        module: String,
        name: String,
        summary: String,
        signature: String,
    ): HostFunctionDoc = HostFunctionDoc(name, module, summary, signature)

    private val RESULT_SOURCE: String =
        """
        // std/result: typed results as data, never exceptions.
        // A result is {ok: Bool, value: Any, error: Any}; the same
        // shape awaitResult and the host result* helpers produce.

        export fun ok<T>(value: T): Map {
            return {ok: true, value: value, error: null}
        }

        export fun err<E>(error: E): Map {
            return {ok: false, value: null, error: error}
        }

        export fun isOk(result: Map): Bool {
            return result.ok == true
        }

        export fun isErr(result: Map): Bool {
            return result.ok != true
        }

        export fun valueOr<T>(result: Map, fallback: T): T {
            if (result.ok == true) { return result.value }
            return fallback
        }

        export fun errorOr<E>(result: Map, fallback: E): E {
            if (result.ok == true) { return fallback }
            return result.error
        }

        // Transforms the value of an ok result; errors pass through.
        export fun mapResult(result: Map, transform: (Any) -> Any): Map {
            if (result.ok == true) { return ok(transform(result.value)) }
            return result
        }

        // Transforms the error of a failed result; ok passes through.
        export fun mapError(result: Map, transform: (Any) -> Any): Map {
            if (result.ok == true) { return result }
            return err(transform(result.error))
        }

        // Chains a result-returning step: the flatMap of results.
        export fun andThen(result: Map, step: (Any) -> Map): Map {
            if (result.ok == true) { return step(result.value) }
            return result
        }

        // Recovers from an error with a result-returning step.
        export fun orElse(result: Map, recover: (Any) -> Map): Map {
            if (result.ok == true) { return result }
            return recover(result.error)
        }

        // Runs block, capturing a throw as a typed error result.
        export fun catching(block: () -> Any): Map {
            try {
                return ok(block())
            } catch (thrown) {
                return err(thrown)
            }
        }

        // First ok wins; when all fail, the last error is returned.
        export fun firstOk(results: List<Map>): Map {
            var last = err({kind: "Empty", message: "firstOk of no results"})
            for (result in results) {
                if (result.ok == true) { return result }
                last = result
            }
            return last
        }

        // All-or-nothing: ok of every value, or the first error.
        export fun collectResults(results: List<Map>): Map {
            var values = []
            for (result in results) {
                if (result.ok != true) { return result }
                values = values + [result.value]
            }
            return ok(values)
        }

        // Splits results into {values: [...], errors: [...]}.
        export fun partitionResults(results: List<Map>): Map {
            var values = []
            var errors = []
            for (result in results) {
                if (result.ok == true) {
                    values = values + [result.value]
                } else {
                    errors = errors + [result.error]
                }
            }
            return {values: values, errors: errors}
        }
        """.trimIndent()

    private val SEQ_SOURCE: String =
        """
        // std/seq: sequence combinators over lists with closures.
        // Every function is pure: inputs are never mutated, results
        // are fresh lists, matching Rotlang value semantics.

        export fun fold<T, U>(list: List<T>, initial: U, combine: (U, T) -> U): U {
            var acc = initial
            for (item in list) {
                acc = combine(acc, item)
            }
            return acc
        }

        // Like fold, keeping every intermediate accumulator.
        export fun scan<T, U>(list: List<T>, initial: U, combine: (U, T) -> U): List<U> {
            var acc = initial
            var out = [acc]
            for (item in list) {
                acc = combine(acc, item)
                out = out + [acc]
            }
            return out
        }

        export fun countWhere<T>(list: List<T>, predicate: (T) -> Bool): Int {
            var count = 0
            for (item in list) {
                if (predicate(item)) { count += 1 }
            }
            return count
        }

        export fun firstWhere<T>(list: List<T>, predicate: (T) -> Bool, fallback: T): T {
            for (item in list) {
                if (predicate(item)) { return item }
            }
            return fallback
        }

        export fun lastWhere<T>(list: List<T>, predicate: (T) -> Bool, fallback: T): T {
            var found = fallback
            for (item in list) {
                if (predicate(item)) { found = item }
            }
            return found
        }

        export fun sumBy(list, selector) {
            var total = 0
            for (item in list) {
                total += selector(item)
            }
            return total
        }

        export fun maxByOr<T>(list: List<T>, selector: (T) -> Float, fallback: T): T {
            var best = fallback
            var bestKey = 0.0
            var found = false
            for (item in list) {
                val key = selector(item)
                if (!found || key > bestKey) {
                    best = item
                    bestKey = key
                    found = true
                }
            }
            return best
        }

        export fun minByOr<T>(list: List<T>, selector: (T) -> Float, fallback: T): T {
            var best = fallback
            var bestKey = 0.0
            var found = false
            for (item in list) {
                val key = selector(item)
                if (!found || key < bestKey) {
                    best = item
                    bestKey = key
                    found = true
                }
            }
            return best
        }

        // Typed sumBy variants: the selector flavour decides the
        // result flavour, exactly like min/max. Plain sumBy keeps
        // the numeric flavour of whatever the selector returns.
        export fun sumByInt<T>(list: List<T>, selector: (T) -> Int): Int {
            var total = 0
            for (item in list) {
                total += selector(item)
            }
            return total
        }

        export fun sumByFloat<T>(list: List<T>, selector: (T) -> Float): Float {
            var total = 0.0
            for (item in list) {
                total += selector(item)
            }
            return total
        }

        // Pairs two lists element-wise until the shorter one ends.
        export fun zipWith<T, U, V>(left: List<T>, right: List<U>, combine: (T, U) -> V): List<V> {
            var out = []
            var index = 0
            while (index < len(left) && index < len(right)) {
                out = out + [combine(left[index], right[index])]
                index += 1
            }
            return out
        }

        // Overlapping windows of the given size, in order.
        export fun windows<T>(list: List<T>, size: Int): List<List<T>> {
            var out = []
            if (size <= 0) { return out }
            var start = 0
            while (start + size <= len(list)) {
                var window = []
                var offset = 0
                while (offset < size) {
                    window = window + [list[start + offset]]
                    offset += 1
                }
                out = out + [window]
                start += 1
            }
            return out
        }

        // Consecutive chunks of the given size; the last may be short.
        export fun chunked<T>(list: List<T>, size: Int): List<List<T>> {
            var out = []
            if (size <= 0) { return out }
            var start = 0
            while (start < len(list)) {
                var chunk = []
                var offset = 0
                while (offset < size && start + offset < len(list)) {
                    chunk = chunk + [list[start + offset]]
                    offset += 1
                }
                out = out + [chunk]
                start += size
            }
            return out
        }

        // First occurrence of each key wins, order preserved.
        export fun distinctBy<T>(list: List<T>, selector: (T) -> Any): List<T> {
            var seen = []
            var out = []
            for (item in list) {
                val key = selector(item)
                var known = false
                for (previous in seen) {
                    if (previous == key) { known = true }
                }
                if (!known) {
                    seen = seen + [key]
                    out = out + [item]
                }
            }
            return out
        }

        // Groups items by key into a map of lists, order preserved
        // inside each group. Map keys are strings, so the selector
        // result is rendered with str() (groupBy(xs) { len(it) }
        // groups under "3", "4", ...).
        export fun groupBy<T>(list: List<T>, selector: (T) -> Any): Map {
            var groups = {}
            for (item in list) {
                val key = str(selector(item))
                if (hasKey(groups, key)) {
                    groups[key] = groups[key] + [item]
                } else {
                    groups[key] = [item]
                }
            }
            return groups
        }

        // Splits into {matching: [...], rest: [...]} by predicate.
        export fun partition<T>(list: List<T>, predicate: (T) -> Bool): Map {
            var matching = []
            var rest = []
            for (item in list) {
                if (predicate(item)) {
                    matching = matching + [item]
                } else {
                    rest = rest + [item]
                }
            }
            return {matching: matching, rest: rest}
        }

        // Maps then flattens one level: each item becomes a list.
        export fun flatMap<T, U>(list: List<T>, transform: (T) -> List<U>): List<U> {
            var out = []
            for (item in list) {
                for (inner in transform(item)) {
                    out = out + [inner]
                }
            }
            return out
        }
        """.trimIndent()

    private val ASYNC_SOURCE: String =
        """
        // std/async: suspend helpers over the deterministic scheduler.
        // Time is ticks, never wall clock, so games and replays stay
        // deterministic. Errors are typed result maps.

        import { ok, err } from "std/result"

        // Waits ticks, then runs the suspend block, returning its value.
        export suspend fun afterTicks<T>(ticks: Int, block: suspend () -> T): T {
            delayTicks(ticks)
            return block()
        }

        // Runs block, retrying failures with a fixed tick backoff.
        // Returns the result map of the final attempt.
        export suspend fun retryTimes<T>(times: Int, backoffTicks: Int, block: suspend () -> T): Map {
            var attempt = 0
            var lastError: Any = {kind: "Retry", message: "no attempts"}
            while (attempt < times) {
                try {
                    return ok(block())
                } catch (thrown) {
                    lastError = thrown
                    attempt += 1
                    if (attempt < times) { delayTicks(backoffTicks) }
                }
            }
            return err(lastError)
        }

        // withTimeout as a result: timeout is data, not a null.
        export suspend fun timeoutResult<T>(ticks: Int, block: suspend () -> T): Map {
            val value = withTimeout(ticks) { block() }
            if (value == null) {
                return err({kind: "Timeout", message: "timed out after " + str(ticks) + " ticks"})
            }
            return ok(value)
        }

        // Awaits every task as a result, preserving input order.
        export suspend fun awaitAllResults(tasks: List<Int>): List<Map> {
            var results = []
            for (task in tasks) {
                results = results + [awaitResult(task)]
            }
            return results
        }

        // Sends every value, then closes the channel.
        export suspend fun sendAll(channelId: Int, values: List<Any>) {
            for (value in values) {
                send(channelId, value)
            }
            closeChannel(channelId)
        }

        // Receives until the channel closes; returns every value.
        export suspend fun receiveAll(channelId: Int): List<Any> {
            var values = []
            var open = true
            while (open) {
                try {
                    values = values + [receive(channelId)]
                } catch (thrown) {
                    if (thrown.kind == "ChannelClosed") {
                        open = false
                    } else {
                        throw thrown
                    }
                }
            }
            return values
        }

        // Runs block every periodTicks until it returns false.
        // Returns how many times it ran.
        export suspend fun repeatEvery(periodTicks: Int, block: suspend () -> Bool): Int {
            var runs = 0
            var keepGoing = true
            while (keepGoing) {
                delayTicks(periodTicks)
                runs += 1
                keepGoing = block() == true
            }
            return runs
        }

        // Races two suspend blocks: first to finish wins as a result,
        // the loser is cancelled. Ties go to the left block.
        export suspend fun race<T>(left: suspend () -> T, right: suspend () -> T): Map {
            val leftTask = async { left() }
            val rightTask = async { right() }
            var winner = -1
            while (winner == -1) {
                if (taskState(leftTask) == "completed" || taskState(leftTask) == "failed" || taskState(leftTask) == "cancelled") {
                    winner = leftTask
                } else if (taskState(rightTask) == "completed" || taskState(rightTask) == "failed" || taskState(rightTask) == "cancelled") {
                    winner = rightTask
                } else {
                    // Poll once per tick: yieldNow would spin at the
                    // same tick and starve the racers' timers.
                    delayTicks(1)
                }
            }
            if (winner == leftTask) {
                cancelTask(rightTask)
            } else {
                cancelTask(leftTask)
            }
            return awaitResult(winner)
        }
        """.trimIndent()
}
