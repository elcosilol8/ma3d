package dev.ma3d.editor

/**
 * Starter visual graphs: the demo graph Studio opens with and the template
 * gallery ("new from template"). Every template is a real [VisualGraph]
 * that validates clean and generates readable Rotlang — the tests pin
 * both — so a template is a working script, not a picture of one.
 */
public data class VisualTemplate(
    public val id: String,
    public val title: String,
    public val description: String,
    public val graph: VisualGraph,
)

public object VisualTemplates {
    /** Graph shown when the Visual Script panel first opens. */
    public fun demoGraph(): VisualGraph = doorTrigger().graph

    public fun all(): List<VisualTemplate> = listOf(doorTrigger(), patrolCounter(), healthCheck(), scoreLoop())

    public fun byId(id: String): VisualTemplate? = all().firstOrNull { it.id == id }

    private fun node(
        id: String,
        kind: VisualNodeKind,
        x: Float,
        y: Float,
        vararg params: Pair<String, String>,
    ): VisualNode = VisualNode(id, kind, x, y, mapOf(*params))

    private fun link(
        from: String,
        fromPort: String,
        to: String,
        toPort: String,
    ): VisualLink = VisualLink(from, fromPort, to, toPort)

    /** On start: if the door is unlocked, open it; otherwise say why not. */
    public fun doorTrigger(): VisualTemplate {
        val nodes =
            listOf(
                node("onStart", VisualNodeKind.EVENT_START, 40f, 60f, "name" to "onStart"),
                node(
                    "setUnlocked",
                    VisualNodeKind.SET_VAR,
                    300f,
                    60f,
                    "var" to "unlocked",
                    "varType" to "Bool",
                    "declared" to "true",
                ),
                node("trueLit", VisualNodeKind.LITERAL_BOOL, 300f, 190f, "value" to "true"),
                node("branch", VisualNodeKind.BRANCH, 560f, 60f),
                node("getUnlocked", VisualNodeKind.GET_VAR, 560f, 200f, "var" to "unlocked", "varType" to "Bool"),
                node(
                    "openDoor",
                    VisualNodeKind.CALL,
                    830f,
                    40f,
                    "function" to "openDoor",
                    "args" to "0",
                ),
                node("lockedMsg", VisualNodeKind.PRINT, 830f, 190f),
                node("lockedText", VisualNodeKind.LITERAL_STRING, 560f, 330f, "value" to "The door is locked"),
                node("doneMsg", VisualNodeKind.PRINT, 1100f, 110f),
                node("doneText", VisualNodeKind.LITERAL_STRING, 830f, 330f, "value" to "Door handled"),
            )
        val links =
            listOf(
                link("onStart", "then", "setUnlocked", "exec"),
                link("trueLit", "value", "setUnlocked", "value"),
                link("setUnlocked", "then", "branch", "exec"),
                link("getUnlocked", "value", "branch", "cond"),
                link("branch", "then", "openDoor", "exec"),
                link("branch", "else", "lockedMsg", "exec"),
                link("lockedText", "value", "lockedMsg", "value"),
                link("branch", "done", "doneMsg", "exec"),
                link("doneText", "value", "doneMsg", "value"),
            )
        return VisualTemplate(
            "door-trigger",
            "Door Trigger",
            "Branch on a boolean variable and call into Rotlang.",
            VisualGraph(nodes, links, name = "DoorTrigger"),
        )
    }

    /** On tick: count frames and flip direction every 120 frames. */
    public fun patrolCounter(): VisualTemplate {
        val nodes =
            listOf(
                node("onTick", VisualNodeKind.EVENT_TICK, 40f, 60f, "name" to "onTick"),
                node(
                    "setFrames",
                    VisualNodeKind.SET_VAR,
                    300f,
                    60f,
                    "var" to "frames",
                    "varType" to "Int",
                    "declared" to "false",
                ),
                node("addOne", VisualNodeKind.ADD, 300f, 210f),
                node("getFrames", VisualNodeKind.GET_VAR, 60f, 300f, "var" to "frames", "varType" to "Int"),
                node("one", VisualNodeKind.LITERAL_FLOAT, 300f, 330f, "value" to "1.0"),
                node("branch", VisualNodeKind.BRANCH, 570f, 60f),
                node("compare", VisualNodeKind.COMPARE_GREATER_EQUAL, 570f, 210f),
                node("getFrames2", VisualNodeKind.GET_VAR, 330f, 450f, "var" to "frames", "varType" to "Int"),
                node("limit", VisualNodeKind.LITERAL_INT, 570f, 340f, "value" to "120"),
                node(
                    "flip",
                    VisualNodeKind.CALL,
                    850f,
                    40f,
                    "function" to "flipPatrolDirection",
                    "args" to "0",
                ),
                node(
                    "reset",
                    VisualNodeKind.SET_VAR,
                    850f,
                    190f,
                    "var" to "frames",
                    "varType" to "Int",
                    "declared" to "false",
                ),
                node("zero", VisualNodeKind.LITERAL_INT, 620f, 330f, "value" to "0"),
            )
        val links =
            listOf(
                link("onTick", "then", "setFrames", "exec"),
                link("addOne", "value", "setFrames", "value"),
                link("getFrames", "value", "addOne", "a"),
                link("one", "value", "addOne", "b"),
                link("setFrames", "then", "branch", "exec"),
                link("compare", "value", "branch", "cond"),
                link("getFrames2", "value", "compare", "a"),
                link("limit", "value", "compare", "b"),
                link("branch", "then", "flip", "exec"),
                link("flip", "then", "reset", "exec"),
                link("zero", "value", "reset", "value"),
            )
        return VisualTemplate(
            "patrol-counter",
            "Patrol Counter",
            "Per-frame counter with a threshold branch.",
            VisualGraph(nodes, links, name = "Patrol"),
        )
    }

    /** Health check: sequence of two prints guarded by comparisons. */
    public fun healthCheck(): VisualTemplate {
        val nodes =
            listOf(
                node("onStart", VisualNodeKind.EVENT_START, 40f, 60f, "name" to "onStart"),
                node(
                    "setHealth",
                    VisualNodeKind.SET_VAR,
                    300f,
                    60f,
                    "var" to "health",
                    "varType" to "Float",
                    "declared" to "true",
                ),
                node("fullHealth", VisualNodeKind.LITERAL_FLOAT, 300f, 200f, "value" to "100.0"),
                node("sequence", VisualNodeKind.SEQUENCE, 570f, 60f),
                node("aliveBranch", VisualNodeKind.BRANCH, 850f, 30f),
                node("aliveCompare", VisualNodeKind.COMPARE_GREATER, 850f, 180f),
                node("getHealth", VisualNodeKind.GET_VAR, 610f, 300f, "var" to "health", "varType" to "Float"),
                node("zero", VisualNodeKind.LITERAL_FLOAT, 850f, 310f, "value" to "0.0"),
                node("aliveMsg", VisualNodeKind.PRINT, 1130f, 20f),
                node("aliveText", VisualNodeKind.LITERAL_STRING, 900f, 430f, "value" to "Alive"),
                node("deadMsg", VisualNodeKind.PRINT, 1130f, 160f),
                node("deadText", VisualNodeKind.LITERAL_STRING, 1130f, 300f, "value" to "Defeated"),
                node("readyMsg", VisualNodeKind.PRINT, 850f, 470f),
                node("readyText", VisualNodeKind.LITERAL_STRING, 610f, 470f, "value" to "Health initialised"),
            )
        val links =
            listOf(
                link("onStart", "then", "setHealth", "exec"),
                link("fullHealth", "value", "setHealth", "value"),
                link("setHealth", "then", "sequence", "exec"),
                link("sequence", "then0", "aliveBranch", "exec"),
                link("aliveCompare", "value", "aliveBranch", "cond"),
                link("getHealth", "value", "aliveCompare", "a"),
                link("zero", "value", "aliveCompare", "b"),
                link("aliveBranch", "then", "aliveMsg", "exec"),
                link("aliveText", "value", "aliveMsg", "value"),
                link("aliveBranch", "else", "deadMsg", "exec"),
                link("deadText", "value", "deadMsg", "value"),
                link("sequence", "then1", "readyMsg", "exec"),
                link("readyText", "value", "readyMsg", "value"),
            )
        return VisualTemplate(
            "health-check",
            "Health Check",
            "Sequence plus a comparison branch over a float variable.",
            VisualGraph(nodes, links, name = "Health"),
        )
    }

    /** Score loop: spawn three pickups with a for loop. */
    public fun scoreLoop(): VisualTemplate {
        val nodes =
            listOf(
                node("onStart", VisualNodeKind.EVENT_START, 40f, 60f, "name" to "onStart"),
                node("loop", VisualNodeKind.FOR_LOOP, 320f, 60f, "var" to "i"),
                node("fromLit", VisualNodeKind.LITERAL_INT, 320f, 210f, "value" to "0"),
                node("toLit", VisualNodeKind.LITERAL_INT, 500f, 210f, "value" to "3"),
                node(
                    "spawn",
                    VisualNodeKind.CALL,
                    610f,
                    60f,
                    "function" to "spawnPickup",
                    "args" to "1",
                ),
                node("getI", VisualNodeKind.GET_VAR, 610f, 210f, "var" to "i", "varType" to "Int"),
                node("doneMsg", VisualNodeKind.PRINT, 900f, 60f),
                node("doneText", VisualNodeKind.LITERAL_STRING, 700f, 330f, "value" to "Pickups spawned"),
            )
        val links =
            listOf(
                link("onStart", "then", "loop", "exec"),
                link("fromLit", "value", "loop", "from"),
                link("toLit", "value", "loop", "to"),
                link("loop", "body", "spawn", "exec"),
                link("getI", "value", "spawn", "arg0"),
                link("loop", "done", "doneMsg", "exec"),
                link("doneText", "value", "doneMsg", "value"),
            )
        return VisualTemplate(
            "score-loop",
            "Score Loop",
            "For loop calling a Rotlang function with the index.",
            VisualGraph(nodes, links, name = "Pickups"),
        )
    }
}
