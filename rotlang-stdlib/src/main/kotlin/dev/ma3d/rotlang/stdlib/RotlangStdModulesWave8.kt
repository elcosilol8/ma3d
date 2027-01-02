package dev.ma3d.rotlang.stdlib

/*
 * Wave 8 source-level std modules: std/option, std/math, std/text and
 * std/grid, written in Rotlang itself like std/result, std/seq and
 * std/async. One path: the same code runs on the VM in development
 * and AOT-compiles for export. Errors are typed data (result maps
 * for expected failures, thrown {kind, message} maps for programmer
 * errors), never host exceptions. Signatures are typed with
 * generics so game code gets checker inference at every call site.
 */

internal val OPTION_SOURCE: String =
    """
    // std/option: optional values as data, the companion of
    // std/result. An option is {some: Bool, value: Any}; prefer it
    // over null when absence is part of the domain (no target, no
    // drop, empty slot), because combinators chain without guards.

    import { ok, err } from "std/result"

    export fun some<T>(value: T): Map {
        return {some: true, value: value}
    }

    export fun none(): Map {
        return {some: false, value: null}
    }

    export fun isSome(option: Map): Bool {
        return option.some == true
    }

    export fun isNone(option: Map): Bool {
        return option.some != true
    }

    // Bridges the nullable world: null becomes none, anything else some.
    export fun optionOf<T>(value: T?): Map {
        if (value == null) { return none() }
        return some(value)
    }

    export fun optionValueOr<T>(option: Map, fallback: T): T {
        if (option.some == true) { return option.value }
        return fallback
    }

    // Transforms the value of a some; none passes through.
    export fun mapOption(option: Map, transform: (Any) -> Any): Map {
        if (option.some == true) { return some(transform(option.value)) }
        return option
    }

    // Chains an option-returning step: the flatMap of options.
    export fun andThenOption(option: Map, step: (Any) -> Map): Map {
        if (option.some == true) { return step(option.value) }
        return option
    }

    // Keeps a some only when the predicate holds for its value.
    export fun filterOption(option: Map, predicate: (Any) -> Bool): Map {
        if (option.some == true && predicate(option.value)) {
            return option
        }
        return none()
    }

    // First some wins; none when every option is none.
    export fun firstSome(options: List<Map>): Map {
        for (option in options) {
            if (option.some == true) { return option }
        }
        return none()
    }

    // All-or-nothing: some of every value, or none.
    export fun collectOptions(options: List<Map>): Map {
        var values = []
        for (option in options) {
            if (option.some != true) { return none() }
            values = values + [option.value]
        }
        return some(values)
    }

    // Pairs two options: some([a, b]) when both are some.
    export fun zipOptions(left: Map, right: Map): Map {
        if (left.some == true && right.some == true) {
            return some([left.value, right.value])
        }
        return none()
    }

    // Runs the block only for a some value; returns the option.
    export fun tapOption(option: Map, block: (Any) -> Any): Map {
        if (option.some == true) { block(option.value) }
        return option
    }

    // Option to result: none becomes err(error).
    export fun toResult(option: Map, error: Any): Map {
        if (option.some == true) { return ok(option.value) }
        return err(error)
    }

    // Result to option: err becomes none, dropping the error.
    export fun fromResult(result: Map): Map {
        if (result.ok == true) { return some(result.value) }
        return none()
    }

    // Equality by value: two nones are equal, somes compare values.
    export fun optionEquals(left: Map, right: Map): Bool {
        if (left.some != true && right.some != true) { return true }
        if (left.some == true && right.some == true) {
            return left.value == right.value
        }
        return false
    }
    """.trimIndent()

internal val MATH_SOURCE: String =
    """
    // std/math: integer and float helpers in Rotlang, keeping the
    // numeric flavour rules of the builtins (Int in, Int out; any
    // Float widens). Deterministic and pure: no clock, no random.

    import { ok, err } from "std/result"

    // Wraps value into [low, high): wrapInt(370, 0, 360) == 10.
    export fun wrapInt(value: Int, low: Int, high: Int): Int {
        val span = high - low
        if (span <= 0) {
            throw {kind: "Range", message: "wrapInt needs low < high"}
        }
        var wrapped = (value - low) % span
        if (wrapped < 0) { wrapped += span }
        return low + wrapped
    }

    // Positive modulo: modPositive(-1, 8) == 7, for ring buffers.
    export fun modPositive(value: Int, modulus: Int): Int {
        if (modulus <= 0) {
            throw {kind: "Range", message: "modPositive needs modulus > 0"}
        }
        val rest = value % modulus
        if (rest < 0) { return rest + modulus }
        return rest
    }

    // -1, 0 or 1 for an Int, without going through Float.
    export fun signInt(value: Int): Int {
        if (value > 0) { return 1 }
        if (value < 0) { return -1 }
        return 0
    }

    // Moves current toward target by at most maxDelta (Int version
    // of moveTowards, for grid movement and counters).
    export fun approachInt(current: Int, target: Int, maxDelta: Int): Int {
        if (maxDelta < 0) {
            throw {kind: "Range", message: "approachInt needs maxDelta >= 0"}
        }
        if (current < target) { return min(current + maxDelta, target) }
        return max(current - maxDelta, target)
    }

    // Greatest common divisor of two Ints, always non-negative.
    export fun gcdInt(a: Int, b: Int): Int {
        var x = abs(a)
        var y = abs(b)
        while (y != 0) {
            val rest = x % y
            x = y
            y = rest
        }
        return x
    }

    // Least common multiple; 0 when either side is 0.
    export fun lcmInt(a: Int, b: Int): Int {
        if (a == 0 || b == 0) { return 0 }
        return abs(a / gcdInt(a, b) * b)
    }

    // Integer division rounding to nearest, halves away from zero.
    export fun divRound(a: Int, b: Int): Int {
        if (b == 0) {
            throw {kind: "Range", message: "divRound by zero"}
        }
        val quotient = a / b
        val rest = a % b
        if (abs(rest) * 2 >= abs(b)) {
            return quotient + signInt(a) * signInt(b)
        }
        return quotient
    }

    // True when value is a power of two (1, 2, 4, ...).
    export fun isPowerOfTwo(value: Int): Bool {
        if (value <= 0) { return false }
        var rest = value
        while (rest % 2 == 0) {
            rest = rest / 2
        }
        return rest == 1
    }

    // Smallest power of two >= value (at least 1), for buffer sizes.
    export fun nextPowerOfTwo(value: Int): Int {
        var result = 1
        while (result < value) {
            result = result * 2
        }
        return result
    }

    // Number of set bits in the two's-complement low 63 bits.
    export fun bitCount(value: Int): Int {
        var rest = value
        var count = 0
        var bits = 0
        while (bits < 63) {
            if (rest % 2 != 0) { count += 1 }
            rest = rest / 2
            bits += 1
        }
        return count
    }

    // Factorial as a typed result: overflow is data, not a wrap.
    export fun factorialResult(value: Int): Map {
        if (value < 0) {
            return err({kind: "Range", message: "factorial of a negative"})
        }
        var result = 1
        var factor = 2
        while (factor <= value) {
            if (result > 9223372036854775807 / factor) {
                return err({kind: "Overflow", message: "factorial overflow"})
            }
            result = result * factor
            factor += 1
        }
        return ok(result)
    }

    // The n-th Fibonacci number (fibonacci(0) == 0, fibonacci(1) == 1).
    export fun fibonacci(value: Int): Int {
        if (value < 0) {
            throw {kind: "Range", message: "fibonacci of a negative"}
        }
        var a = 0
        var b = 1
        var index = 0
        while (index < value) {
            val next = a + b
            a = b
            b = next
            index += 1
        }
        return a
    }

    // Clamps a Float into [0, 1], the unit interval of UI and blends.
    export fun clamp01(value: Float): Float {
        return clamp(value, 0.0, 1.0)
    }

    // Where value sits between low and high, as a Float in [0, 1]
    // for value inside the range (unclamped outside it).
    export fun inverseLerp(low: Float, high: Float, value: Float): Float {
        if (high == low) {
            throw {kind: "Range", message: "inverseLerp needs low != high"}
        }
        return (value - low) / (high - low)
    }

    // Snaps value to the nearest multiple of step (grid snapping).
    export fun quantize(value: Float, step: Float): Float {
        if (step == 0.0) {
            throw {kind: "Range", message: "quantize needs step != 0"}
        }
        return float(round(value / step)) * step
    }

    // value as a percentage of total, 0.0 when total is 0.
    export fun percentOf(value: Float, total: Float): Float {
        if (total == 0.0) { return 0.0 }
        return value / total * 100.0
    }

    // True when a and b are within epsilon of each other.
    export fun approxEqual(a: Float, b: Float, epsilon: Float): Bool {
        return abs(a - b) <= epsilon
    }

    // Sum of the integers 1..value, exact Int arithmetic.
    export fun triangular(value: Int): Int {
        if (value <= 0) { return 0 }
        return value * (value + 1) / 2
    }
    """.trimIndent()

internal val TEXT_SOURCE: String =
    """
    // std/text: string helpers in Rotlang for HUDs, dialogue and
    // save files. Pure and deterministic; locale-free by design
    // (ASCII rules), so replays render identically everywhere.

    // Splits text into whitespace-separated words, dropping empties.
    export fun words(text: String): List<String> {
        var out: List<String> = []
        var current = ""
        for (ch in text) {
            if (ch == " " || ch == "\t" || ch == "\n" || ch == "\r") {
                if (len(current) > 0) {
                    out = out + [current]
                    current = ""
                }
            } else {
                current = current + ch
            }
        }
        if (len(current) > 0) { out = out + [current] }
        return out
    }

    // Splits text into lines on \n, tolerating \r\n endings.
    export fun lines(text: String): List<String> {
        var out: List<String> = []
        for (line in split(text, "\n")) {
            if (endsWith(line, "\r")) {
                out = out + [substring(line, 0, len(line) - 1)]
            } else {
                out = out + [line]
            }
        }
        return out
    }

    // URL/save-slot slug: lowercase ASCII letters and digits kept,
    // every other run collapsed to one dash, no leading/trailing dash.
    export fun slugify(text: String): String {
        var out = ""
        var pendingDash = false
        for (ch in lower(text)) {
            val code = codePoint(ch)
            val keep =
                (code >= 97 && code <= 122) || (code >= 48 && code <= 57)
            if (keep) {
                if (pendingDash && len(out) > 0) { out = out + "-" }
                pendingDash = false
                out = out + ch
            } else {
                pendingDash = true
            }
        }
        return out
    }

    // Capitalises the first letter of every word.
    export fun titleCase(text: String): String {
        var parts: List<String> = []
        for (word in words(text)) {
            if (len(word) == 1) {
                parts = parts + [upper(word)]
            } else {
                parts =
                    parts +
                        [upper(substring(word, 0, 1)) +
                            lower(substring(word, 1, len(word)))]
            }
        }
        return join(parts, " ")
    }

    // Greedy word wrap into lines of at most width characters.
    // A single word longer than width stays whole on its own line.
    export fun wrapText(text: String, width: Int): List<String> {
        if (width <= 0) {
            throw {kind: "Range", message: "wrapText needs width > 0"}
        }
        var out: List<String> = []
        var line = ""
        for (word in words(text)) {
            if (len(line) == 0) {
                line = word
            } else if (len(line) + 1 + len(word) <= width) {
                line = line + " " + word
            } else {
                out = out + [line]
                line = word
            }
        }
        if (len(line) > 0) { out = out + [line] }
        return out
    }

    // Groups an Int's digits: formatIntGrouped(1234567, ",") is
    // "1,234,567"; the sign is preserved.
    export fun formatIntGrouped(value: Int, separator: String): String {
        val negative = value < 0
        val digits = str(abs(value))
        var out = ""
        var index = 0
        while (index < len(digits)) {
            val remaining = len(digits) - index
            if (index > 0 && remaining % 3 == 0) {
                out = out + separator
            }
            out = out + substring(digits, index, index + 1)
            index += 1
        }
        if (negative) { return "-" + out }
        return out
    }

    // "1 coin" / "5 coins": count plus the right noun form.
    export fun plural(count: Int, singular: String, pluralForm: String): String {
        if (count == 1) { return str(count) + " " + singular }
        return str(count) + " " + pluralForm
    }

    // Shortens text to maxLength with a trailing ellipsis marker,
    // for nameplates that must fit a fixed-width HUD slot.
    export fun truncate(text: String, maxLength: Int): String {
        if (maxLength < 0) {
            throw {kind: "Range", message: "truncate needs maxLength >= 0"}
        }
        if (len(text) <= maxLength) { return text }
        if (maxLength <= 3) { return substring(text, 0, maxLength) }
        return substring(text, 0, maxLength - 3) + "..."
    }

    // Initials of every word: initials("Ada Lovelace") == "AL".
    export fun initials(text: String): String {
        var out = ""
        for (word in words(text)) {
            out = out + upper(substring(word, 0, 1))
        }
        return out
    }

    // Levenshtein edit distance, for fuzzy name/command matching.
    export fun levenshtein(a: String, b: String): Int {
        var previous: List<Int> = []
        var j = 0
        while (j <= len(b)) {
            previous = previous + [j]
            j += 1
        }
        var i = 1
        while (i <= len(a)) {
            var current: List<Int> = [i]
            j = 1
            while (j <= len(b)) {
                val cost =
                    if (charAt(a, i - 1) == charAt(b, j - 1)) { 0 } else { 1 }
                val deletion = previous[j] + 1
                val insertion = current[j - 1] + 1
                val substitution = previous[j - 1] + cost
                current = current + [min(deletion, min(insertion, substitution))]
                j += 1
            }
            previous = current
            i += 1
        }
        return previous[len(b)]
    }

    // True when text is empty or all whitespace.
    export fun isBlank(text: String): Bool {
        return len(trim(text)) == 0
    }

    // Repeats a separator-joined pattern count times.
    export fun repeatJoin(part: String, separator: String, count: Int): String {
        var parts: List<String> = []
        var index = 0
        while (index < count) {
            parts = parts + [part]
            index += 1
        }
        return join(parts, separator)
    }
    """.trimIndent()

internal val GRID_SOURCE: String =
    """
    // std/grid: immutable 2D grids for tile maps, inventories and
    // board games. A grid is {width, height, cells} with cells in
    // row-major order; every update returns a fresh grid, matching
    // Rotlang value semantics. Coordinates are [x, y] lists.

    // A width x height grid filled with one value.
    export fun makeGrid(width: Int, height: Int, fill: Any): Map {
        if (width <= 0 || height <= 0) {
            throw {kind: "Range", message: "makeGrid needs positive size"}
        }
        var cells = []
        var index = 0
        while (index < width * height) {
            cells = cells + [fill]
            index += 1
        }
        return {width: width, height: height, cells: cells}
    }

    export fun gridWidth(grid: Map): Int {
        return grid.width
    }

    export fun gridHeight(grid: Map): Int {
        return grid.height
    }

    export fun gridInBounds(grid: Map, x: Int, y: Int): Bool {
        return x >= 0 && y >= 0 && x < grid.width && y < grid.height
    }

    // Cell at (x, y), or fallback outside the grid: no throws for
    // the common "what is next to the player" query.
    export fun gridGet(grid: Map, x: Int, y: Int, fallback: Any): Any {
        if (!gridInBounds(grid, x, y)) { return fallback }
        return grid.cells[y * grid.width + x]
    }

    // Fresh grid with one cell replaced; out-of-bounds is a
    // programmer error and throws a typed map.
    export fun gridSet(grid: Map, x: Int, y: Int, value: Any): Map {
        if (!gridInBounds(grid, x, y)) {
            throw {
                kind: "Range",
                message: "gridSet outside " + str(grid.width) + "x" +
                    str(grid.height) + " at " + str(x) + "," + str(y)
            }
        }
        var cells = []
        var index = 0
        val target = y * grid.width + x
        while (index < len(grid.cells)) {
            if (index == target) {
                cells = cells + [value]
            } else {
                cells = cells + [grid.cells[index]]
            }
            index += 1
        }
        return {width: grid.width, height: grid.height, cells: cells}
    }

    // In-bounds orthogonal neighbours of (x, y) as [x, y] lists,
    // in north/east/south/west order.
    export fun neighbors4(grid: Map, x: Int, y: Int): List {
        var out = []
        val candidates = [[x, y - 1], [x + 1, y], [x, y + 1], [x - 1, y]]
        for (cell in candidates) {
            if (gridInBounds(grid, cell[0], cell[1])) {
                out = out + [cell]
            }
        }
        return out
    }

    // In-bounds neighbours including diagonals, clockwise from north.
    export fun neighbors8(grid: Map, x: Int, y: Int): List {
        var out = []
        var dy = -1
        while (dy <= 1) {
            var dx = -1
            while (dx <= 1) {
                if (dx != 0 || dy != 0) {
                    if (gridInBounds(grid, x + dx, y + dy)) {
                        out = out + [[x + dx, y + dy]]
                    }
                }
                dx += 1
            }
            dy += 1
        }
        return out
    }

    // Maps every cell with (value, x, y) into a fresh grid.
    export fun gridMap(grid: Map, transform: (Any, Int, Int) -> Any): Map {
        var cells = []
        var y = 0
        while (y < grid.height) {
            var x = 0
            while (x < grid.width) {
                cells =
                    cells + [transform(grid.cells[y * grid.width + x], x, y)]
                x += 1
            }
            y += 1
        }
        return {width: grid.width, height: grid.height, cells: cells}
    }

    // How many cells satisfy the predicate.
    export fun gridCountWhere(grid: Map, predicate: (Any) -> Bool): Int {
        var count = 0
        for (cell in grid.cells) {
            if (predicate(cell)) { count += 1 }
        }
        return count
    }

    // Every [x, y] whose cell equals value, row-major order.
    export fun gridFindAll(grid: Map, value: Any): List {
        var out = []
        var y = 0
        while (y < grid.height) {
            var x = 0
            while (x < grid.width) {
                if (grid.cells[y * grid.width + x] == value) {
                    out = out + [[x, y]]
                }
                x += 1
            }
            y += 1
        }
        return out
    }

    // Connected region of cells equal to the start cell's value,
    // 4-connected, as [x, y] lists in discovery order.
    export fun floodFill(grid: Map, startX: Int, startY: Int): List {
        if (!gridInBounds(grid, startX, startY)) { return [] }
        val target = grid.cells[startY * grid.width + startX]
        var visited = {}
        var region = []
        var stack = [[startX, startY]]
        while (len(stack) > 0) {
            val cell = stack[len(stack) - 1]
            stack = slice(stack, 0, len(stack) - 1)
            val key = str(cell[0]) + "," + str(cell[1])
            if (!hasKey(visited, key)) {
                visited[key] = true
                if (grid.cells[cell[1] * grid.width + cell[0]] == target) {
                    region = region + [cell]
                    for (next in neighbors4(grid, cell[0], cell[1])) {
                        stack = stack + [next]
                    }
                }
            }
        }
        return region
    }

    // Shortest 4-connected path from start to goal as [x, y] lists
    // including both ends, or [] when unreachable. passable decides
    // which cell values can be entered; the goal cell is always
    // enterable so "path to the door" works when doors block.
    export fun bfsPath(
        grid: Map,
        startX: Int,
        startY: Int,
        goalX: Int,
        goalY: Int,
        passable: (Any) -> Bool
    ): List {
        if (!gridInBounds(grid, startX, startY)) { return [] }
        if (!gridInBounds(grid, goalX, goalY)) { return [] }
        val startKey = str(startX) + "," + str(startY)
        val goalKey = str(goalX) + "," + str(goalY)
        var parents = {}
        parents[startKey] = ""
        var queue = [[startX, startY]]
        var head = 0
        while (head < len(queue)) {
            val cell = queue[head]
            head += 1
            val key = str(cell[0]) + "," + str(cell[1])
            if (key == goalKey) {
                var path = []
                var cursor = key
                while (cursor != "") {
                    val parts = split(cursor, ",")
                    path = [[int(parts[0]), int(parts[1])]] + path
                    cursor = parents[cursor]
                }
                return path
            }
            for (next in neighbors4(grid, cell[0], cell[1])) {
                val nextKey = str(next[0]) + "," + str(next[1])
                if (!hasKey(parents, nextKey)) {
                    val value = grid.cells[next[1] * grid.width + next[0]]
                    if (nextKey == goalKey || passable(value)) {
                        parents[nextKey] = key
                        queue = queue + [next]
                    }
                }
            }
        }
        return []
    }

    // Rows of the grid as lists, top row first: for rendering and
    // for tests that print a board.
    export fun gridRows(grid: Map): List {
        var rows = []
        var y = 0
        while (y < grid.height) {
            var row = []
            var x = 0
            while (x < grid.width) {
                row = row + [grid.cells[y * grid.width + x]]
                x += 1
            }
            rows = rows + [row]
            y += 1
        }
        return rows
    }
    """.trimIndent()

/**
 * `std/easing`: animation curves over normalized time. Every curve
 * clamps its input to [0, 1] first, so callers can feed raw
 * `elapsed / duration` without guarding the ends. Curves are pure
 * Float -> Float, so they compose with tweens, camera moves and UI
 * transitions in Rotlang game logic.
 */
internal val EASING_SOURCE: String =
    """
    // std/easing - animation curves over normalized time [0, 1].
    // Inputs are clamped, so elapsed/duration can be fed directly.

    fun clamped01(t: Float): Float {
        return clamp(t, 0.0, 1.0)
    }

    export fun linear(t: Float): Float {
        return clamped01(t)
    }

    export fun easeInQuad(t: Float): Float {
        val x = clamped01(t)
        return x * x
    }

    export fun easeOutQuad(t: Float): Float {
        val x = clamped01(t)
        return 1.0 - (1.0 - x) * (1.0 - x)
    }

    export fun easeInOutQuad(t: Float): Float {
        val x = clamped01(t)
        if (x < 0.5) {
            return 2.0 * x * x
        }
        val u = -2.0 * x + 2.0
        return 1.0 - u * u / 2.0
    }

    export fun easeInCubic(t: Float): Float {
        val x = clamped01(t)
        return x * x * x
    }

    export fun easeOutCubic(t: Float): Float {
        val x = clamped01(t)
        val u = 1.0 - x
        return 1.0 - u * u * u
    }

    export fun easeInOutCubic(t: Float): Float {
        val x = clamped01(t)
        if (x < 0.5) {
            return 4.0 * x * x * x
        }
        val u = -2.0 * x + 2.0
        return 1.0 - u * u * u / 2.0
    }

    export fun easeOutQuart(t: Float): Float {
        val x = clamped01(t)
        val u = 1.0 - x
        return 1.0 - u * u * u * u
    }

    // Overshoots past 1 near the end, then settles: UI pop-in.
    export fun easeOutBack(t: Float): Float {
        val x = clamped01(t)
        val c1 = 1.70158
        val c3 = c1 + 1.0
        val u = x - 1.0
        return 1.0 + c3 * u * u * u + c1 * u * u
    }

    export fun easeInBack(t: Float): Float {
        val x = clamped01(t)
        val c1 = 1.70158
        val c3 = c1 + 1.0
        return c3 * x * x * x - c1 * x * x
    }

    // Bouncing ball landing: piecewise parabolas (standard constants).
    export fun easeOutBounce(t: Float): Float {
        val x = clamped01(t)
        val n1 = 7.5625
        val d1 = 2.75
        if (x < 1.0 / d1) {
            return n1 * x * x
        }
        if (x < 2.0 / d1) {
            val u = x - 1.5 / d1
            return n1 * u * u + 0.75
        }
        if (x < 2.5 / d1) {
            val u = x - 2.25 / d1
            return n1 * u * u + 0.9375
        }
        val u = x - 2.625 / d1
        return n1 * u * u + 0.984375
    }

    export fun smoothstep(t: Float): Float {
        val x = clamped01(t)
        return x * x * (3.0 - 2.0 * x)
    }

    export fun smootherstep(t: Float): Float {
        val x = clamped01(t)
        return x * x * x * (x * (x * 6.0 - 15.0) + 10.0)
    }

    // Triangle wave over [0, 1]: 0 -> 1 -> 0, for pulsing effects.
    export fun pingPong(t: Float): Float {
        val x = clamped01(t)
        if (x < 0.5) {
            return x * 2.0
        }
        return (1.0 - x) * 2.0
    }

    // 0 before the edge, 1 at/after it.
    export fun step(edge: Float, t: Float): Float {
        if (t < edge) {
            return 0.0
        }
        return 1.0
    }

    // Smooth pulse that rises then falls inside [0, 1].
    export fun pulse(t: Float): Float {
        return smoothstep(pingPong(t))
    }

    // Applies a curve to a value range: start + (end - start) * curve(t).
    export fun tweenValue(start: Float, end: Float, t: Float, curve: (Float) -> Float): Float {
        return start + (end - start) * curve(clamped01(t))
    }
    """.trimIndent()

/**
 * `std/vec`: 2D vectors as immutable `{x, y}` maps, the shape game
 * logic passes around before handing positions to the engine host
 * API. All operations return fresh vectors; the zero vector is the
 * identity for normalize/reflect so steering code never divides by
 * zero.
 */
internal val VEC_SOURCE: String =
    """
    // std/vec - immutable 2D vectors as {x, y} maps.

    export fun vec2(x: Float, y: Float): Map {
        return {x: x, y: y}
    }

    export fun vecZero(): Map {
        return {x: 0.0, y: 0.0}
    }

    export fun vecAdd(a: Map, b: Map): Map {
        return {x: a.x + b.x, y: a.y + b.y}
    }

    export fun vecSub(a: Map, b: Map): Map {
        return {x: a.x - b.x, y: a.y - b.y}
    }

    export fun vecScale(a: Map, factor: Float): Map {
        return {x: a.x * factor, y: a.y * factor}
    }

    export fun vecNegate(a: Map): Map {
        return {x: -a.x, y: -a.y}
    }

    export fun vecDot(a: Map, b: Map): Float {
        return a.x * b.x + a.y * b.y
    }

    // Z of the 3D cross product: positive when b is left of a.
    export fun vecCross(a: Map, b: Map): Float {
        return a.x * b.y - a.y * b.x
    }

    export fun vecLengthSquared(a: Map): Float {
        return a.x * a.x + a.y * a.y
    }

    export fun vecLength(a: Map): Float {
        return sqrt(vecLengthSquared(a))
    }

    export fun vecDistance(a: Map, b: Map): Float {
        return vecLength(vecSub(a, b))
    }

    export fun vecDistanceSquared(a: Map, b: Map): Float {
        return vecLengthSquared(vecSub(a, b))
    }

    // Unit vector in the same direction; zero stays zero.
    export fun vecNormalize(a: Map): Map {
        val length = vecLength(a)
        if (length == 0.0) {
            return vecZero()
        }
        return vecScale(a, 1.0 / length)
    }

    export fun vecIsZero(a: Map): Bool {
        return a.x == 0.0 && a.y == 0.0
    }

    export fun vecLerp(a: Map, b: Map, t: Float): Map {
        val clamped = clamp(t, 0.0, 1.0)
        return {x: lerp(a.x, b.x, clamped), y: lerp(a.y, b.y, clamped)}
    }

    // Moves a toward b by at most maxDistance (never overshoots).
    export fun vecMoveToward(a: Map, b: Map, maxDistance: Float): Map {
        val delta = vecSub(b, a)
        val distance = vecLength(delta)
        if (distance == 0.0 || distance <= maxDistance) {
            return b
        }
        return vecAdd(a, vecScale(delta, maxDistance / distance))
    }

    export fun vecClampLength(a: Map, maxLength: Float): Map {
        val length = vecLength(a)
        if (length == 0.0 || length <= maxLength) {
            return a
        }
        return vecScale(a, maxLength / length)
    }

    // Perpendicular, 90 degrees counter-clockwise.
    export fun vecPerp(a: Map): Map {
        return {x: -a.y, y: a.x}
    }

    export fun vecRotate(a: Map, radians: Float): Map {
        val c = cos(radians)
        val s = sin(radians)
        return {x: a.x * c - a.y * s, y: a.x * s + a.y * c}
    }

    export fun vecAngle(a: Map): Float {
        return atan2(a.y, a.x)
    }

    export fun vecFromAngle(radians: Float, length: Float): Map {
        return {x: cos(radians) * length, y: sin(radians) * length}
    }

    // Reflects a off a surface with the given normal (normalized here).
    export fun vecReflect(a: Map, normal: Map): Map {
        val n = vecNormalize(normal)
        if (vecIsZero(n)) {
            return a
        }
        return vecSub(a, vecScale(n, 2.0 * vecDot(a, n)))
    }

    // Component of a along b; zero when b is zero.
    export fun vecProject(a: Map, b: Map): Map {
        val denom = vecLengthSquared(b)
        if (denom == 0.0) {
            return vecZero()
        }
        return vecScale(b, vecDot(a, b) / denom)
    }

    export fun vecEquals(a: Map, b: Map, epsilon: Float): Bool {
        return abs(a.x - b.x) <= epsilon && abs(a.y - b.y) <= epsilon
    }
    """.trimIndent()

/**
 * `std/random`: deterministic seeded randomness. Ma3d guarantees
 * determinism and first-class replays, so game logic never calls a
 * hidden entropy source: a generator is an explicit `{state}` map
 * threaded through calls, every draw returns `{value, rng}` with the
 * next generator, and the same seed replays the same sequence on
 * VM and AOT. Xorshift32 with explicit masking (Int overflow is an error).
 */
internal val RANDOM_SOURCE: String =
    """
    // std/random - deterministic seeded RNG (replay-safe).
    // A generator is {state: Int} in [0, 2^32); draws return
    // {value, rng}. Xorshift32 with explicit masking: Rotlang Int
    // overflow is a typed error, never a silent wrap, so the
    // generator stays inside 32 bits by construction.

    export fun rng(seed: Int): Map {
        var state = seed & 4294967295
        if (state == 0) {
            state = 2463534242
        }
        return {state: state}
    }

    fun nextState(state: Int): Int {
        var x = state & 4294967295
        x = (x ^ ((x << 13) & 4294967295)) & 4294967295
        x = x ^ (x >> 17)
        x = (x ^ ((x << 5) & 4294967295)) & 4294967295
        return x
    }

    // Raw 32-bit draw in [0, 2^32).
    export fun nextInt32(generator: Map): Map {
        val state = nextState(generator.state)
        return {value: state, rng: {state: state}}
    }

    // Uniform Int in [0, bound). Bound must be positive; a
    // non-positive bound is a programmer error (typed throw).
    export fun nextInt(generator: Map, bound: Int): Map {
        if (bound <= 0) {
            throw {kind: "random.bound", message: "nextInt bound must be positive"}
        }
        val draw = nextInt32(generator)
        return {value: draw.value % bound, rng: draw.rng}
    }

    // Uniform Int in [low, high] inclusive.
    export fun nextIntIn(generator: Map, low: Int, high: Int): Map {
        if (high < low) {
            throw {kind: "random.range", message: "nextIntIn high must be >= low"}
        }
        val draw = nextInt(generator, high - low + 1)
        return {value: low + draw.value, rng: draw.rng}
    }

    // Uniform Float in [0.0, 1.0).
    export fun nextFloat(generator: Map): Map {
        val draw = nextInt32(generator)
        return {value: float(draw.value) / 4294967296.0, rng: draw.rng}
    }

    // Uniform Float in [low, high).
    export fun nextFloatIn(generator: Map, low: Float, high: Float): Map {
        val draw = nextFloat(generator)
        return {value: low + draw.value * (high - low), rng: draw.rng}
    }

    export fun nextBool(generator: Map): Map {
        val draw = nextInt(generator, 2)
        return {value: draw.value == 1, rng: draw.rng}
    }

    // True with the given probability in [0, 1].
    export fun chance(generator: Map, probability: Float): Map {
        val draw = nextFloat(generator)
        return {value: draw.value < clamp(probability, 0.0, 1.0), rng: draw.rng}
    }

    // Picks one element; empty list is a typed error result.
    export fun pick(generator: Map, items: List): Map {
        if (isEmpty(items)) {
            return {ok: false, value: null, error: {kind: "random.empty", message: "pick from empty list"}, rng: generator}
        }
        val draw = nextInt(generator, len(items))
        return {ok: true, value: items[draw.value], error: null, rng: draw.rng}
    }

    fun setAt(items: List, index: Int, value: Any): List {
        var result = []
        var i = 0
        while (i < len(items)) {
            if (i == index) {
                result = result + [value]
            } else {
                result = result + [items[i]]
            }
            i += 1
        }
        return result
    }

    // Fisher-Yates shuffle; returns {value: shuffled, rng}.
    export fun shuffle(generator: Map, items: List): Map {
        var result = items
        var current = generator
        var i = len(result) - 1
        while (i > 0) {
            val draw = nextInt(current, i + 1)
            current = draw.rng
            val j = draw.value
            val tmp = result[i]
            result = setAt(result, i, result[j])
            result = setAt(result, j, tmp)
            i -= 1
        }
        return {value: result, rng: current}
    }

    // Weighted pick: weights are positive Ints parallel to items.
    // Returns a result map; invalid weights are typed errors.
    export fun weightedPick(generator: Map, items: List, weights: List): Map {
        if (isEmpty(items) || len(items) != len(weights)) {
            return {ok: false, value: null, error: {kind: "random.weights", message: "items and weights must align"}, rng: generator}
        }
        var total = 0
        for (weight in weights) {
            if (weight <= 0) {
                return {ok: false, value: null, error: {kind: "random.weights", message: "weights must be positive"}, rng: generator}
            }
            total += weight
        }
        val draw = nextInt(generator, total)
        var remaining = draw.value
        var i = 0
        while (i < len(items)) {
            if (remaining < weights[i]) {
                return {ok: true, value: items[i], error: null, rng: draw.rng}
            }
            remaining -= weights[i]
            i += 1
        }
        return {ok: true, value: items[len(items) - 1], error: null, rng: draw.rng}
    }

    // Splits one generator into two independent streams (loot vs AI).
    export fun splitRng(generator: Map): Map {
        val first = nextInt32(generator)
        val second = nextInt32(first.rng)
        return {left: rng(first.value), right: rng(second.value), rng: second.rng}
    }
    """.trimIndent()

/**
 * `std/color`: RGBA colors as immutable `{r, g, b, a}` maps with
 * Float channels in [0, 1], plus hex parsing/formatting as typed
 * results and HSL conversion for palette work in Rotlang.
 */
internal val COLOR_SOURCE: String =
    """
    // std/color - RGBA {r, g, b, a} Float channels in [0, 1].

    export fun rgba(r: Float, g: Float, b: Float, a: Float): Map {
        return {r: clamp(r, 0.0, 1.0), g: clamp(g, 0.0, 1.0), b: clamp(b, 0.0, 1.0), a: clamp(a, 0.0, 1.0)}
    }

    export fun rgb(r: Float, g: Float, b: Float): Map {
        return rgba(r, g, b, 1.0)
    }

    export fun colorBlack(): Map { return rgb(0.0, 0.0, 0.0) }
    export fun colorWhite(): Map { return rgb(1.0, 1.0, 1.0) }
    export fun colorTransparent(): Map { return rgba(0.0, 0.0, 0.0, 0.0) }

    export fun withAlpha(color: Map, alpha: Float): Map {
        return rgba(color.r, color.g, color.b, alpha)
    }

    export fun colorLerp(a: Map, b: Map, t: Float): Map {
        val clamped = clamp(t, 0.0, 1.0)
        return rgba(
            lerp(a.r, b.r, clamped),
            lerp(a.g, b.g, clamped),
            lerp(a.b, b.b, clamped),
            lerp(a.a, b.a, clamped)
        )
    }

    // Multiplies RGB toward black (factor < 1) or white (> 1).
    export fun colorScale(color: Map, factor: Float): Map {
        return rgba(color.r * factor, color.g * factor, color.b * factor, color.a)
    }

    export fun colorMix(a: Map, b: Map): Map {
        return colorLerp(a, b, 0.5)
    }

    // Alpha-composites foreground over background (source-over).
    export fun colorOver(foreground: Map, background: Map): Map {
        val alpha = foreground.a + background.a * (1.0 - foreground.a)
        if (alpha == 0.0) {
            return colorTransparent()
        }
        val bgWeight = background.a * (1.0 - foreground.a) / alpha
        val fgWeight = foreground.a / alpha
        return rgba(
            foreground.r * fgWeight + background.r * bgWeight,
            foreground.g * fgWeight + background.g * bgWeight,
            foreground.b * fgWeight + background.b * bgWeight,
            alpha
        )
    }

    // Perceived luminance (Rec. 709), for readable text choices.
    export fun luminance(color: Map): Float {
        return 0.2126 * color.r + 0.7152 * color.g + 0.0722 * color.b
    }

    export fun isDark(color: Map): Bool {
        return luminance(color) < 0.5
    }

    fun hexDigit(value: Int): String {
        val digits = "0123456789abcdef"
        return substring(digits, value, value + 1)
    }

    fun channelHex(channel: Float): String {
        val scaled = int(round(clamp(channel, 0.0, 1.0) * 255.0))
        return hexDigit(scaled / 16) + hexDigit(scaled % 16)
    }

    // "#rrggbb" (alpha dropped) - the D2-friendly text form.
    export fun toHex(color: Map): String {
        return "#" + channelHex(color.r) + channelHex(color.g) + channelHex(color.b)
    }

    export fun toHexAlpha(color: Map): String {
        return toHex(color) + channelHex(color.a)
    }

    fun hexValue(text: String, index: Int): Int {
        val ch = substring(text, index, index + 1)
        val lower = lower(ch)
        val digits = "0123456789abcdef"
        return indexOf(digits, lower)
    }

    fun parseChannel(text: String, index: Int): Int {
        val high = hexValue(text, index)
        val low = hexValue(text, index + 1)
        if (high < 0 || low < 0) {
            return -1
        }
        return high * 16 + low
    }

    // Parses "#rgb", "#rrggbb" or "#rrggbbaa" as a typed result.
    export fun parseHex(text: String): Map {
        val trimmed = trim(text)
        if (!startsWith(trimmed, "#")) {
            return {ok: false, value: null, error: {kind: "color.hex", message: "hex color must start with #"}}
        }
        val body = substring(trimmed, 1, len(trimmed))
        if (len(body) == 3) {
            val r = hexValue(body, 0)
            val g = hexValue(body, 1)
            val b = hexValue(body, 2)
            if (r < 0 || g < 0 || b < 0) {
                return {ok: false, value: null, error: {kind: "color.hex", message: "invalid hex digit"}}
            }
            return {ok: true, value: rgb(float(r * 17) / 255.0, float(g * 17) / 255.0, float(b * 17) / 255.0), error: null}
        }
        if (len(body) == 6 || len(body) == 8) {
            val r = parseChannel(body, 0)
            val g = parseChannel(body, 2)
            val b = parseChannel(body, 4)
            var a = 255
            if (len(body) == 8) {
                a = parseChannel(body, 6)
            }
            if (r < 0 || g < 0 || b < 0 || a < 0) {
                return {ok: false, value: null, error: {kind: "color.hex", message: "invalid hex digit"}}
            }
            return {ok: true, value: rgba(float(r) / 255.0, float(g) / 255.0, float(b) / 255.0, float(a) / 255.0), error: null}
        }
        return {ok: false, value: null, error: {kind: "color.hex", message: "expected #rgb, #rrggbb or #rrggbbaa"}}
    }

    // HSL (hue degrees [0,360), saturation/lightness [0,1]) to RGB.
    export fun hsl(hue: Float, saturation: Float, lightness: Float): Map {
        val h = ((hue % 360.0) + 360.0) % 360.0
        val s = clamp(saturation, 0.0, 1.0)
        val l = clamp(lightness, 0.0, 1.0)
        val chroma = (1.0 - abs(2.0 * l - 1.0)) * s
        val x = chroma * (1.0 - abs(((h / 60.0) % 2.0) - 1.0))
        val m = l - chroma / 2.0
        var r = 0.0
        var g = 0.0
        var b = 0.0
        if (h < 60.0) { r = chroma; g = x }
        else if (h < 120.0) { r = x; g = chroma }
        else if (h < 180.0) { g = chroma; b = x }
        else if (h < 240.0) { g = x; b = chroma }
        else if (h < 300.0) { r = x; b = chroma }
        else { r = chroma; b = x }
        return rgb(r + m, g + m, b + m)
    }

    // Rotates hue by degrees, keeping saturation/lightness via HSL
    // round-trip approximation through channel max/min.
    export fun colorEquals(a: Map, b: Map, epsilon: Float): Bool {
        return abs(a.r - b.r) <= epsilon && abs(a.g - b.g) <= epsilon &&
            abs(a.b - b.b) <= epsilon && abs(a.a - b.a) <= epsilon
    }
    """.trimIndent()

/**
 * `std/fsm`: immutable finite state machines for enemy AI, menus and
 * game flow, written in Rotlang. A machine is
 * `{state, initial, transitions, history}`; sending an event with no
 * transition from the current state is a typed error result, never
 * an exception, and history makes replays/debugging trivial.
 */
internal val FSM_SOURCE: String =
    """
    // std/fsm - immutable finite state machines.
    // Machine: {state, initial, transitions, history}.

    export fun fsm(initial: String): Map {
        return {state: initial, initial: initial, transitions: {}, history: [initial]}
    }

    fun transitionKey(fromState: String, event: String): String {
        return fromState + ":" + event
    }

    // Declares fromState --event--> toState. Later declarations for
    // the same (fromState, event) replace earlier ones.
    export fun fsmOn(machine: Map, fromState: String, event: String, toState: String): Map {
        return {
            state: machine.state,
            initial: machine.initial,
            transitions: mapPut(machine.transitions, transitionKey(fromState, event), toState),
            history: machine.history
        }
    }

    export fun fsmState(machine: Map): String {
        return machine.state
    }

    export fun fsmCan(machine: Map, event: String): Bool {
        return hasKey(machine.transitions, transitionKey(machine.state, event))
    }

    // Events accepted from the current state, sorted.
    export fun fsmEvents(machine: Map): List {
        var events = []
        val prefix = machine.state + ":"
        for (key in keys(machine.transitions)) {
            if (startsWith(key, prefix)) {
                events = events + [substring(key, len(prefix), len(key))]
            }
        }
        return sort(events)
    }

    // All states mentioned by transitions plus initial/current.
    export fun fsmStates(machine: Map): List {
        var states = [machine.initial, machine.state]
        for (key in keys(machine.transitions)) {
            val parts = split(key, ":")
            if (!contains(states, parts[0])) {
                states = states + [parts[0]]
            }
            val target = machine.transitions[key]
            if (!contains(states, target)) {
                states = states + [target]
            }
        }
        return sort(states)
    }

    // Sends an event: ok with the next machine, or a typed error
    // naming the state and event that had no transition.
    export fun fsmSend(machine: Map, event: String): Map {
        val key = transitionKey(machine.state, event)
        if (!hasKey(machine.transitions, key)) {
            return {
                ok: false,
                value: null,
                error: {
                    kind: "fsm.no_transition",
                    message: "no transition from '" + machine.state + "' on '" + event + "'",
                    state: machine.state,
                    event: event
                }
            }
        }
        val next = machine.transitions[key]
        return {
            ok: true,
            value: {
                state: next,
                initial: machine.initial,
                transitions: machine.transitions,
                history: machine.history + [next]
            },
            error: null
        }
    }

    // Sends a sequence, stopping at the first missing transition.
    export fun fsmSendAll(machine: Map, events: List): Map {
        var current = machine
        for (event in events) {
            val step = fsmSend(current, event)
            if (!step.ok) {
                return step
            }
            current = step.value
        }
        return {ok: true, value: current, error: null}
    }

    export fun fsmHistory(machine: Map): List {
        return machine.history
    }

    // Back to the initial state, history restarted.
    export fun fsmReset(machine: Map): Map {
        return {
            state: machine.initial,
            initial: machine.initial,
            transitions: machine.transitions,
            history: [machine.initial]
        }
    }

    export fun fsmIs(machine: Map, state: String): Bool {
        return machine.state == state
    }
    """.trimIndent()

/**
 * `std/timer`: tick-based cooldowns and countdown timers as
 * immutable values. Time is explicit (the game passes elapsed ticks
 * or seconds), so logic stays deterministic and replayable; nothing
 * reads a wall clock.
 */
internal val TIMER_SOURCE: String =
    """
    // std/timer - explicit-time cooldowns and countdowns.

    // A cooldown of `duration` ticks, ready immediately.
    export fun cooldown(duration: Int): Map {
        return {duration: max(duration, 0), remaining: 0}
    }

    export fun cooldownReady(timer: Map): Bool {
        return timer.remaining <= 0
    }

    // Starts (or restarts) the cooldown.
    export fun cooldownStart(timer: Map): Map {
        return {duration: timer.duration, remaining: timer.duration}
    }

    // Advances time; returns {timer, justReady} so the caller can
    // fire exactly once when the cooldown completes.
    export fun cooldownTick(timer: Map, ticks: Int): Map {
        val wasReady = cooldownReady(timer)
        val remaining = max(timer.remaining - max(ticks, 0), 0)
        return {
            timer: {duration: timer.duration, remaining: remaining},
            justReady: !wasReady && remaining == 0
        }
    }

    // Fraction elapsed in [0, 1] for radial UI; ready reads 1.
    export fun cooldownProgress(timer: Map): Float {
        if (timer.duration <= 0) {
            return 1.0
        }
        return clamp(1.0 - float(timer.remaining) / float(timer.duration), 0.0, 1.0)
    }

    // Tries to use an ability: ok with the restarted cooldown, or a
    // typed error carrying the ticks left.
    export fun cooldownUse(timer: Map): Map {
        if (!cooldownReady(timer)) {
            return {
                ok: false,
                value: null,
                error: {
                    kind: "timer.cooldown",
                    message: "ability is cooling down",
                    remaining: timer.remaining
                }
            }
        }
        return {ok: true, value: cooldownStart(timer), error: null}
    }

    // A countdown in seconds (Float), for buffs and fuses.
    export fun countdown(seconds: Float): Map {
        return {total: max(seconds, 0.0), remaining: max(seconds, 0.0)}
    }

    export fun countdownDone(timer: Map): Bool {
        return timer.remaining <= 0.0
    }

    export fun countdownTick(timer: Map, deltaSeconds: Float): Map {
        val wasDone = countdownDone(timer)
        val remaining = max(timer.remaining - max(deltaSeconds, 0.0), 0.0)
        return {
            timer: {total: timer.total, remaining: remaining},
            justDone: !wasDone && remaining == 0.0
        }
    }

    export fun countdownProgress(timer: Map): Float {
        if (timer.total <= 0.0) {
            return 1.0
        }
        return clamp(1.0 - timer.remaining / timer.total, 0.0, 1.0)
    }

    // A repeating interval: tick returns how many whole periods
    // elapsed (catch-up included) plus the carried remainder.
    export fun interval(periodTicks: Int): Map {
        return {period: max(periodTicks, 1), elapsed: 0}
    }

    export fun intervalTick(timer: Map, ticks: Int): Map {
        val elapsed = timer.elapsed + max(ticks, 0)
        return {
            timer: {period: timer.period, elapsed: elapsed % timer.period},
            firings: elapsed / timer.period
        }
    }
    """.trimIndent()

/**
 * `std/inventory`: slot inventories as immutable values for game
 * logic in Rotlang. An inventory is `{capacity, maxStack, slots}`
 * where slots is a list of `{item, count}` or null. Adding/removing
 * returns typed results (`inventory.full`, `inventory.missing`)
 * instead of throwing, so loot code handles the full-bag case as
 * data.
 */
internal val INVENTORY_SOURCE: String =
    """
    // std/inventory - immutable slot inventory with typed errors.

    export fun inventory(capacity: Int, maxStack: Int): Map {
        var slots = []
        var i = 0
        while (i < max(capacity, 0)) {
            slots = slots + [null]
            i += 1
        }
        return {capacity: max(capacity, 0), maxStack: max(maxStack, 1), slots: slots}
    }

    export fun inventoryCount(inv: Map, item: String): Int {
        var total = 0
        for (slot in inv.slots) {
            if (slot != null && slot.item == item) {
                total += slot.count
            }
        }
        return total
    }

    export fun inventoryHas(inv: Map, item: String, count: Int): Bool {
        return inventoryCount(inv, item) >= count
    }

    export fun inventoryFreeSlots(inv: Map): Int {
        var free = 0
        for (slot in inv.slots) {
            if (slot == null) {
                free += 1
            }
        }
        return free
    }

    export fun inventoryUsedSlots(inv: Map): Int {
        return inv.capacity - inventoryFreeSlots(inv)
    }

    fun setSlot(slots: List, index: Int, slot: Any): List {
        var result = []
        var i = 0
        while (i < len(slots)) {
            if (i == index) {
                result = result + [slot]
            } else {
                result = result + [slots[i]]
            }
            i += 1
        }
        return result
    }

    // Adds count of item, stacking onto existing slots first.
    // Ok value is the new inventory; error carries how many fit.
    export fun inventoryAdd(inv: Map, item: String, count: Int): Map {
        if (count <= 0) {
            return {ok: true, value: inv, error: null}
        }
        var slots = inv.slots
        var remaining = count
        var i = 0
        while (i < len(slots) && remaining > 0) {
            val slot = slots[i]
            if (slot != null && slot.item == item && slot.count < inv.maxStack) {
                val moved = min(inv.maxStack - slot.count, remaining)
                slots = setSlot(slots, i, {item: item, count: slot.count + moved})
                remaining -= moved
            }
            i += 1
        }
        i = 0
        while (i < len(slots) && remaining > 0) {
            if (slots[i] == null) {
                val moved = min(inv.maxStack, remaining)
                slots = setSlot(slots, i, {item: item, count: moved})
                remaining -= moved
            }
            i += 1
        }
        if (remaining > 0) {
            return {
                ok: false,
                value: null,
                error: {
                    kind: "inventory.full",
                    message: "inventory cannot hold " + str(count) + " x " + item,
                    item: item,
                    requested: count,
                    fits: count - remaining
                }
            }
        }
        return {
            ok: true,
            value: {capacity: inv.capacity, maxStack: inv.maxStack, slots: slots},
            error: null
        }
    }

    // Removes count of item across stacks; missing is a typed error.
    export fun inventoryRemove(inv: Map, item: String, count: Int): Map {
        if (count <= 0) {
            return {ok: true, value: inv, error: null}
        }
        val available = inventoryCount(inv, item)
        if (available < count) {
            return {
                ok: false,
                value: null,
                error: {
                    kind: "inventory.missing",
                    message: "need " + str(count) + " x " + item,
                    item: item,
                    requested: count,
                    available: available
                }
            }
        }
        var slots = inv.slots
        var remaining = count
        var i = 0
        while (i < len(slots) && remaining > 0) {
            val slot = slots[i]
            if (slot != null && slot.item == item) {
                if (slot.count <= remaining) {
                    remaining -= slot.count
                    slots = setSlot(slots, i, null)
                } else {
                    slots = setSlot(slots, i, {item: item, count: slot.count - remaining})
                    remaining = 0
                }
            }
            i += 1
        }
        return {
            ok: true,
            value: {capacity: inv.capacity, maxStack: inv.maxStack, slots: slots},
            error: null
        }
    }

    // Distinct items present, sorted, for UI lists.
    export fun inventoryItems(inv: Map): List {
        var items = []
        for (slot in inv.slots) {
            if (slot != null && !contains(items, slot.item)) {
                items = items + [slot.item]
            }
        }
        return sort(items)
    }

    // Total units across all slots.
    export fun inventoryTotal(inv: Map): Int {
        var total = 0
        for (slot in inv.slots) {
            if (slot != null) {
                total += slot.count
            }
        }
        return total
    }
    """.trimIndent()
