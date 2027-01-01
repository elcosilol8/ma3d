package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Portal funnel pathfinding over the triangle [NavMesh].
//
// The base navmesh runs A* over triangle centroids, which produces paths
// that hug triangle centres and zig-zag through corridors. This layer does
// what production engines (Recast/Detour) do: A* over triangles with
// per-area traversal costs, extract the portal edge shared by each pair of
// consecutive triangles, then run the funnel (string-pulling) algorithm
// through those portals to get the shortest path inside the corridor --
// agents cut corners exactly like a taut string would.
//
// Also here: off-mesh links (ladders, jumps, doors, teleporters) as graph
// edges with their own cost and traversal kind, dynamic triangle blocking
// (a collapsed bridge, a closed door), closest-point-on-mesh queries for
// snapping agents back onto the mesh, and a mesh raycast that walks
// triangles for line-of-sight checks. All deterministic: neighbour order is
// by triangle index, ties in A* break by index.

/** Traversal kind of an off-mesh link; animation/gameplay decides the rest. */
public enum class OffMeshLinkKind {
    LADDER,
    JUMP,
    DROP,
    DOOR,
    TELEPORT,
    ZIPLINE,
}

/** A directed connection between two points on (or off) the mesh. */
public data class OffMeshLink(
    public val id: Int,
    public val start: Vec3,
    public val end: Vec3,
    public val kind: OffMeshLinkKind,
    /** Extra cost added on top of the straight-line distance. */
    public val extraCost: Float = 0f,
    public val bidirectional: Boolean = true,
    public val enabled: Boolean = true,
) {
    init {
        require(start.isFinite() && end.isFinite()) { "link endpoints must be finite" }
        require(extraCost.isFinite() && extraCost >= 0f) { "extraCost must be >= 0" }
    }

    public fun length(): Float = start.distanceTo(end)

    public fun cost(): Float = length() + extraCost
}

/** One portal: the shared edge between two corridor triangles. */
public data class NavPortal(
    public val left: Vec3,
    public val right: Vec3,
    public val fromTriangle: Int,
    public val toTriangle: Int,
)

/** A funnel-smoothed path plus the corridor it came from. */
public class FunnelPath(
    public val waypoints: List<Vec3>,
    public val corridor: List<Int>,
    public val portals: List<NavPortal>,
    public val cost: Float,
    /** Off-mesh links used, in order (empty for pure walking paths). */
    public val linksUsed: List<OffMeshLink>,
) {
    public val found: Boolean
        get() = waypoints.isNotEmpty()

    /** Total polyline length in metres. */
    public fun length(): Float {
        var total = 0f
        for (i in 0 until waypoints.size - 1) {
            total += waypoints[i].distanceTo(waypoints[i + 1])
        }
        return total
    }

    /**
     * Point at arc-length [distance] along the path (clamped to the ends),
     * plus the segment direction there. The standard steering query.
     */
    public fun pointAt(distance: Float): Pair<Vec3, Vec3> {
        require(waypoints.isNotEmpty()) { "pointAt on empty path" }
        if (waypoints.size == 1) return waypoints[0] to Vec3.FORWARD
        var remaining = max(0f, distance)
        for (i in 0 until waypoints.size - 1) {
            val segment = waypoints[i + 1] - waypoints[i]
            val segmentLength = segment.length()
            if (remaining <= segmentLength) {
                val t = if (segmentLength > 0f) remaining / segmentLength else 0f
                val direction = if (segmentLength > 0f) segment / segmentLength else Vec3.FORWARD
                return waypoints[i].lerp(waypoints[i + 1], t) to direction
            }
            remaining -= segmentLength
        }
        val lastSegment = waypoints[waypoints.size - 1] - waypoints[waypoints.size - 2]
        val direction =
            if (lastSegment.lengthSquared() > 0f) lastSegment.normalized() else Vec3.FORWARD
        return waypoints.last() to direction
    }

    public companion object {
        public val EMPTY: FunnelPath = FunnelPath(emptyList(), emptyList(), emptyList(), Float.POSITIVE_INFINITY, emptyList())
    }
}

/**
 * Funnel pathfinder over a [NavMesh] with area costs, blocking and links.
 * Triangle adjacency and shared edges are precomputed once; blocking and
 * link enabling are runtime toggles that do not rebuild the graph.
 */
public class FunnelPathfinder(
    public val mesh: NavMesh,
) {
    private val triangleCount: Int = mesh.triangles.size
    private val adjacency: List<List<Int>> = List(triangleCount) { mesh.neighbours(it) }
    private val areaCosts: FloatArray = FloatArray(triangleCount) { 1f }
    private val blocked: BooleanArray = BooleanArray(triangleCount)
    private val links: MutableList<OffMeshLink> = mutableListOf()
    private var nextLinkId: Int = 0

    /** Cost multiplier for entering [triangle] (mud 2x, road 0.7x, ...). */
    public fun setAreaCost(
        triangle: Int,
        multiplier: Float,
    ) {
        require(triangle in 0 until triangleCount) { "triangle index out of range" }
        require(multiplier.isFinite() && multiplier > 0f) { "area cost must be positive" }
        areaCosts[triangle] = multiplier
    }

    public fun areaCost(triangle: Int): Float {
        require(triangle in 0 until triangleCount) { "triangle index out of range" }
        return areaCosts[triangle]
    }

    /** Blocks/unblocks a triangle at runtime (door closed, bridge out). */
    public fun setBlocked(
        triangle: Int,
        isBlocked: Boolean,
    ) {
        require(triangle in 0 until triangleCount) { "triangle index out of range" }
        blocked[triangle] = isBlocked
    }

    public fun isBlocked(triangle: Int): Boolean {
        require(triangle in 0 until triangleCount) { "triangle index out of range" }
        return blocked[triangle]
    }

    public fun blockedCount(): Int = blocked.count { it }

    /** Registers an off-mesh link and returns it (with its assigned id). */
    public fun addLink(
        start: Vec3,
        end: Vec3,
        kind: OffMeshLinkKind,
        extraCost: Float = 0f,
        bidirectional: Boolean = true,
    ): OffMeshLink {
        val link = OffMeshLink(nextLinkId++, start, end, kind, extraCost, bidirectional)
        links.add(link)
        return link
    }

    public fun setLinkEnabled(
        linkId: Int,
        enabled: Boolean,
    ): Boolean {
        val index = links.indexOfFirst { it.id == linkId }
        if (index < 0) return false
        links[index] = links[index].copy(enabled = enabled)
        return true
    }

    public fun links(): List<OffMeshLink> = links.toList()

    /**
     * Shared edge between two adjacent triangles as (left, right) seen from
     * [from]'s centroid looking toward [to]'s centroid, or null when the
     * triangles do not share an edge. Left/right ordering is what the funnel
     * algorithm's signed-area tests rely on.
     */
    public fun sharedPortal(
        from: Int,
        to: Int,
    ): NavPortal? {
        val shared = sharedVertices(mesh.triangles[from], mesh.triangles[to])
        if (shared.size < 2) return null
        val first = shared[0]
        val second = shared[1]
        val fromCentroid = mesh.triangles[from].centroid()
        val toCentroid = mesh.triangles[to].centroid()
        // Cross product in XZ: if second is left of first relative to travel
        // direction, swap so left/right are consistent for the funnel.
        val travel = Vec3(toCentroid.x - fromCentroid.x, 0f, toCentroid.z - fromCentroid.z)
        val edge = Vec3(second.x - first.x, 0f, second.z - first.z)
        val crossY = travel.z * edge.x - travel.x * edge.z
        return if (crossY > 0f) {
            NavPortal(left = second, right = first, fromTriangle = from, toTriangle = to)
        } else {
            NavPortal(left = first, right = second, fromTriangle = from, toTriangle = to)
        }
    }

    private fun sharedVertices(
        first: NavTriangle,
        second: NavTriangle,
    ): List<Vec3> {
        val shared = mutableListOf<Vec3>()
        for (vertex in first.vertices()) {
            val match = second.vertices().firstOrNull { it.distanceTo(vertex) < 1e-4f }
            if (match != null && shared.none { it.distanceTo(vertex) < 1e-4f }) {
                shared.add(vertex)
            }
        }
        return shared
    }

    /**
     * Finds the funnel-smoothed shortest path from [start] to [goal].
     * Returns [FunnelPath.EMPTY] when no corridor exists (disconnected,
     * blocked, or links disabled). [agentRadius] shrinks portals so the
     * path keeps clearance from walls; portals narrower than the diameter
     * collapse to their midpoint.
     */
    public fun findPath(
        start: Vec3,
        goal: Vec3,
        agentRadius: Float = 0f,
    ): FunnelPath {
        require(start.isFinite() && goal.isFinite()) { "path endpoints must be finite" }
        require(agentRadius >= 0f) { "agentRadius must be >= 0" }
        val startTriangle = mesh.locate(start)
        val goalTriangle = mesh.locate(goal)
        if (blocked[startTriangle] || blocked[goalTriangle]) return FunnelPath.EMPTY
        if (startTriangle == goalTriangle) {
            return FunnelPath(listOf(start, goal), listOf(startTriangle), emptyList(), start.distanceTo(goal), emptyList())
        }
        val corridorResult =
            searchCorridor(start, goal, startTriangle, goalTriangle)
                ?: return FunnelPath.EMPTY
        val (corridor, cost, linksUsed, linkWaypoints) = corridorResult
        val portals = mutableListOf<NavPortal>()
        for (i in 0 until corridor.size - 1) {
            val portal = sharedPortal(corridor[i], corridor[i + 1])
            if (portal != null) {
                portals.add(shrinkPortal(portal, agentRadius))
            } else {
                // Corridor jumped via an off-mesh link: portal is a point.
                val jump = linkWaypoints[corridor[i + 1]]
                if (jump != null) {
                    portals.add(NavPortal(jump, jump, corridor[i], corridor[i + 1]))
                }
            }
        }
        val waypoints = stringPull(start, goal, portals)
        return FunnelPath(waypoints, corridor, portals, cost, linksUsed)
    }

    private fun shrinkPortal(
        portal: NavPortal,
        agentRadius: Float,
    ): NavPortal {
        if (agentRadius <= 0f) return portal
        val edge = portal.right - portal.left
        val width = edge.length()
        if (width <= agentRadius * 2f) {
            val mid = (portal.left + portal.right) * 0.5f
            return portal.copy(left = mid, right = mid)
        }
        val direction = edge / width
        return portal.copy(
            left = portal.left + direction * agentRadius,
            right = portal.right - direction * agentRadius,
        )
    }

    private data class CorridorResult(
        val corridor: List<Int>,
        val cost: Float,
        val linksUsed: List<OffMeshLink>,
        /** Triangle index -> entry point, for link jumps. */
        val linkEntryPoints: Map<Int, Vec3>,
    )

    /**
     * A* over triangles where moving into a neighbour costs centroid distance
     * times that triangle's area multiplier; enabled off-mesh links act as
     * extra edges between the triangles containing their endpoints.
     */
    private fun searchCorridor(
        start: Vec3,
        goal: Vec3,
        startTriangle: Int,
        goalTriangle: Int,
    ): CorridorResult? {
        val gScore = FloatArray(triangleCount) { Float.POSITIVE_INFINITY }
        val cameFrom = IntArray(triangleCount) { -1 }
        val cameViaLink = arrayOfNulls<OffMeshLink>(triangleCount)
        val closed = BooleanArray(triangleCount)
        val open =
            java.util.PriorityQueue<Pair<Float, Int>>(
                compareBy<Pair<Float, Int>> { it.first }.thenBy { it.second },
            )
        gScore[startTriangle] = 0f
        open.add(heuristic(startTriangle, goal) to startTriangle)
        // Pre-map links by the triangle containing each endpoint.
        val linksFrom = HashMap<Int, MutableList<Pair<OffMeshLink, Boolean>>>()
        for (link in links) {
            if (!link.enabled) continue
            val startTri = mesh.locate(link.start)
            val endTri = mesh.locate(link.end)
            if (blocked[startTri] || blocked[endTri]) continue
            linksFrom.getOrPut(startTri) { mutableListOf() }.add(link to true)
            if (link.bidirectional) {
                linksFrom.getOrPut(endTri) { mutableListOf() }.add(link to false)
            }
        }
        while (open.isNotEmpty()) {
            val current = open.poll().second
            if (closed[current]) continue
            closed[current] = true
            if (current == goalTriangle) {
                val corridor = mutableListOf<Int>()
                val linksUsed = mutableListOf<OffMeshLink>()
                val entryPoints = mutableMapOf<Int, Vec3>()
                var node = current
                while (node != -1) {
                    corridor.add(node)
                    val via = cameViaLink[node]
                    if (via != null) {
                        linksUsed.add(via)
                        entryPoints[node] =
                            if (mesh.locate(via.end) == node) via.end else via.start
                    }
                    node = cameFrom[node]
                }
                corridor.reverse()
                linksUsed.reverse()
                return CorridorResult(corridor, gScore[goalTriangle], linksUsed, entryPoints)
            }
            for (neighbour in adjacency[current]) {
                if (blocked[neighbour] || closed[neighbour]) continue
                val step =
                    mesh.triangles[current]
                        .centroid()
                        .distanceTo(mesh.triangles[neighbour].centroid()) * areaCosts[neighbour]
                relax(neighbour, current, gScore[current] + step, goal, gScore, cameFrom, cameViaLink, null, open)
            }
            for ((link, forward) in linksFrom[current].orEmpty()) {
                val destination = mesh.locate(if (forward) link.end else link.start)
                if (closed[destination]) continue
                val approach =
                    mesh.triangles[current]
                        .centroid()
                        .distanceTo(if (forward) link.start else link.end)
                val step = approach + link.cost()
                relax(destination, current, gScore[current] + step, goal, gScore, cameFrom, cameViaLink, link, open)
            }
        }
        return null
    }

    private fun relax(
        neighbour: Int,
        from: Int,
        tentative: Float,
        goal: Vec3,
        gScore: FloatArray,
        cameFrom: IntArray,
        cameViaLink: Array<OffMeshLink?>,
        viaLink: OffMeshLink?,
        open: java.util.PriorityQueue<Pair<Float, Int>>,
    ) {
        if (tentative < gScore[neighbour]) {
            gScore[neighbour] = tentative
            cameFrom[neighbour] = from
            cameViaLink[neighbour] = viaLink
            open.add(tentative + heuristic(neighbour, goal) to neighbour)
        }
    }

    private fun heuristic(
        triangle: Int,
        goal: Vec3,
    ): Float {
        // Admissible only if area costs are >= the minimum multiplier; scale
        // by the global minimum so A* stays optimal with cheap roads.
        var minCost = Float.POSITIVE_INFINITY
        for (cost in areaCosts) minCost = min(minCost, cost)
        return mesh.triangles[triangle].centroid().distanceTo(goal) * min(minCost, 1f)
    }

    /**
     * The funnel algorithm (Mononen's string pulling): maintain a wedge
     * (apex, left, right); tighten it portal by portal; when a portal vertex
     * crosses the opposite edge, that vertex becomes a path corner and the
     * scan restarts from its portal. Works in XZ; Y interpolates from the
     * portal vertices so paths follow ramps and stairs.
     */
    public fun stringPull(
        start: Vec3,
        goal: Vec3,
        portals: List<NavPortal>,
    ): List<Vec3> {
        val points = mutableListOf(start)
        if (portals.isEmpty()) {
            if (goal != start) points.add(goal)
            return points
        }
        var apex = start
        var left = portals[0].left
        var right = portals[0].right
        var apexIndex = 0
        var leftIndex = 0
        var rightIndex = 0
        var i = 1

        // Virtual final portal at the goal.
        fun portalAt(index: Int): Pair<Vec3, Vec3> =
            if (index < portals.size) {
                portals[index].left to portals[index].right
            } else {
                goal to goal
            }
        while (i <= portals.size) {
            val (portalLeft, portalRight) = portalAt(i)
            // Tighten right side.
            if (triangleArea2(apex, right, portalRight) <= 0f) {
                if (samePoint(apex, right) || triangleArea2(apex, left, portalRight) > 0f) {
                    right = portalRight
                    rightIndex = i
                } else {
                    // Left vertex becomes a corner.
                    points.add(left)
                    apex = left
                    apexIndex = leftIndex
                    left = apex
                    right = apex
                    leftIndex = apexIndex
                    rightIndex = apexIndex
                    i = apexIndex + 1
                    continue
                }
            }
            // Tighten left side.
            if (triangleArea2(apex, left, portalLeft) >= 0f) {
                if (samePoint(apex, left) || triangleArea2(apex, right, portalLeft) < 0f) {
                    left = portalLeft
                    leftIndex = i
                } else {
                    points.add(right)
                    apex = right
                    apexIndex = rightIndex
                    left = apex
                    right = apex
                    leftIndex = apexIndex
                    rightIndex = apexIndex
                    i = apexIndex + 1
                    continue
                }
            }
            i++
        }
        if (!samePoint(points.last(), goal)) points.add(goal)
        return points
    }

    /** Signed doubled area in XZ; >0 when c is left of a->b (Y-up, right-handed). */
    private fun triangleArea2(
        a: Vec3,
        b: Vec3,
        c: Vec3,
    ): Float = (b.x - a.x) * (c.z - a.z) - (c.x - a.x) * (b.z - a.z)

    private fun samePoint(
        a: Vec3,
        b: Vec3,
    ): Boolean = abs(a.x - b.x) < 1e-6f && abs(a.z - b.z) < 1e-6f

    /**
     * Closest point on the mesh surface to [point] (XZ projection, Y from
     * barycentric interpolation). Used to snap agents that physics pushed
     * off-mesh back to walkable ground.
     */
    public fun closestPointOnMesh(point: Vec3): Vec3 {
        var best: Vec3? = null
        var bestDistance = Float.POSITIVE_INFINITY
        for (triangle in mesh.triangles) {
            val candidate = closestPointOnTriangleXZ(point, triangle)
            val distance = candidate.distanceTo(point)
            if (distance < bestDistance) {
                bestDistance = distance
                best = candidate
            }
        }
        return best ?: point
    }

    private fun closestPointOnTriangleXZ(
        point: Vec3,
        triangle: NavTriangle,
    ): Vec3 {
        // Barycentric coordinates in XZ, clamped into the triangle.
        val a = triangle.a
        val b = triangle.b
        val c = triangle.c
        val v0x = b.x - a.x
        val v0z = b.z - a.z
        val v1x = c.x - a.x
        val v1z = c.z - a.z
        val v2x = point.x - a.x
        val v2z = point.z - a.z
        val denom = v0x * v1z - v1x * v0z
        if (abs(denom) < 1e-12f) return triangle.centroid()
        var u = (v2x * v1z - v1x * v2z) / denom
        var v = (v0x * v2z - v2x * v0z) / denom
        u = u.coerceIn(0f, 1f)
        v = v.coerceIn(0f, 1f - u)
        val w = 1f - u - v
        return Vec3(
            a.x * w + b.x * u + c.x * v,
            a.y * w + b.y * u + c.y * v,
            a.z * w + b.z * u + c.z * v,
        )
    }

    /** True when the straight XZ segment stays inside unblocked triangles. */
    public fun hasLineOfSight(
        from: Vec3,
        to: Vec3,
        samples: Int = 32,
    ): Boolean {
        require(samples >= 1) { "samples must be >= 1" }
        for (i in 0..samples) {
            val t = i.toFloat() / samples
            val point = from.lerp(to, t)
            val triangle = mesh.locate(point)
            if (blocked[triangle]) return false
            if (!mesh.triangles[triangle].containsXZ(point)) return false
        }
        return true
    }

    /**
     * Random reachable point within [radius] of [center]: rejection-samples
     * the disc with the caller's seeded RNG and snaps to the mesh. Returns
     * null after [attempts] failures (isolated island, tiny mesh).
     */
    public fun randomPointAround(
        center: Vec3,
        radius: Float,
        rng: DeterministicRng,
        attempts: Int = 16,
    ): Vec3? {
        require(radius > 0f && attempts >= 1) { "invalid radius/attempts" }
        repeat(attempts) {
            val angle = rng.nextFloat() * 6.2831855f
            val distance = radius * sqrt(rng.nextFloat())
            val candidate =
                Vec3(
                    center.x + kotlin.math.cos(angle) * distance,
                    center.y,
                    center.z + kotlin.math.sin(angle) * distance,
                )
            val snapped = closestPointOnMesh(candidate)
            if (snapped.distanceTo(candidate) < 0.5f && !blocked[mesh.locate(snapped)]) {
                return snapped
            }
        }
        return null
    }

    /** Total walkable area (sum of unblocked triangle areas). */
    public fun walkableArea(): Float {
        var total = 0f
        for (i in 0 until triangleCount) {
            if (!blocked[i]) total += mesh.triangles[i].area()
        }
        return total
    }

    /** Reachability check without building the full path. */
    public fun isReachable(
        start: Vec3,
        goal: Vec3,
    ): Boolean = findPath(start, goal).found

    public companion object {
        /**
         * Builds a grid navmesh over a height function: two triangles per
         * cell, skipping cells whose slope exceeds [maxSlopeRadians]. This is
         * the bridge from terrain (physics heightfield or procedural) to AI
         * navigation in the flagship worlds.
         */
        public fun fromHeightGrid(
            cellsX: Int,
            cellsZ: Int,
            cellSize: Float,
            originX: Float = 0f,
            originZ: Float = 0f,
            maxSlopeRadians: Float = 0.785f,
            heightAt: (Float, Float) -> Float,
        ): FunnelPathfinder {
            require(cellsX >= 1 && cellsZ >= 1 && cellSize > 0f) { "invalid grid" }

            fun vertex(
                i: Int,
                j: Int,
            ): Vec3 {
                val x = originX + i * cellSize
                val z = originZ + j * cellSize
                return Vec3(x, heightAt(x, z), z)
            }
            val triangles = mutableListOf<NavTriangle>()
            val maxRise = kotlin.math.tan(maxSlopeRadians) * cellSize
            for (j in 0 until cellsZ) {
                for (i in 0 until cellsX) {
                    val a = vertex(i, j)
                    val b = vertex(i + 1, j)
                    val c = vertex(i, j + 1)
                    val d = vertex(i + 1, j + 1)
                    val heights = listOf(a.y, b.y, c.y, d.y)
                    if (heights.max() - heights.min() > maxRise * 1.5f) continue
                    triangles.add(NavTriangle(a, b, d))
                    triangles.add(NavTriangle(a, d, c))
                }
            }
            require(triangles.isNotEmpty()) { "height grid produced no walkable triangles" }
            return FunnelPathfinder(NavMesh(triangles))
        }

        /**
         * Flat rectangular navmesh with square cells, handy for arenas and
         * tests. [depth] must equal cellsZ * (width / cellsX).
         */
        public fun flatRectangle(
            width: Float,
            depth: Float,
            cellsX: Int = 8,
            cellsZ: Int = 8,
        ): FunnelPathfinder {
            require(width > 0f && depth > 0f) { "rectangle must be positive" }
            val cellSize = width / cellsX
            require(abs(depth - cellsZ * cellSize) < 1e-3f) {
                "depth $depth does not match $cellsZ square cells of $cellSize"
            }
            return fromHeightGrid(cellsX, cellsZ, cellSize) { _, _ -> 0f }
        }
    }
}
