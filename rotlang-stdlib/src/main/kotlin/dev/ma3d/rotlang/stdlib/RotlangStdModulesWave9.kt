package dev.ma3d.rotlang.stdlib

/*
 * Wave 9 source-level std modules: std/hex, std/quest, std/dialogue,
 * std/save and std/turn, written in Rotlang itself like the earlier
 * modules. One path: the same code runs on the VM in development and
 * AOT-compiles for export, so quest rules, dialogue flow, save
 * migration and turn order are game logic in Rotlang, never host
 * callbacks. State is immutable data; every update returns a fresh
 * value, and expected failures are typed result maps with stable
 * dotted codes a script can when over.
 */

internal val HEX_SOURCE: String =
    """
    // std/hex: axial-coordinate hex grids for tactics, board and
    // strategy games. A hex is a [q, r] pair of Ints; the third cube
    // coordinate is always -q-r. Directions run counterclockwise
    // from east: 0=E, 1=NE, 2=NW, 3=W, 4=SW, 5=SE.

    // A hex coordinate. Coordinates are plain lists so they compose
    // with std/grid cells and serialize as data.
    export fun hex(q: Int, r: Int): List {
        return [q, r]
    }

    export fun hexQ(cell: List): Int {
        return cell[0]
    }

    export fun hexR(cell: List): Int {
        return cell[1]
    }

    // The implicit third cube coordinate.
    export fun hexS(cell: List): Int {
        return -cell[0] - cell[1]
    }

    export fun hexAdd(a: List, b: List): List {
        return [a[0] + b[0], a[1] + b[1]]
    }

    export fun hexSubtract(a: List, b: List): List {
        return [a[0] - b[0], a[1] - b[1]]
    }

    export fun hexScale(cell: List, factor: Int): List {
        return [cell[0] * factor, cell[1] * factor]
    }

    export fun hexEqual(a: List, b: List): Bool {
        return a[0] == b[0] && a[1] == b[1]
    }

    // Unit step for a direction 0..5, or a typed error result.
    export fun hexDirection(direction: Int): Map {
        val steps = [[1, 0], [1, -1], [0, -1], [-1, 0], [-1, 1], [0, 1]]
        if (direction < 0 || direction > 5) {
            return {
                ok: false,
                value: null,
                error: {
                    code: "hex.bad_direction",
                    message: "direction must be 0..5, got " + str(direction)
                }
            }
        }
        return {ok: true, value: steps[direction], error: null}
    }

    // Neighbour in one direction; bad directions throw a typed map
    // because they are programmer errors, not gameplay outcomes.
    export fun hexNeighbor(cell: List, direction: Int): List {
        val step = hexDirection(direction)
        if (step.ok != true) { throw step.error }
        return hexAdd(cell, step.value)
    }

    // All six neighbours, counterclockwise from east.
    export fun hexNeighbors(cell: List): List {
        var out = []
        var direction = 0
        while (direction < 6) {
            out = out + [hexNeighbor(cell, direction)]
            direction += 1
        }
        return out
    }

    // Steps from the origin: the hex norm.
    export fun hexLength(cell: List): Int {
        val q = abs(cell[0])
        val r = abs(cell[1])
        val s = abs(hexS(cell))
        return int((q + r + s) / 2)
    }

    // Minimum steps between two hexes.
    export fun hexDistance(a: List, b: List): Int {
        return hexLength(hexSubtract(a, b))
    }

    // True when b is one step from a.
    export fun hexAdjacent(a: List, b: List): Bool {
        return hexDistance(a, b) == 1
    }

    // The ring of hexes exactly radius steps from center, starting
    // west and walking counterclockwise. Radius 0 is [center].
    export fun hexRing(center: List, radius: Int): List {
        if (radius < 0) {
            throw {code: "hex.bad_radius", message: "radius must not be negative"}
        }
        if (radius == 0) { return [center] }
        var out = []
        var cell = hexAdd(center, hexScale(hexNeighbor([0, 0], 3), radius))
        var direction = 0
        while (direction < 6) {
            var step = 0
            while (step < radius) {
                out = out + [cell]
                cell = hexNeighbor(cell, direction)
                step += 1
            }
            direction += 1
        }
        return out
    }

    // Every hex within radius steps of center, ring by ring.
    export fun hexRange(center: List, radius: Int): List {
        if (radius < 0) {
            throw {code: "hex.bad_radius", message: "radius must not be negative"}
        }
        var out = []
        var ring = 0
        while (ring <= radius) {
            for (cell in hexRing(center, ring)) {
                out = out + [cell]
            }
            ring += 1
        }
        return out
    }

    // Rounds fractional cube coordinates to the nearest hex, fixing
    // the coordinate with the largest rounding error so q+r+s = 0.
    export fun hexRound(q: Float, r: Float): List {
        val s = -q - r
        var rq = round(q)
        var rr = round(r)
        val rs = round(s)
        val dq = abs(float(rq) - q)
        val dr = abs(float(rr) - r)
        val ds = abs(float(rs) - s)
        if (dq > dr && dq > ds) {
            rq = -rr - rs
        } else if (dr > ds) {
            rr = -rq - rs
        }
        return [rq, rr]
    }

    // Straight line of hexes from a to b inclusive, for line of
    // sight and projectile paths. A tiny epsilon nudge keeps the
    // line stable when it runs exactly along an edge.
    export fun hexLine(a: List, b: List): List {
        val steps = hexDistance(a, b)
        if (steps == 0) { return [a] }
        var out = []
        var i = 0
        while (i <= steps) {
            val t = float(i) / float(steps)
            val q = float(a[0]) + (float(b[0]) - float(a[0])) * t + 0.000001
            val r = float(a[1]) + (float(b[1]) - float(a[1])) * t + 0.000002
            out = out + [hexRound(q, r)]
            i += 1
        }
        return out
    }

    // Rotates a hex 60 degrees counterclockwise around the origin.
    export fun hexRotateLeft(cell: List): List {
        return [-hexS(cell), -cell[0]]
    }

    // Rotates a hex 60 degrees clockwise around the origin.
    export fun hexRotateRight(cell: List): List {
        return [-cell[1], -hexS(cell)]
    }

    // Rotates a hex around a center hex, turns times (may be
    // negative; six turns are the identity).
    export fun hexRotateAround(cell: List, center: List, turns: Int): List {
        var relative = hexSubtract(cell, center)
        var remaining = turns % 6
        if (remaining < 0) { remaining += 6 }
        var i = 0
        while (i < remaining) {
            relative = hexRotateLeft(relative)
            i += 1
        }
        return hexAdd(center, relative)
    }

    // Pixel center of a hex for pointy-top layout; size is the
    // center-to-corner distance. Returns [x, y] Floats.
    export fun hexToPixelPointy(cell: List, size: Float): List {
        val x = size * sqrt(3.0) * (float(cell[0]) + float(cell[1]) / 2.0)
        val y = size * 1.5 * float(cell[1])
        return [x, y]
    }

    // Pixel center of a hex for flat-top layout.
    export fun hexToPixelFlat(cell: List, size: Float): List {
        val x = size * 1.5 * float(cell[0])
        val y = size * sqrt(3.0) * (float(cell[1]) + float(cell[0]) / 2.0)
        return [x, y]
    }

    // Hex under a pixel in pointy-top layout (mouse picking).
    export fun pixelToHexPointy(x: Float, y: Float, size: Float): List {
        val q = (sqrt(3.0) / 3.0 * x - y / 3.0) / size
        val r = (2.0 / 3.0 * y) / size
        return hexRound(q, r)
    }

    // Hex under a pixel in flat-top layout.
    export fun pixelToHexFlat(x: Float, y: Float, size: Float): List {
        val q = (2.0 / 3.0 * x) / size
        val r = (-x / 3.0 + sqrt(3.0) / 3.0 * y) / size
        return hexRound(q, r)
    }

    // Stable map key for a hex: "q,r".
    export fun hexKey(cell: List): String {
        return str(cell[0]) + "," + str(cell[1])
    }

    // Parses a hexKey back; malformed keys are a typed error result.
    export fun hexFromKey(key: String): Map {
        val parts = split(key, ",")
        if (len(parts) != 2) {
            return {
                ok: false,
                value: null,
                error: {code: "hex.bad_key", message: "expected q,r, got " + key}
            }
        }
        return {ok: true, value: [int(parts[0]), int(parts[1])], error: null}
    }
    """.trimIndent()

internal val QUEST_SOURCE: String =
    """
    // std/quest: quests and objectives as immutable data. A quest
    // is {id, title, status, prerequisites, objectives} where each
    // objective is {id, label, target, progress, done} and status is
    // "available", "active", "completed" or "failed". Every update
    // returns a fresh quest inside a typed result; nothing here
    // knows about entities or UI, so the same rules drive the HUD,
    // the journal and replay verification.

    import { ok, err } from "std/result"

    fun questError(code: String, message: String): Map {
        return err({code: code, message: message})
    }

    // Builds a quest from objective specs [{id, label, target}].
    // Duplicate objective ids, empty objective lists and targets
    // below 1 are typed errors, caught at authoring time.
    export fun makeQuest(
        id: String,
        title: String,
        objectives: List,
        prerequisites: List
    ): Map {
        if (id == "") {
            return questError("quest.bad_id", "quest id must not be empty")
        }
        if (len(objectives) == 0) {
            return questError("quest.no_objectives", "quest " + id + " needs an objective")
        }
        var seen = {}
        var built = []
        for (spec in objectives) {
            if (hasKey(seen, spec.id)) {
                return questError(
                    "quest.duplicate_objective",
                    "quest " + id + " repeats objective " + spec.id
                )
            }
            if (spec.target < 1) {
                return questError(
                    "quest.bad_target",
                    "objective " + spec.id + " target must be at least 1"
                )
            }
            seen[spec.id] = true
            built = built + [{
                id: spec.id,
                label: spec.label,
                target: spec.target,
                progress: 0,
                done: false
            }]
        }
        return ok({
            id: id,
            title: title,
            status: "available",
            prerequisites: prerequisites,
            objectives: built
        })
    }

    // Starts an available quest when every prerequisite id is in
    // completedIds. Starting twice or early is a typed error.
    export fun questStart(quest: Map, completedIds: List): Map {
        if (quest.status != "available") {
            return questError(
                "quest.not_available",
                "quest " + quest.id + " is " + quest.status
            )
        }
        for (needed in quest.prerequisites) {
            var found = false
            for (done in completedIds) {
                if (done == needed) { found = true }
            }
            if (!found) {
                return questError(
                    "quest.prerequisite_missing",
                    "quest " + quest.id + " needs " + needed + " first"
                )
            }
        }
        return ok({
            id: quest.id,
            title: quest.title,
            status: "active",
            prerequisites: quest.prerequisites,
            objectives: quest.objectives
        })
    }

    // Advances one objective by amount (clamped at its target);
    // completing the last objective completes the quest.
    export fun questAdvance(
        quest: Map,
        objectiveId: String,
        amount: Int
    ): Map {
        if (quest.status != "active") {
            return questError(
                "quest.not_active",
                "quest " + quest.id + " is " + quest.status
            )
        }
        if (amount <= 0) {
            return questError("quest.bad_amount", "amount must be positive")
        }
        var found = false
        var objectives = []
        for (objective in quest.objectives) {
            if (objective.id == objectiveId) {
                found = true
                val progress = min(objective.target, objective.progress + amount)
                objectives = objectives + [{
                    id: objective.id,
                    label: objective.label,
                    target: objective.target,
                    progress: progress,
                    done: progress >= objective.target
                }]
            } else {
                objectives = objectives + [objective]
            }
        }
        if (!found) {
            return questError(
                "quest.unknown_objective",
                "quest " + quest.id + " has no objective " + objectiveId
            )
        }
        var allDone = true
        for (objective in objectives) {
            if (!objective.done) { allDone = false }
        }
        return ok({
            id: quest.id,
            title: quest.title,
            status: if (allDone) { "completed" } else { "active" },
            prerequisites: quest.prerequisites,
            objectives: objectives
        })
    }

    // Marks one objective fully done regardless of progress.
    export fun questCompleteObjective(quest: Map, objectiveId: String): Map {
        for (objective in quest.objectives) {
            if (objective.id == objectiveId) {
                val remaining = objective.target - objective.progress
                if (remaining <= 0) { return ok(quest) }
                return questAdvance(quest, objectiveId, remaining)
            }
        }
        return questError(
            "quest.unknown_objective",
            "quest " + quest.id + " has no objective " + objectiveId
        )
    }

    // Fails an active or available quest (timed escort lost, etc.).
    export fun questFail(quest: Map): Map {
        if (quest.status == "completed" || quest.status == "failed") {
            return questError(
                "quest.already_finished",
                "quest " + quest.id + " is " + quest.status
            )
        }
        return ok({
            id: quest.id,
            title: quest.title,
            status: "failed",
            prerequisites: quest.prerequisites,
            objectives: quest.objectives
        })
    }

    // Overall completion fraction in [0, 1] across objectives.
    export fun questProgress(quest: Map): Float {
        var done = 0.0
        var total = 0.0
        for (objective in quest.objectives) {
            done += float(min(objective.progress, objective.target))
            total += float(objective.target)
        }
        if (total <= 0.0) { return 1.0 }
        return done / total
    }

    export fun questIsComplete(quest: Map): Bool {
        return quest.status == "completed"
    }

    // One objective by id, or null.
    export fun questObjective(quest: Map, objectiveId: String): Map? {
        for (objective in quest.objectives) {
            if (objective.id == objectiveId) { return objective }
        }
        return null
    }

    // Objectives still open, in authored order.
    export fun questRemaining(quest: Map): List {
        var out = []
        for (objective in quest.objectives) {
            if (!objective.done) { out = out + [objective] }
        }
        return out
    }

    // One-line journal summary: "Title [active] 3/5 - label".
    export fun questSummary(quest: Map): String {
        var doneCount = 0
        for (objective in quest.objectives) {
            if (objective.done) { doneCount += 1 }
        }
        var text = quest.title + " [" + quest.status + "] " +
            str(doneCount) + "/" + str(len(quest.objectives))
        val remaining = questRemaining(quest)
        if (len(remaining) > 0 && quest.status == "active") {
            text = text + " - " + remaining[0].label
        }
        return text
    }

    // -- Quest log: the set of quests a save file carries. --

    export fun makeQuestLog(): Map {
        return {quests: []}
    }

    export fun questLogAdd(log: Map, quest: Map): Map {
        for (existing in log.quests) {
            if (existing.id == quest.id) {
                return questError(
                    "quest.duplicate",
                    "quest " + quest.id + " is already in the log"
                )
            }
        }
        return ok({quests: log.quests + [quest]})
    }

    export fun questLogGet(log: Map, questId: String): Map? {
        for (quest in log.quests) {
            if (quest.id == questId) { return quest }
        }
        return null
    }

    // Replaces one quest in the log with an updated value.
    export fun questLogReplace(log: Map, quest: Map): Map {
        var found = false
        var quests = []
        for (existing in log.quests) {
            if (existing.id == quest.id) {
                found = true
                quests = quests + [quest]
            } else {
                quests = quests + [existing]
            }
        }
        if (!found) {
            return questError("quest.unknown", "no quest " + quest.id + " in the log")
        }
        return ok({quests: quests})
    }

    // Advances an objective inside the log in one step.
    export fun questLogAdvance(
        log: Map,
        questId: String,
        objectiveId: String,
        amount: Int
    ): Map {
        val quest = questLogGet(log, questId)
        if (quest == null) {
            return questError("quest.unknown", "no quest " + questId + " in the log")
        }
        val advanced = questAdvance(quest, objectiveId, amount)
        if (advanced.ok != true) { return advanced }
        return questLogReplace(log, advanced.value)
    }

    export fun questLogActive(log: Map): List {
        var out = []
        for (quest in log.quests) {
            if (quest.status == "active") { out = out + [quest] }
        }
        return out
    }

    // Ids of completed quests: the prerequisite currency.
    export fun questLogCompletedIds(log: Map): List {
        var out = []
        for (quest in log.quests) {
            if (quest.status == "completed") { out = out + [quest.id] }
        }
        return out
    }
    """.trimIndent()

internal val DIALOGUE_SOURCE: String =
    """
    // std/dialogue: branching dialogue as immutable data. A graph is
    // {start, nodes} where each node is {id, speaker, text, choices}
    // and each choice is {label, next, requiresFlag, setsFlag};
    // next "" ends the conversation, requiresFlag "" is always
    // available, setsFlag "" sets nothing. A session is
    // {node, flags, visited, ended}. Conditions are flag names, not
    // closures, so dialogue graphs serialize, localize and validate
    // at authoring time.

    import { ok, err } from "std/result"

    fun dialogueError(code: String, message: String): Map {
        return err({code: code, message: message})
    }

    // One choice spec with defaults filled in.
    export fun dialogueChoice(
        label: String,
        next: String,
        requiresFlag: String,
        setsFlag: String
    ): Map {
        return {
            label: label,
            next: next,
            requiresFlag: requiresFlag,
            setsFlag: setsFlag
        }
    }

    // Builds and validates a graph from node specs. Duplicate node
    // ids, a missing start node and choices pointing nowhere are
    // typed errors listing the offending id.
    export fun makeDialogue(start: String, nodes: List): Map {
        if (len(nodes) == 0) {
            return dialogueError("dialogue.empty", "dialogue needs at least one node")
        }
        var byId = {}
        for (node in nodes) {
            if (hasKey(byId, node.id)) {
                return dialogueError(
                    "dialogue.duplicate_node",
                    "node " + node.id + " is defined twice"
                )
            }
            byId[node.id] = node
        }
        if (!hasKey(byId, start)) {
            return dialogueError(
                "dialogue.missing_start",
                "start node " + start + " does not exist"
            )
        }
        for (node in nodes) {
            for (choice in node.choices) {
                if (choice.next != "" && !hasKey(byId, choice.next)) {
                    return dialogueError(
                        "dialogue.missing_node",
                        "choice in " + node.id + " points to missing " + choice.next
                    )
                }
            }
        }
        return ok({start: start, nodes: byId})
    }

    // Fresh session at the start node.
    export fun dialogueStart(graph: Map): Map {
        return ok({
            node: graph.start,
            flags: {},
            visited: [graph.start],
            ended: false
        })
    }

    // Node the session is showing, or null once ended.
    export fun dialogueCurrent(graph: Map, session: Map): Map? {
        if (session.ended) { return null }
        if (!hasKey(graph.nodes, session.node)) { return null }
        return graph.nodes[session.node]
    }

    export fun dialogueIsEnded(session: Map): Bool {
        return session.ended == true
    }

    export fun dialogueHasFlag(session: Map, flag: String): Bool {
        return hasKey(session.flags, flag) && session.flags[flag] == true
    }

    export fun dialogueHasVisited(session: Map, nodeId: String): Bool {
        for (visited in session.visited) {
            if (visited == nodeId) { return true }
        }
        return false
    }

    // Choices currently available, each as {index, label, next}
    // where index is the authored position dialogueChoose expects.
    // Flag-gated choices the session cannot take are hidden.
    export fun dialogueChoices(graph: Map, session: Map): List {
        val node = dialogueCurrent(graph, session)
        if (node == null) { return [] }
        var out = []
        var index = 0
        for (choice in node.choices) {
            val required = choice.requiresFlag
            if (required == "" || dialogueHasFlag(session, required)) {
                out = out + [{
                    index: index,
                    label: choice.label,
                    next: choice.next
                }]
            }
            index += 1
        }
        return out
    }

    // Takes the choice at its authored index: applies its flag,
    // moves to the next node (or ends) and records the visit.
    // Unavailable or out-of-range choices are typed errors.
    export fun dialogueChoose(
        graph: Map,
        session: Map,
        choiceIndex: Int
    ): Map {
        val node = dialogueCurrent(graph, session)
        if (node == null) {
            return dialogueError("dialogue.ended", "the conversation already ended")
        }
        if (choiceIndex < 0 || choiceIndex >= len(node.choices)) {
            return dialogueError(
                "dialogue.bad_choice",
                "choice " + str(choiceIndex) + " is out of range"
            )
        }
        val choice = node.choices[choiceIndex]
        if (choice.requiresFlag != "" &&
            !dialogueHasFlag(session, choice.requiresFlag)) {
            return dialogueError(
                "dialogue.choice_locked",
                "choice needs flag " + choice.requiresFlag
            )
        }
        var flags = session.flags
        if (choice.setsFlag != "") {
            flags = mapPut(flags, choice.setsFlag, true)
        }
        if (choice.next == "") {
            return ok({
                node: session.node,
                flags: flags,
                visited: session.visited,
                ended: true
            })
        }
        return ok({
            node: choice.next,
            flags: flags,
            visited: session.visited + [choice.next],
            ended: false
        })
    }

    // Sets or clears a flag from game logic (quest done, item held).
    export fun dialogueSetFlag(
        session: Map,
        flag: String,
        value: Bool
    ): Map {
        return {
            node: session.node,
            flags: mapPut(session.flags, flag, value),
            visited: session.visited,
            ended: session.ended
        }
    }

    // Node ids no choice can reach from the start: dead authored
    // content a validator should warn about. Sorted for stable diffs.
    export fun dialogueUnreachable(graph: Map): List {
        var reached = {}
        var stack = [graph.start]
        while (len(stack) > 0) {
            val id = stack[len(stack) - 1]
            stack = slice(stack, 0, len(stack) - 1)
            if (!hasKey(reached, id) && hasKey(graph.nodes, id)) {
                reached[id] = true
                for (choice in graph.nodes[id].choices) {
                    if (choice.next != "") {
                        stack = stack + [choice.next]
                    }
                }
            }
        }
        var out = []
        for (id in keys(graph.nodes)) {
            if (!hasKey(reached, id)) { out = out + [id] }
        }
        return sort(out)
    }
    """.trimIndent()

internal val SAVE_SOURCE: String =
    """
    // std/save: versioned save envelopes with checksums and a
    // migration chain, in Rotlang. An envelope is
    // {version, tick, payload, checksum}; the checksum is FNV-1a
    // over the canonical JSON of the payload (map keys sorted
    // recursively), so a truncated or hand-edited save is a typed
    // error instead of a half-loaded game. Migrations are payload
    // functions keyed by the version they upgrade from, applied in
    // order until the target version is reached.

    import { ok, err } from "std/result"

    fun saveError(code: String, message: String): Map {
        return err({code: code, message: message})
    }

    // Rebuilds a value with every map's keys in sorted order, so
    // checksums do not depend on construction order.
    export fun saveCanonical(value: Any): Any {
        if (typeOf(value) == "Map") {
            var out = {}
            for (key in sort(keys(value))) {
                out[key] = saveCanonical(value[key])
            }
            return out
        }
        if (typeOf(value) == "List") {
            var out = []
            for (item in value) {
                out = out + [saveCanonical(item)]
            }
            return out
        }
        return value
    }

    // FNV-1a 32-bit hash of a string, as a non-negative Int.
    export fun saveChecksumText(text: String): Int {
        var hash = 2166136261
        var i = 0
        while (i < len(text)) {
            hash = hash ^ codePoint(charAt(text, i))
            hash = (hash * 16777619) % 4294967296
            i += 1
        }
        return hash
    }

    fun envelopeChecksum(version: Int, payload: Any): Int {
        return saveChecksumText(
            str(version) + ":" + jsonStringify(saveCanonical(payload))
        )
    }

    // Wraps a payload at a schema version, stamped with the game
    // tick it was saved on (deterministic time, never wall clock).
    export fun saveWrap(version: Int, tick: Int, payload: Any): Map {
        return {
            version: version,
            tick: tick,
            payload: payload,
            checksum: envelopeChecksum(version, payload)
        }
    }

    export fun saveVersion(envelope: Map): Int {
        return envelope.version
    }

    export fun savePayload(envelope: Map): Any {
        return envelope.payload
    }

    // Validates shape and checksum; ok(envelope) or a typed error
    // distinguishing malformed saves from corrupted ones.
    export fun saveValidate(envelope: Any): Map {
        if (typeOf(envelope) != "Map") {
            return saveError("save.malformed", "save envelope is not a map")
        }
        for (field in ["version", "tick", "payload", "checksum"]) {
            if (!hasKey(envelope, field)) {
                return saveError(
                    "save.malformed",
                    "save envelope is missing " + field
                )
            }
        }
        if (typeOf(envelope.version) != "Int" || envelope.version < 1) {
            return saveError("save.malformed", "save version must be a positive Int")
        }
        val expected = envelopeChecksum(envelope.version, envelope.payload)
        if (expected != envelope.checksum) {
            return saveError(
                "save.corrupt",
                "save checksum mismatch: stored " + str(envelope.checksum) +
                    ", computed " + str(expected)
            )
        }
        return ok(envelope)
    }

    // Upgrades an envelope to targetVersion through migrations, a
    // map from version-as-string to a payload function (payload, or
    // a result map for migrations that can fail). A missing link in
    // the chain and downgrades are typed errors; the checksum is
    // re-stamped at the new version, the tick is preserved.
    export fun saveMigrate(
        envelope: Map,
        targetVersion: Int,
        migrations: Map
    ): Map {
        val valid = saveValidate(envelope)
        if (valid.ok != true) { return valid }
        if (targetVersion < envelope.version) {
            return saveError(
                "save.downgrade",
                "cannot migrate save version " + str(envelope.version) +
                    " down to " + str(targetVersion)
            )
        }
        var version = envelope.version
        var payload = envelope.payload
        while (version < targetVersion) {
            val key = str(version)
            if (!hasKey(migrations, key)) {
                return saveError(
                    "save.missing_migration",
                    "no migration from save version " + key
                )
            }
            val migrated = migrations[key](payload)
            if (typeOf(migrated) == "Map" && hasKey(migrated, "ok") &&
                hasKey(migrated, "error")) {
                if (migrated.ok != true) { return migrated }
                payload = migrated.value
            } else {
                payload = migrated
            }
            version += 1
        }
        return ok(saveWrap(targetVersion, envelope.tick, payload))
    }

    // True when the envelope is older than the running schema and
    // should be migrated before use.
    export fun saveNeedsMigration(envelope: Map, currentVersion: Int): Bool {
        return envelope.version < currentVersion
    }
    """.trimIndent()

internal val TURN_SOURCE: String =
    """
    // std/turn: initiative and turn order as immutable data. An
    // order is {entries, current, round} where entries are
    // {id, speed, seq} sorted by speed descending (ties keep
    // insertion order through seq) and current is the id whose turn
    // it is. Every operation returns a fresh order; the same rules
    // drive combat, board games and replay checks.

    import { ok, err } from "std/result"

    fun turnError(code: String, message: String): Map {
        return err({code: code, message: message})
    }

    fun sortEntries(entries: List): List {
        // Insertion sort: entry counts are party-sized, and stability
        // for equal speeds falls out of the seq tiebreak.
        var out = []
        for (entry in entries) {
            var placed = false
            var next = []
            for (existing in out) {
                if (!placed &&
                    (entry.speed > existing.speed ||
                        (entry.speed == existing.speed &&
                            entry.seq < existing.seq))) {
                    next = next + [entry]
                    placed = true
                }
                next = next + [existing]
            }
            if (!placed) { next = next + [entry] }
            out = next
        }
        return out
    }

    fun nextSeq(entries: List): Int {
        var highest = -1
        for (entry in entries) {
            if (entry.seq > highest) { highest = entry.seq }
        }
        return highest + 1
    }

    // Builds an order from [id, speed] pairs. Duplicate ids and an
    // empty roster are typed errors.
    export fun makeTurnOrder(entrants: List): Map {
        if (len(entrants) == 0) {
            return turnError("turn.empty", "turn order needs at least one entrant")
        }
        var seen = {}
        var entries = []
        var seq = 0
        for (entrant in entrants) {
            if (hasKey(seen, entrant[0])) {
                return turnError(
                    "turn.duplicate",
                    "entrant " + entrant[0] + " appears twice"
                )
            }
            seen[entrant[0]] = true
            entries = entries + [{id: entrant[0], speed: entrant[1], seq: seq}]
            seq += 1
        }
        val sorted = sortEntries(entries)
        return ok({entries: sorted, current: sorted[0].id, round: 1})
    }

    export fun turnCurrent(order: Map): String {
        return order.current
    }

    export fun turnRound(order: Map): Int {
        return order.round
    }

    // Ids in acting order.
    export fun turnOrderIds(order: Map): List {
        var out = []
        for (entry in order.entries) {
            out = out + [entry.id]
        }
        return out
    }

    fun indexOfId(order: Map, id: String): Int {
        var index = 0
        for (entry in order.entries) {
            if (entry.id == id) { return index }
            index += 1
        }
        return -1
    }

    // Ends the current turn: next entrant acts, wrapping into a new
    // round after the last one.
    export fun turnAdvance(order: Map): Map {
        val index = indexOfId(order, order.current)
        val nextIndex = index + 1
        if (nextIndex >= len(order.entries)) {
            return {
                entries: order.entries,
                current: order.entries[0].id,
                round: order.round + 1
            }
        }
        return {
            entries: order.entries,
            current: order.entries[nextIndex].id,
            round: order.round
        }
    }

    // The next count ids to act after the current one, wrapping
    // across rounds: the "up next" UI strip.
    export fun turnPeek(order: Map, count: Int): List {
        var out = []
        var cursor = order
        var i = 0
        while (i < count) {
            cursor = turnAdvance(cursor)
            out = out + [cursor.current]
            i += 1
        }
        return out
    }

    // Adds an entrant mid-combat (summon, reinforcement). The
    // current turn does not change.
    export fun turnAdd(order: Map, id: String, speed: Int): Map {
        if (indexOfId(order, id) >= 0) {
            return turnError("turn.duplicate", "entrant " + id + " is already in the order")
        }
        val entries = sortEntries(
            order.entries + [{id: id, speed: speed, seq: nextSeq(order.entries)}]
        )
        return ok({entries: entries, current: order.current, round: order.round})
    }

    // Removes an entrant (defeated, fled). Removing the current
    // entrant passes the turn to whoever was next; removing the
    // last entrant is a typed error.
    export fun turnRemove(order: Map, id: String): Map {
        val index = indexOfId(order, id)
        if (index < 0) {
            return turnError("turn.unknown", "no entrant " + id + " in the order")
        }
        if (len(order.entries) == 1) {
            return turnError("turn.empty", "cannot remove the last entrant")
        }
        var entries = []
        for (entry in order.entries) {
            if (entry.id != id) { entries = entries + [entry] }
        }
        var current = order.current
        var round = order.round
        if (id == order.current) {
            if (index >= len(entries)) {
                current = entries[0].id
                round += 1
            } else {
                current = entries[index].id
            }
        }
        return ok({entries: entries, current: current, round: round})
    }

    // Delays an entrant by positions places in the acting order
    // (hold action, stun). Delaying the current entrant passes
    // their turn to the next in line.
    export fun turnDelay(order: Map, id: String, positions: Int): Map {
        val index = indexOfId(order, id)
        if (index < 0) {
            return turnError("turn.unknown", "no entrant " + id + " in the order")
        }
        if (positions <= 0) {
            return turnError("turn.bad_positions", "positions must be positive")
        }
        val entry = order.entries[index]
        var rest = []
        for (existing in order.entries) {
            if (existing.id != id) { rest = rest + [existing] }
        }
        val target = min(index + positions, len(rest))
        var entries = []
        var i = 0
        for (existing in rest) {
            if (i == target) { entries = entries + [entry] }
            entries = entries + [existing]
            i += 1
        }
        if (target >= len(rest)) { entries = entries + [entry] }
        var current = order.current
        var round = order.round
        if (id == order.current && len(order.entries) > 1) {
            val nextIndex = index + 1
            if (nextIndex >= len(order.entries)) {
                current = order.entries[0].id
                round += 1
            } else {
                current = order.entries[nextIndex].id
            }
        }
        return ok({entries: entries, current: current, round: round})
    }

    // Changes an entrant's speed and re-sorts; the current turn
    // stays with whoever holds it.
    export fun turnSetSpeed(order: Map, id: String, speed: Int): Map {
        if (indexOfId(order, id) < 0) {
            return turnError("turn.unknown", "no entrant " + id + " in the order")
        }
        var entries = []
        for (entry in order.entries) {
            if (entry.id == id) {
                entries = entries + [{id: id, speed: speed, seq: entry.seq}]
            } else {
                entries = entries + [entry]
            }
        }
        return ok({
            entries: sortEntries(entries),
            current: order.current,
            round: order.round
        })
    }
    """.trimIndent()

internal val BEHAVIOR_SOURCE: String =
    """
    // std/behavior: behavior trees for enemy and NPC AI as data.
    // A node is {kind, name, children, ...}; ticking a tree against
    // a blackboard (a plain map) returns {status, blackboard} where
    // status is "success", "failure" or "running". Leaves are
    // named conditions and actions resolved through handler maps
    // the game supplies: condition handlers are (blackboard) ->
    // Bool, action handlers are (blackboard) -> {status,
    // blackboard}. The tree itself is serializable data, so AI
    // designs live in Rotlang, diff in reviews and replay exactly.

    import { ok, err } from "std/result"

    fun behaviorError(code: String, message: String): Map {
        return err({code: code, message: message})
    }

    // Leaf that succeeds when its condition handler returns true.
    export fun btCondition(name: String): Map {
        return {kind: "condition", name: name, children: []}
    }

    // Leaf that runs its action handler.
    export fun btAction(name: String): Map {
        return {kind: "action", name: name, children: []}
    }

    // Runs children in order; fails at the first failure, runs
    // while a child runs, succeeds when all succeed.
    export fun btSequence(name: String, children: List): Map {
        return {kind: "sequence", name: name, children: children}
    }

    // Runs children in order; succeeds at the first success, runs
    // while a child runs, fails when all fail.
    export fun btSelector(name: String, children: List): Map {
        return {kind: "selector", name: name, children: children}
    }

    // Ticks every child each time; succeeds when at least
    // successThreshold children succeed, fails when failure becomes
    // unavoidable, otherwise runs.
    export fun btParallel(
        name: String,
        children: List,
        successThreshold: Int
    ): Map {
        return {
            kind: "parallel",
            name: name,
            children: children,
            successThreshold: successThreshold
        }
    }

    // Inverts success and failure; running passes through.
    export fun btInvert(child: Map): Map {
        return {kind: "invert", name: "invert", children: [child]}
    }

    // Always succeeds unless the child is still running.
    export fun btSucceed(child: Map): Map {
        return {kind: "succeed", name: "succeed", children: [child]}
    }

    // Repeats the child until it fails (or runs), then succeeds:
    // patrol loops and idle behaviours.
    export fun btRepeatUntilFail(child: Map): Map {
        return {kind: "repeatUntilFail", name: "repeat", children: [child]}
    }

    // Validates a tree: known kinds, non-empty composites, sane
    // parallel thresholds, and every leaf present in the handler
    // maps. Returns ok(tree) or a typed error naming the node.
    export fun btValidate(
        tree: Map,
        conditions: Map,
        actions: Map
    ): Map {
        val kind = tree.kind
        if (kind == "condition") {
            if (!hasKey(conditions, tree.name)) {
                return behaviorError(
                    "behavior.unknown_condition",
                    "no condition handler named " + tree.name
                )
            }
            return ok(tree)
        }
        if (kind == "action") {
            if (!hasKey(actions, tree.name)) {
                return behaviorError(
                    "behavior.unknown_action",
                    "no action handler named " + tree.name
                )
            }
            return ok(tree)
        }
        if (kind == "sequence" || kind == "selector" ||
            kind == "parallel") {
            if (len(tree.children) == 0) {
                return behaviorError(
                    "behavior.empty_composite",
                    kind + " " + tree.name + " has no children"
                )
            }
            if (kind == "parallel" &&
                (tree.successThreshold < 1 ||
                    tree.successThreshold > len(tree.children))) {
                return behaviorError(
                    "behavior.bad_threshold",
                    "parallel " + tree.name + " threshold out of range"
                )
            }
        } else if (kind == "invert" || kind == "succeed" ||
            kind == "repeatUntilFail") {
            if (len(tree.children) != 1) {
                return behaviorError(
                    "behavior.bad_decorator",
                    kind + " needs exactly one child"
                )
            }
        } else {
            return behaviorError(
                "behavior.unknown_kind",
                "unknown node kind " + kind
            )
        }
        for (child in tree.children) {
            val checked = btValidate(child, conditions, actions)
            if (checked.ok != true) { return checked }
        }
        return ok(tree)
    }

    fun btResult(status: String, blackboard: Map): Map {
        return {status: status, blackboard: blackboard}
    }

    // Ticks the tree once. Blackboard updates thread through
    // children in order, so a condition can publish a target that
    // the next action consumes. Unknown leaves are typed errors
    // inside the result map {status: "error", error, blackboard}.
    export fun btTick(
        tree: Map,
        blackboard: Map,
        conditions: Map,
        actions: Map
    ): Map {
        val kind = tree.kind
        if (kind == "condition") {
            if (!hasKey(conditions, tree.name)) {
                return {
                    status: "error",
                    blackboard: blackboard,
                    error: {
                        code: "behavior.unknown_condition",
                        message: "no condition handler named " + tree.name
                    }
                }
            }
            if (conditions[tree.name](blackboard)) {
                return btResult("success", blackboard)
            }
            return btResult("failure", blackboard)
        }
        if (kind == "action") {
            if (!hasKey(actions, tree.name)) {
                return {
                    status: "error",
                    blackboard: blackboard,
                    error: {
                        code: "behavior.unknown_action",
                        message: "no action handler named " + tree.name
                    }
                }
            }
            return actions[tree.name](blackboard)
        }
        if (kind == "sequence") {
            var board = blackboard
            for (child in tree.children) {
                val result = btTick(child, board, conditions, actions)
                board = result.blackboard
                if (result.status != "success") { return result }
            }
            return btResult("success", board)
        }
        if (kind == "selector") {
            var board = blackboard
            for (child in tree.children) {
                val result = btTick(child, board, conditions, actions)
                board = result.blackboard
                if (result.status != "failure") { return result }
            }
            return btResult("failure", board)
        }
        if (kind == "parallel") {
            var board = blackboard
            var successes = 0
            var failures = 0
            for (child in tree.children) {
                val result = btTick(child, board, conditions, actions)
                board = result.blackboard
                if (result.status == "error") { return result }
                if (result.status == "success") { successes += 1 }
                if (result.status == "failure") { failures += 1 }
            }
            if (successes >= tree.successThreshold) {
                return btResult("success", board)
            }
            val remaining = len(tree.children) - successes - failures
            if (successes + remaining < tree.successThreshold) {
                return btResult("failure", board)
            }
            return btResult("running", board)
        }
        if (kind == "invert") {
            val result = btTick(tree.children[0], blackboard, conditions, actions)
            if (result.status == "success") {
                return btResult("failure", result.blackboard)
            }
            if (result.status == "failure") {
                return btResult("success", result.blackboard)
            }
            return result
        }
        if (kind == "succeed") {
            val result = btTick(tree.children[0], blackboard, conditions, actions)
            if (result.status == "failure") {
                return btResult("success", result.blackboard)
            }
            return result
        }
        if (kind == "repeatUntilFail") {
            var board = blackboard
            var guard = 0
            while (guard < 1000) {
                val result = btTick(tree.children[0], board, conditions, actions)
                board = result.blackboard
                if (result.status == "failure") {
                    return btResult("success", board)
                }
                if (result.status != "success") { return result }
                guard += 1
            }
            return {
                status: "error",
                blackboard: board,
                error: {
                    code: "behavior.repeat_limit",
                    message: "repeatUntilFail exceeded 1000 iterations in one tick"
                }
            }
        }
        return {
            status: "error",
            blackboard: blackboard,
            error: {
                code: "behavior.unknown_kind",
                message: "unknown node kind " + kind
            }
        }
    }

    // Node count of a tree, for AI budget reporting.
    export fun btNodeCount(tree: Map): Int {
        var count = 1
        for (child in tree.children) {
            count += btNodeCount(child)
        }
        return count
    }

    // Leaf names in tick order: what a designer sees in the editor.
    export fun btLeafNames(tree: Map): List {
        if (tree.kind == "condition" || tree.kind == "action") {
            return [tree.name]
        }
        var out = []
        for (child in tree.children) {
            for (name in btLeafNames(child)) {
                out = out + [name]
            }
        }
        return out
    }
    """.trimIndent()
