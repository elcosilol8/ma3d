package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.rotOutcomeFromRotValue
import dev.ma3d.rotlang.toRotValue

/*
 * Wave-5 script surface: network, animation, UI, structured coroutines,
 * asset streaming and typed results, exposed as flat host functions in
 * the same style as the original 127-function game API.
 *
 * Conventions:
 * - Fallible operations return a typed result map
 *   `{ ok, value, error: { code, message, details } }` — Rotlang's
 *   error-as-data model. Scripts branch on `result.ok` / `error.code`;
 *   nothing throws across the boundary for gameplay mistakes.
 * - Declarations are data: clips, UI trees, state machines and
 *   replication schemas are maps/lists the script builds with ordinary
 *   Rotlang literals and trailing-lambda helpers of its own.
 * - Reads of missing things return null / "" / -1, matching wave 4.
 */
internal fun registerWave5HostApi(
    host: RotGameHost,
    registry: HostRegistry,
): List<HostFunctionDoc> = Wave5Registrar(host, registry).registerAll()

private class Wave5Registrar(
    private val host: RotGameHost,
    private val registry: HostRegistry,
) {
    private val docs = mutableListOf<HostFunctionDoc>()
    private val net = host.net
    private val animation = host.animation
    private val ui = host.ui
    private val tasks = host.tasks
    private val assets = host.assets

    fun registerAll(): List<HostFunctionDoc> {
        registerResults()
        registerNetSession()
        registerNetRpcReplication()
        registerNetTransport()
        registerAnimationClips()
        registerAnimationPlayback()
        registerUiTree()
        registerUiInput()
        registerTasks()
        registerAssets()
        return docs
    }

    /** Compact registration: params as "name:Type,name:Type". */
    private fun reg(
        name: String,
        category: String,
        summary: String,
        params: String,
        returns: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        val parsed =
            if (params.isBlank()) {
                emptyList()
            } else {
                params.split(',').map {
                    HostParameter(it.substringBefore(':').trim(), it.substringAfter(':').trim())
                }
            }
        registry.register(HostSignature(name, parsed, returns), body)
        val signature =
            "$name(${parsed.joinToString(", ") { "${it.name}: ${it.typeName}" }})" +
                if (returns == "Unit") "" else " -> $returns"
        docs += HostFunctionDoc(name, category, summary, signature)
    }

    private fun int(value: RotValue): Long = (value as RotValue.IntValue).value

    private fun float(value: RotValue): Double = RotValues.asDouble(value) ?: 0.0

    private fun string(value: RotValue): String = (value as RotValue.StringValue).value

    private fun bool(value: RotValue): Boolean = (value as RotValue.BoolValue).value

    private fun list(value: RotValue): List<RotValue> = (value as RotValue.ListValue).values

    private fun map(value: RotValue): Map<String, RotValue> = (value as RotValue.MapValue).entries

    private fun strings(value: RotValue): List<String> = list(value).mapNotNull { (it as? RotValue.StringValue)?.value }

    private fun outcome(result: RotOutcome<RotValue>): RotValue = result.toRotValue()

    private fun <T> outcomeOf(
        result: RotOutcome<T>,
        encode: (T) -> RotValue,
    ): RotValue =
        when (result) {
            is RotResult.Ok -> RotResult.Ok(encode(result.value)).toRotValue()
            is RotResult.Err -> RotResult.Err(result.error).toRotValue()
        }

    private fun unitOutcome(result: RotOutcome<Unit>): RotValue = outcomeOf(result) { RotValue.BoolValue(true) }

    private fun mapOf(vararg entries: Pair<String, RotValue>): RotValue = RotValue.MapValue(linkedMapOf(*entries))

    private fun peerMap(peer: NetPeer): RotValue =
        mapOf(
            "id" to RotValue.IntValue(peer.id),
            "name" to RotValue.StringValue(peer.name),
            "role" to RotValue.StringValue(peer.role.name.lowercase()),
            "local" to RotValue.BoolValue(peer.isLocal),
            "ready" to RotValue.BoolValue(peer.ready),
            "rttTicks" to RotValue.FloatValue(peer.rttTicks),
        )

    private fun sessionMap(session: NetSession): RotValue =
        mapOf(
            "name" to RotValue.StringValue(session.name),
            "code" to RotValue.StringValue(session.code),
            "maxPlayers" to RotValue.IntValue(session.maxPlayers.toLong()),
            "tickRate" to RotValue.IntValue(session.tickRate.toLong()),
            "private" to RotValue.BoolValue(session.isPrivate),
        )

    // -- Typed results ---------------------------------------------------

    private fun registerResults() {
        reg("resultOk", "result", "Wrap a value in a typed ok result", "value:Any", "Map") {
            RotResult.Ok(it[0]).toRotValue()
        }
        reg("resultErr", "result", "Build a typed error result", "code:String,message:String", "Map") {
            RotResult.Err(RotError(string(it[0]), string(it[1]))).toRotValue()
        }
        reg("resultIsOk", "result", "True when a result map is ok", "result:Map", "Bool") {
            RotValue.BoolValue(rotOutcomeFromRotValue(it[0]) is RotResult.Ok)
        }
        reg("resultValue", "result", "Value of an ok result (null on error)", "result:Map", "Any") {
            (rotOutcomeFromRotValue(it[0]) as? RotResult.Ok)?.value ?: RotValue.NullValue
        }
        reg("resultErrorCode", "result", "Stable error code (\"\" when ok)", "result:Map", "String") {
            val error = (rotOutcomeFromRotValue(it[0]) as? RotResult.Err)?.error
            RotValue.StringValue(error?.code ?: "")
        }
        reg("resultOr", "result", "Value or fallback on error", "result:Map,fallback:Any", "Any") {
            (rotOutcomeFromRotValue(it[0]) as? RotResult.Ok)?.value ?: it[1]
        }
    }

    // -- Network: session ------------------------------------------------

    private fun registerNetSession() {
        reg(
            "netHost",
            "net",
            "Host a session; result value is the session map",
            "name:String,player:String,maxPlayers:Int,tickRate:Int",
            "Map",
        ) {
            outcomeOf(
                net.hostSession(string(it[0]), string(it[1]), int(it[2]).toInt(), int(it[3]).toInt()),
            ) { session -> sessionMap(session) }
        }
        reg(
            "netJoin",
            "net",
            "Join a session as client; result value is the session map",
            "name:String,player:String,code:String",
            "Map",
        ) {
            outcomeOf(net.joinSession(string(it[0]), string(it[1]), string(it[2]))) { session ->
                sessionMap(session)
            }
        }
        reg("netLeave", "net", "Leave the session", "", "Bool") {
            RotValue.BoolValue(net.leaveSession())
        }
        reg("netRole", "net", "offline / host / client", "", "String") {
            RotValue.StringValue(net.role.name.lowercase())
        }
        reg("netSession", "net", "Current session map or null", "", "Any") {
            net.session?.let { session -> sessionMap(session) } ?: RotValue.NullValue
        }
        reg("netLocalPeer", "net", "Local peer id (0 offline)", "", "Int") {
            RotValue.IntValue(net.localPeerId)
        }
        reg("netAddPeer", "net", "Add a remote peer; result value is the peer map", "name:String", "Map") {
            outcomeOf(net.addPeer(string(it[0]))) { peer -> peerMap(peer) }
        }
        reg("netRemovePeer", "net", "Remove a peer", "peer:Int", "Bool") {
            RotValue.BoolValue(net.removePeer(int(it[0])))
        }
        reg("netPeers", "net", "All peers as maps", "", "List") {
            RotValue.ListValue(net.peers().map { peer -> peerMap(peer) })
        }
        reg("netPeerCount", "net", "Connected peer count including local", "", "Int") {
            RotValue.IntValue(net.peers().size.toLong())
        }
        reg("netSetReady", "net", "Mark a peer ready in the lobby", "peer:Int,ready:Bool", "Bool") {
            RotValue.BoolValue(net.setReady(int(it[0]), bool(it[1])))
        }
        reg("netAllReady", "net", "True when every peer is ready", "", "Bool") {
            RotValue.BoolValue(net.allReady())
        }
        reg(
            "netSetTransport",
            "net",
            "Simulated latency/jitter/loss for testing",
            "latencyTicks:Int,jitterTicks:Int,lossRate:Float",
            "Unit",
        ) {
            net.setTransport(
                NetTransportProfile(
                    latencyTicks = int(it[0]),
                    jitterTicks = int(it[1]),
                    lossRate = float(it[2]),
                ),
            )
            RotValue.UnitValue
        }
        reg("netSetEntityOwner", "net", "Assign entity ownership to a peer", "entity:Int,peer:Int", "Map") {
            unitOutcome(net.setEntityOwner(int(it[0]), int(it[1])))
        }
    }

    // -- Network: RPC + replication --------------------------------------

    private fun registerNetRpcReplication() {
        reg(
            "netRpcDeclare",
            "net",
            "Declare a typed RPC (types list, authority, channel)",
            "name:String,types:List,authority:String,channel:String",
            "Map",
        ) {
            val authority = NetAuthority.parse(string(it[2]))
            val channel = NetChannel.parse(string(it[3]))
            when {
                authority == null ->
                    outcome(RotResult.Err(RotError.invalidArgument("authority", string(it[2]))))
                channel == null ->
                    outcome(RotResult.Err(RotError.invalidArgument("channel", string(it[3]))))
                else ->
                    outcomeOf(
                        net.declareRpc(RpcDecl(string(it[0]), strings(it[1]), authority, channel)),
                    ) { decl -> RotValue.StringValue(decl.name) }
            }
        }
        reg("netRpcCall", "net", "Call a declared RPC on a peer (0=broadcast)", "peer:Int,name:String,args:List", "Map") {
            outcomeOf(net.callRpc(int(it[0]), string(it[1]), list(it[2]))) { seq ->
                RotValue.IntValue(seq)
            }
        }
        reg("netRpcBroadcast", "net", "Call a declared RPC on everyone", "name:String,args:List", "Map") {
            outcomeOf(net.callRpc(0L, string(it[0]), list(it[1]))) { seq -> RotValue.IntValue(seq) }
        }
        reg(
            "netReplicateDeclare",
            "net",
            "Declare a replicated field (mode/authority/interpolate)",
            "kind:String,field:String,type:String,mode:String,interval:Int,authority:String,interpolate:Bool",
            "Map",
        ) {
            val mode = ReplicationMode.parse(string(it[3]))
            val authority = NetAuthority.parse(string(it[5]))
            when {
                mode == null -> outcome(RotResult.Err(RotError.invalidArgument("mode", string(it[3]))))
                authority == null ->
                    outcome(RotResult.Err(RotError.invalidArgument("authority", string(it[5]))))
                else ->
                    outcomeOf(
                        net.declareReplication(
                            ReplicationField(
                                entityKind = string(it[0]),
                                field = string(it[1]),
                                typeName = string(it[2]),
                                mode = mode,
                                intervalTicks = int(it[4]).coerceAtLeast(1L),
                                authority = authority,
                                interpolate = bool(it[6]),
                            ),
                        ),
                    ) { field -> RotValue.StringValue(field.key) }
            }
        }
        reg(
            "netReplicateSet",
            "net",
            "Write a replicated field (type+authority checked)",
            "kind:String,entity:Int,field:String,value:Any",
            "Map",
        ) {
            unitOutcome(net.setReplicated(string(it[0]), int(it[1]), string(it[2]), it[3]))
        }
        reg(
            "netReplicateGet",
            "net",
            "Read a replicated field (null when unset)",
            "kind:String,entity:Int,field:String",
            "Any",
        ) {
            net.replicatedValue(string(it[0]), int(it[1]), string(it[2])) ?: RotValue.NullValue
        }
        reg("netReplicateSend", "net", "Send the replication delta to a peer", "peer:Int", "Map") {
            outcomeOf(net.sendReplication(int(it[0]))) { delta ->
                RotValue.IntValue(delta.size.toLong())
            }
        }
        reg("netReplicateBroadcast", "net", "Send deltas to all peers; returns peer count", "", "Int") {
            RotValue.IntValue(net.broadcastReplication().toLong())
        }
        reg(
            "netInterpolated",
            "net",
            "Interpolated numeric field at fractional tick (null if none)",
            "kind:String,entity:Int,field:String,tick:Float",
            "Any",
        ) {
            net
                .interpolatedValue(string(it[0]), int(it[1]), string(it[2]), float(it[3]))
                ?.let { value -> RotValue.FloatValue(value) }
                ?: RotValue.NullValue
        }
    }

    // -- Network: transport, inbox, rollback -----------------------------

    private fun registerNetTransport() {
        reg(
            "netEventSend",
            "net",
            "Send a named event to a peer (0=broadcast)",
            "peer:Int,name:String,value:Any,channel:String",
            "Map",
        ) {
            val channel = NetChannel.parse(string(it[3])) ?: NetChannel.RELIABLE_UNORDERED
            outcomeOf(net.sendEvent(int(it[0]), string(it[1]), it[2], channel)) { seq ->
                RotValue.IntValue(seq)
            }
        }
        reg("netPoll", "net", "Drain delivered messages as maps", "", "List") {
            RotValue.ListValue(
                net.drainInbox().map { message ->
                    mapOf(
                        "from" to RotValue.IntValue(message.fromPeer),
                        "kind" to RotValue.StringValue(message.kind.name.lowercase()),
                        "name" to RotValue.StringValue(message.name),
                        "value" to message.payload,
                        "sentTick" to RotValue.IntValue(message.sentTick),
                        "tick" to RotValue.IntValue(message.deliveredTick),
                    )
                },
            )
        }
        reg("netInboxCount", "net", "Delivered messages waiting", "", "Int") {
            RotValue.IntValue(net.inbox().size.toLong())
        }
        reg("netPing", "net", "Ping a peer (updates its RTT)", "peer:Int", "Map") {
            outcomeOf(net.ping(int(it[0]))) { seq -> RotValue.IntValue(seq) }
        }
        reg("netPeerRtt", "net", "Peer round-trip estimate in ticks", "peer:Int", "Float") {
            RotValue.FloatValue(net.peer(int(it[0]))?.rttTicks ?: 0.0)
        }
        reg("netStats", "net", "Traffic counters for a peer", "peer:Int", "Map") {
            val stats = net.stats(int(it[0]))
            mapOf(
                "sent" to RotValue.IntValue(stats.packetsSent),
                "received" to RotValue.IntValue(stats.packetsReceived),
                "bytesSent" to RotValue.IntValue(stats.bytesSent),
                "bytesReceived" to RotValue.IntValue(stats.bytesReceived),
                "dropped" to RotValue.IntValue(stats.packetsDropped),
                "retransmissions" to RotValue.IntValue(stats.retransmissions),
            )
        }
        reg(
            "netRollbackRecord",
            "net",
            "Record a tick's inputs (map peer->input) + predicted peers + hash",
            "tick:Int,inputs:Map,predicted:List,hash:String",
            "Unit",
        ) { args ->
            val inputs =
                map(args[1])
                    .entries
                    .mapNotNull { (key, value) ->
                        key.toLongOrNull()?.let { peer -> peer to value }
                    }.toMap()
            val predicted = list(args[2]).mapNotNull { (it as? RotValue.IntValue)?.value }.toSet()
            net.recordFrame(int(args[0]), inputs, predicted, string(args[3]))
            RotValue.UnitValue
        }
        reg(
            "netRollbackConfirm",
            "net",
            "Confirm a peer input; value is resim request map or null",
            "peer:Int,tick:Int,input:Any",
            "Map",
        ) {
            outcomeOf(net.confirmInput(int(it[0]), int(it[1]), it[2])) { request ->
                if (request == null) {
                    RotValue.NullValue
                } else {
                    mapOf(
                        "fromTick" to RotValue.IntValue(request.fromTick),
                        "toTick" to RotValue.IntValue(request.toTick),
                        "peer" to RotValue.IntValue(request.peerId),
                    )
                }
            }
        }
        reg("netRollbackPredict", "net", "Predicted next input for a peer", "peer:Int", "Any") {
            net.predictInput(int(it[0])) ?: RotValue.NullValue
        }
        reg("netResimulations", "net", "Drain queued resimulation requests", "", "List") {
            RotValue.ListValue(
                net.drainResimulations().map { request ->
                    mapOf(
                        "fromTick" to RotValue.IntValue(request.fromTick),
                        "toTick" to RotValue.IntValue(request.toTick),
                        "peer" to RotValue.IntValue(request.peerId),
                    )
                },
            )
        }
    }

    // -- Animation: declaration ------------------------------------------

    @Suppress("LongMethod", "CyclomaticComplexMethod") // declarative clip/blend/machine registration
    private fun registerAnimationClips() {
        reg(
            "animClip",
            "anim",
            "Declare a clip: tracks map prop->[[time,value]...], events list of maps",
            "name:String,duration:Float,loop:String,tracks:Map,events:List",
            "Map",
        ) { args ->
            val loop = AnimLoopMode.parse(string(args[2]))
            if (loop == null) {
                outcome(RotResult.Err(RotError.invalidArgument("loop mode", string(args[2]))))
            } else {
                val tracks =
                    map(args[3]).map { (property, keys) ->
                        val frames =
                            list(keys).mapNotNull { pair ->
                                val parts = list(pair)
                                if (parts.size < 2) {
                                    null
                                } else {
                                    AnimKeyframe(float(parts[0]), parts[1])
                                }
                            }
                        AnimTrack(property, frames)
                    }
                val events =
                    list(args[4]).mapNotNull { eventValue ->
                        val event = (eventValue as? RotValue.MapValue)?.entries ?: return@mapNotNull null
                        val name = (event["name"] as? RotValue.StringValue)?.value ?: return@mapNotNull null
                        AnimEventKey(
                            time = event["time"]?.let { float(it) } ?: 0.0,
                            name = name,
                            payload = event["value"] ?: RotValue.NullValue,
                        )
                    }
                outcomeOf(
                    animation.declareClip(
                        AnimClip(string(args[0]), float(args[1]), tracks, events, loop),
                    ),
                ) { clip -> RotValue.StringValue(clip.name) }
            }
        }
        reg(
            "animClipFrames",
            "anim",
            "Declare a sprite-frame clip from frame names at fps",
            "name:String,frames:List,fps:Float,loop:String",
            "Map",
        ) { args ->
            val frames = strings(args[1])
            val fps = float(args[2]).coerceAtLeast(0.1)
            val loop = AnimLoopMode.parse(string(args[3])) ?: AnimLoopMode.LOOP
            if (frames.isEmpty()) {
                outcome(RotResult.Err(RotError.invalidArgument("frames", "must not be empty")))
            } else {
                val track =
                    AnimTrack(
                        "sprite",
                        frames.mapIndexed { index, frame ->
                            AnimKeyframe(index / fps, RotValue.StringValue(frame))
                        },
                        AnimInterpolation.STEP,
                    )
                outcomeOf(
                    animation.declareClip(
                        AnimClip(string(args[0]), frames.size / fps, listOf(track), loopMode = loop),
                    ),
                ) { clip -> RotValue.StringValue(clip.name) }
            }
        }
        reg(
            "animBlendDeclare",
            "anim",
            "Declare a 1D blend tree: nodes map clip->position",
            "name:String,parameter:String,nodes:Map",
            "Map",
        ) { args ->
            val nodes =
                map(args[2]).map { (clip, position) -> AnimBlendNode(clip, float(position)) }
            outcomeOf(
                animation.declareBlendTree(AnimBlendTree(string(args[0]), string(args[1]), nodes)),
            ) { tree -> RotValue.StringValue(tree.name) }
        }
        reg(
            "animMachineDeclare",
            "anim",
            "Declare a state machine: states map name->clip, transitions list of maps",
            "name:String,entry:String,states:Map,transitions:List",
            "Map",
        ) { args ->
            val states =
                map(args[2]).map { (stateName, spec) ->
                    when (spec) {
                        is RotValue.StringValue -> AnimState(stateName, clipName = spec.value)
                        is RotValue.MapValue ->
                            AnimState(
                                name = stateName,
                                clipName = (spec.entries["clip"] as? RotValue.StringValue)?.value ?: "",
                                blendTreeName = (spec.entries["blend"] as? RotValue.StringValue)?.value ?: "",
                                speed = spec.entries["speed"]?.let { float(it) } ?: 1.0,
                            )
                        else -> AnimState(stateName)
                    }
                }
            val transitions =
                list(args[3]).mapNotNull { value ->
                    val spec = (value as? RotValue.MapValue)?.entries ?: return@mapNotNull null

                    fun text(key: String): String = (spec[key] as? RotValue.StringValue)?.value ?: ""
                    val op = AnimConditionOp.parse(text("op")) ?: AnimConditionOp.IS_TRUE
                    val condition =
                        if (text("param").isEmpty()) {
                            emptyList()
                        } else {
                            listOf(AnimCondition(text("param"), op, spec["value"] ?: RotValue.NullValue))
                        }
                    AnimTransition(
                        fromState = text("from"),
                        toState = text("to"),
                        conditions = condition,
                        fadeSeconds = spec["fade"]?.let { float(it) } ?: 0.15,
                        exitTime = spec["exit"]?.let { float(it) } ?: 0.0,
                        priority = spec["priority"]?.let { float(it).toInt() } ?: 0,
                    )
                }
            outcomeOf(
                animation.declareStateMachine(
                    AnimStateMachine(string(args[0]), states, transitions, string(args[1])),
                ),
            ) { machine -> RotValue.StringValue(machine.name) }
        }
    }

    // -- Animation: playback ----------------------------------------------

    private fun registerAnimationPlayback() {
        reg(
            "animPlay",
            "anim",
            "Play a clip on an entity with crossfade + speed",
            "entity:Int,clip:String,fade:Float,speed:Float",
            "Map",
        ) {
            unitOutcome(animation.play(int(it[0]), string(it[1]), float(it[2]), float(it[3])))
        }
        reg("animBlendPlay", "anim", "Play a blend tree on an entity", "entity:Int,tree:String", "Map") {
            unitOutcome(animation.playBlendTree(int(it[0]), string(it[1])))
        }
        reg("animMachineAttach", "anim", "Attach a state machine to an entity", "entity:Int,machine:String", "Map") {
            unitOutcome(animation.attachStateMachine(int(it[0]), string(it[1])))
        }
        reg("animPause", "anim", "Pause an entity animator", "entity:Int", "Bool") {
            RotValue.BoolValue(animation.setPlaying(int(it[0]), false))
        }
        reg("animResume", "anim", "Resume an entity animator", "entity:Int", "Bool") {
            RotValue.BoolValue(animation.setPlaying(int(it[0]), true))
        }
        reg("animSetSpeed", "anim", "Set animator speed multiplier", "entity:Int,speed:Float", "Bool") {
            RotValue.BoolValue(animation.setSpeed(int(it[0]), float(it[1])))
        }
        reg("animSeek", "anim", "Seek current clip to seconds", "entity:Int,time:Float", "Bool") {
            RotValue.BoolValue(animation.seek(int(it[0]), float(it[1])))
        }
        reg("animParam", "anim", "Set a state-machine/blend parameter", "entity:Int,name:String,value:Any", "Unit") {
            animation.setParameter(int(it[0]), string(it[1]), it[2])
            RotValue.UnitValue
        }
        reg("animParamGet", "anim", "Read an animator parameter", "entity:Int,name:String", "Any") {
            animation.parameter(int(it[0]), string(it[1])) ?: RotValue.NullValue
        }
        reg("animPose", "anim", "Current blended pose map for an entity", "entity:Int", "Map") {
            RotValue.MapValue(animation.pose(int(it[0])))
        }
        reg("animPoseValue", "anim", "One pose property (null absent)", "entity:Int,property:String", "Any") {
            animation.poseValue(int(it[0]), string(it[1])) ?: RotValue.NullValue
        }
        reg("animState", "anim", "Animator state map or null", "entity:Int", "Any") { args ->
            val snapshot = animation.animator(int(args[0]))
            if (snapshot == null) {
                RotValue.NullValue
            } else {
                mapOf(
                    "clip" to RotValue.StringValue(snapshot.clipName),
                    "state" to RotValue.StringValue(snapshot.stateName),
                    "time" to RotValue.FloatValue(snapshot.time),
                    "normalized" to RotValue.FloatValue(snapshot.normalizedTime),
                    "playing" to RotValue.BoolValue(snapshot.playing),
                    "finished" to RotValue.BoolValue(snapshot.finished),
                    "rootX" to RotValue.FloatValue(snapshot.rootDeltaX),
                    "rootY" to RotValue.FloatValue(snapshot.rootDeltaY),
                )
            }
        }
        reg(
            "animLayer",
            "anim",
            "Set a masked layer clip over the base pose",
            "entity:Int,layer:String,clip:String,weight:Float,mask:List,additive:Bool",
            "Map",
        ) {
            unitOutcome(
                animation.setLayer(
                    int(it[0]),
                    string(it[1]),
                    string(it[2]),
                    float(it[3]),
                    strings(it[4]).toSet(),
                    bool(it[5]),
                ),
            )
        }
        reg("animLayerRemove", "anim", "Remove an animation layer", "entity:Int,layer:String", "Bool") {
            RotValue.BoolValue(animation.removeLayer(int(it[0]), string(it[1])))
        }
        reg("animEvents", "anim", "Drain fired animation events as maps", "", "List") {
            RotValue.ListValue(
                animation.drainEvents().map { event ->
                    mapOf(
                        "entity" to RotValue.IntValue(event.entityId),
                        "clip" to RotValue.StringValue(event.clipName),
                        "name" to RotValue.StringValue(event.name),
                        "value" to event.payload,
                        "tick" to RotValue.IntValue(event.tick),
                    )
                },
            )
        }
        reg("animRemove", "anim", "Remove an entity animator", "entity:Int", "Bool") {
            RotValue.BoolValue(animation.removeAnimator(int(it[0])))
        }
    }

    // -- UI: tree ----------------------------------------------------------

    private fun registerUiTree() {
        reg("uiViewport", "ui", "Set UI viewport size", "width:Float,height:Float", "Unit") {
            ui.setViewport(float(it[0]), float(it[1]))
            RotValue.UnitValue
        }
        reg(
            "uiTheme",
            "ui",
            "Set theme colors (empty keeps current)",
            "background:String,surface:String,foreground:String,accent:String",
            "Unit",
        ) { args ->
            val current = ui.theme
            ui.setTheme(
                current.copy(
                    background = string(args[0]).ifEmpty { current.background },
                    surface = string(args[1]).ifEmpty { current.surface },
                    foreground = string(args[2]).ifEmpty { current.foreground },
                    accent = string(args[3]).ifEmpty { current.accent },
                ),
            )
            RotValue.UnitValue
        }
        reg("uiRoot", "ui", "Install a widget tree from a node map", "node:Map", "Map") { args ->
            when (val node = GameUi.nodeFromValue(args[0])) {
                is RotResult.Ok -> unitOutcome(ui.setRoot(node.value))
                is RotResult.Err -> outcome(RotResult.Err(node.error))
            }
        }
        reg("uiAdd", "ui", "Add a widget subtree under a parent id", "parent:String,node:Map", "Map") { args ->
            when (val node = GameUi.nodeFromValue(args[1])) {
                is RotResult.Ok -> unitOutcome(ui.addChild(string(args[0]), node.value))
                is RotResult.Err -> outcome(RotResult.Err(node.error))
            }
        }
        reg("uiRemove", "ui", "Remove a widget subtree", "id:String", "Bool") {
            RotValue.BoolValue(ui.removeNode(string(it[0])))
        }
        reg("uiClear", "ui", "Remove the whole UI tree", "", "Unit") {
            ui.setRoot(null)
            RotValue.UnitValue
        }
        reg("uiSetText", "ui", "Set widget text", "id:String,text:String", "Bool") {
            RotValue.BoolValue(ui.updateNode(string(it[0])) { node -> node.copy(text = string(it[1])) })
        }
        reg("uiText", "ui", "Widget text (\"\" missing)", "id:String", "String") {
            RotValue.StringValue(ui.node(string(it[0]))?.text ?: "")
        }
        reg("uiSetVisible", "ui", "Show/hide a widget", "id:String,visible:Bool", "Bool") {
            RotValue.BoolValue(ui.updateNode(string(it[0])) { node -> node.copy(visible = bool(it[1])) })
        }
        reg("uiSetEnabled", "ui", "Enable/disable a widget", "id:String,enabled:Bool", "Bool") {
            RotValue.BoolValue(ui.updateNode(string(it[0])) { node -> node.copy(enabled = bool(it[1])) })
        }
        reg("uiSetValue", "ui", "Set slider/progress value 0..1", "id:String,value:Float", "Bool") {
            RotValue.BoolValue(ui.setSliderValue(string(it[0]), float(it[1]), host.clock.tick))
        }
        reg("uiValue", "ui", "Slider/progress value", "id:String", "Float") {
            RotValue.FloatValue(ui.node(string(it[0]))?.value ?: 0.0)
        }
        reg("uiSetChecked", "ui", "Set toggle state", "id:String,checked:Bool", "Bool") {
            RotValue.BoolValue(ui.updateNode(string(it[0])) { node -> node.copy(checked = bool(it[1])) })
        }
        reg("uiNode", "ui", "Widget state+layout map or null", "id:String", "Any") {
            ui.nodeValue(string(it[0])) ?: RotValue.NullValue
        }
        reg("uiDraw", "ui", "Render UI into the draw list at layer", "layer:Int", "Unit") {
            host.renderUi(int(it[0]).toInt())
            RotValue.UnitValue
        }
        reg("uiA11y", "ui", "Accessibility tree as nested maps", "", "Any") {
            fun encode(node: UiA11yNode): RotValue =
                mapOf(
                    "id" to RotValue.StringValue(node.id),
                    "role" to RotValue.StringValue(node.role.name.lowercase()),
                    "label" to RotValue.StringValue(node.label),
                    "focused" to RotValue.BoolValue(node.focused),
                    "enabled" to RotValue.BoolValue(node.enabled),
                    "children" to RotValue.ListValue(node.children.map { encode(it) }),
                )
            ui.a11yTree()?.let { encode(it) } ?: RotValue.NullValue
        }
    }

    // -- UI: input ---------------------------------------------------------

    private fun registerUiInput() {
        reg("uiFocus", "ui", "Focus a widget by id", "id:String", "Bool") {
            RotValue.BoolValue(ui.focus(string(it[0])))
        }
        reg("uiFocused", "ui", "Focused widget id (\"\" none)", "", "String") {
            RotValue.StringValue(ui.focusedId)
        }
        reg("uiFocusNext", "ui", "Tab focus forward/backward", "backward:Bool", "String") {
            RotValue.StringValue(ui.focusNext(bool(it[0])))
        }
        reg("uiFocusDirection", "ui", "Spatial focus (up/down/left/right)", "direction:String", "String") {
            RotValue.StringValue(ui.focusDirection(string(it[0])))
        }
        reg("uiPointer", "ui", "Route pointer move/down/up", "x:Float,y:Float,phase:String", "List") {
            RotValue.ListValue(
                ui
                    .pointer(float(it[0]), float(it[1]), string(it[2]), host.clock.tick)
                    .map { event -> uiEventMap(event) },
            )
        }
        reg("uiKey", "ui", "Route a key (tab/enter/arrows/chars)", "key:String,shift:Bool", "List") {
            RotValue.ListValue(
                ui.key(string(it[0]), bool(it[1]), host.clock.tick).map { event -> uiEventMap(event) },
            )
        }
        reg("uiActivate", "ui", "Activate button/toggle by id", "id:String", "Bool") {
            RotValue.BoolValue(ui.activate(string(it[0]), host.clock.tick))
        }
        reg("uiScroll", "ui", "Scroll a scroll widget; returns offset", "id:String,delta:Float", "Float") {
            RotValue.FloatValue(ui.scrollBy(string(it[0]), float(it[1])))
        }
        reg("uiEvents", "ui", "Drain queued UI events as maps", "", "List") {
            RotValue.ListValue(ui.drainEvents().map { event -> uiEventMap(event) })
        }
    }

    private fun uiEventMap(event: UiEvent): RotValue =
        mapOf(
            "type" to RotValue.StringValue(event.type),
            "id" to RotValue.StringValue(event.nodeId),
            "value" to event.value,
            "tick" to RotValue.IntValue(event.tick),
        )

    // -- Tasks -------------------------------------------------------------

    private fun registerTasks() {
        reg(
            "taskLaunch",
            "task",
            "Launch a script coroutine (entity -1/scene \"\" = unbound)",
            "function:String,name:String,entity:Int,scene:String,parent:Int,delayTicks:Int",
            "Map",
        ) {
            outcomeOf(
                tasks.launch(
                    functionName = string(it[0]),
                    name = string(it[1]),
                    entityId = int(it[2]),
                    scene = string(it[3]),
                    parentId = int(it[4]),
                    delayTicks = int(it[5]),
                ),
            ) { id -> RotValue.IntValue(id) }
        }
        reg("taskCancel", "task", "Cancel a task and its children", "id:Int", "Int") {
            RotValue.IntValue(tasks.cancel(int(it[0])).toLong())
        }
        reg("taskState", "task", "Task state name (\"\" unknown)", "id:Int", "String") {
            RotValue.StringValue(
                tasks
                    .task(int(it[0]))
                    ?.state
                    ?.name
                    ?.lowercase() ?: "",
            )
        }
        reg("taskResult", "task", "Typed result of a finished task", "id:Int", "Map") {
            outcome(tasks.result(int(it[0])))
        }
        reg("taskInfo", "task", "Task snapshot map or null", "id:Int", "Any") { args ->
            val task = tasks.task(int(args[0]))
            if (task == null) {
                RotValue.NullValue
            } else {
                mapOf(
                    "id" to RotValue.IntValue(task.id),
                    "name" to RotValue.StringValue(task.name),
                    "state" to RotValue.StringValue(task.state.name.lowercase()),
                    "entity" to RotValue.IntValue(task.entityId),
                    "scene" to RotValue.StringValue(task.scene),
                    "parent" to RotValue.IntValue(task.parentId),
                    "step" to RotValue.IntValue(task.step),
                )
            }
        }
        reg("taskActive", "task", "Active task ids (entity -2 = all)", "entity:Int", "List") { args ->
            val entity = int(args[0])
            val active =
                if (entity == -2L) tasks.activeTasks() else tasks.activeTasks(entityId = entity)
            RotValue.ListValue(active.map { task -> RotValue.IntValue(task.id) })
        }
        reg("taskCount", "task", "Active task count", "", "Int") {
            RotValue.IntValue(tasks.activeCount().toLong())
        }
        reg("taskChildren", "task", "Child task ids", "id:Int", "List") {
            RotValue.ListValue(tasks.childrenOf(int(it[0])).map { task -> RotValue.IntValue(task.id) })
        }
        reg("taskNotify", "task", "Wake tasks waiting on an event", "event:String,value:Any", "Int") {
            RotValue.IntValue(tasks.notifyEvent(string(it[0]), it[1]).toLong())
        }
        reg("taskCancelEntity", "task", "Cancel tasks bound to an entity", "entity:Int", "Int") {
            RotValue.IntValue(tasks.cancelForEntity(int(it[0])).toLong())
        }
        reg("taskCancelScene", "task", "Cancel tasks bound to a scene", "scene:String", "Int") {
            RotValue.IntValue(tasks.cancelForScene(string(it[0])).toLong())
        }
    }

    // -- Assets ------------------------------------------------------------

    private fun registerAssets() {
        reg(
            "assetDeclare",
            "asset",
            "Declare an asset (kind, size, dependencies, bundle, checksum)",
            "id:String,kind:String,size:Int,dependencies:List,bundle:String,checksum:String",
            "Map",
        ) { args ->
            val kind = AssetKind.parse(string(args[1]))
            if (kind == null) {
                outcome(RotResult.Err(RotError.invalidArgument("asset kind", string(args[1]))))
            } else {
                outcomeOf(
                    assets.declare(
                        AssetDecl(
                            id = string(args[0]),
                            kind = kind,
                            sizeBytes = int(args[2]),
                            dependencies = strings(args[3]),
                            bundle = string(args[4]),
                            checksum = string(args[5]),
                        ),
                    ),
                ) { decl -> RotValue.StringValue(decl.id) }
            }
        }
        reg("assetRequest", "asset", "Stream an asset + dependencies at priority", "id:String,priority:Int", "Map") {
            outcomeOf(assets.request(string(it[0]), int(it[1]).toInt())) { closure ->
                RotValue.ListValue(closure.map { id -> RotValue.StringValue(id) })
            }
        }
        reg("assetRequestBundle", "asset", "Stream a whole bundle", "bundle:String,priority:Int", "Map") {
            outcomeOf(assets.requestBundle(string(it[0]), int(it[1]).toInt())) { count ->
                RotValue.IntValue(count.toLong())
            }
        }
        reg("assetState", "asset", "Asset state name (\"\" undeclared)", "id:String", "String") {
            RotValue.StringValue(assets.state(string(it[0]))?.name?.lowercase() ?: "")
        }
        reg("assetLoaded", "asset", "True when loaded in cache", "id:String", "Bool") {
            RotValue.BoolValue(assets.isLoaded(string(it[0])))
        }
        reg("assetProgress", "asset", "Aggregate loading progress map", "", "Map") {
            val progress = assets.progress()
            mapOf(
                "queued" to RotValue.IntValue(progress.queued.toLong()),
                "loading" to RotValue.IntValue(progress.loading.toLong()),
                "loaded" to RotValue.IntValue(progress.loaded.toLong()),
                "failed" to RotValue.IntValue(progress.failed.toLong()),
                "fraction" to RotValue.FloatValue(progress.fraction),
                "complete" to RotValue.BoolValue(progress.isComplete),
            )
        }
        reg("assetInfo", "asset", "Asset snapshot map or null", "id:String", "Any") { args ->
            val asset = assets.asset(string(args[0]))
            if (asset == null) {
                RotValue.NullValue
            } else {
                mapOf(
                    "id" to RotValue.StringValue(asset.id),
                    "kind" to RotValue.StringValue(asset.kind.name.lowercase()),
                    "state" to RotValue.StringValue(asset.state.name.lowercase()),
                    "progress" to RotValue.FloatValue(asset.progress),
                    "size" to RotValue.IntValue(asset.sizeBytes),
                    "refs" to RotValue.IntValue(asset.refCount.toLong()),
                    "version" to RotValue.IntValue(asset.version.toLong()),
                )
            }
        }
        reg("assetAcquire", "asset", "Pin an asset against eviction", "id:String", "Map") {
            outcomeOf(assets.acquire(string(it[0]))) { refs -> RotValue.IntValue(refs.toLong()) }
        }
        reg("assetRelease", "asset", "Drop an asset pin", "id:String", "Map") {
            outcomeOf(assets.release(string(it[0]))) { refs -> RotValue.IntValue(refs.toLong()) }
        }
        reg("assetCancel", "asset", "Cancel a queued/loading asset", "id:String", "Bool") {
            RotValue.BoolValue(assets.cancel(string(it[0])))
        }
        reg("assetConfigure", "asset", "Set bytes/tick and cache budget", "bytesPerTick:Int,cacheBytes:Int", "Unit") {
            assets.configure(int(it[0]), int(it[1]))
            RotValue.UnitValue
        }
        reg("assetInvalidate", "asset", "Hot-reload invalidation (re-streams)", "id:String", "Map") {
            outcomeOf(assets.invalidate(string(it[0]))) { decl ->
                RotValue.IntValue(decl.version.toLong())
            }
        }
        reg("assetSetData", "asset", "Store parsed data with an asset", "id:String,value:Any", "Map") {
            unitOutcome(assets.setData(string(it[0]), it[1]))
        }
        reg("assetData", "asset", "Data stored with an asset", "id:String", "Any") {
            assets.data(string(it[0])) ?: RotValue.NullValue
        }
        reg("assetEvict", "asset", "Evict a loaded unpinned asset", "id:String", "Bool") {
            RotValue.BoolValue(assets.evict(string(it[0])))
        }
    }
}
