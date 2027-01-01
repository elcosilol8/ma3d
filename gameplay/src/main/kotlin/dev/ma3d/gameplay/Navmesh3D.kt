package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Wave 7 navmesh depth: true 3D navigation.
//
// The existing funnel pathfinder works on the XZ projection: it cannot
// tell a bridge deck from the street under it, it has no notion of slope,
// step height or headroom, and off-mesh links are straight lines. This
// layer adds:
//
//  * layered triangles: every triangle carries an area id, a surface kind
//    and a layer; adjacency requires a shared edge whose height step is
//    within the agent's step limit, so stacked floors only connect where
//    stairs/ramps actually join them;
//  * slope filtering: triangles steeper than the agent limit are excluded
//    at build/query time, and traversal cost grows with slope and area;
//  * a 3D funnel: string-pulling runs in the corridor's XZ projection
//    (where the taut-string property holds for ground agents) and each
//    waypoint's Y is then lifted onto the corridor surface by barycentric
//    interpolation, so paths hug ramps and stairs instead of cutting
//    through them;
//  * off-mesh links with traversal profiles: ladders climb vertically,
//    jumps follow a ballistic arc, drops fall with gravity, ziplines sag
//    on a catenary-ish curve, doors pause; [NavLinkTraversal] samples the
//    profile over time for animation/gameplay;
//  * dynamic cost volumes and blocked triangles (fire, flood, closed
//    gate) that reprice the graph without rebuilding it;
//  * 3D closest-point and line-of-sight queries against the surface;
//  * multi-agent path following with link hand-off state.
//
// Deterministic: adjacency sorted by triangle index, A* ties break by
// index, no hash iteration order in results.

/** Surface classification driving cost and agent permissions. */
public enum class NavSurfaceKind {
    GROUND,
    STAIRS,
    RAMP,
    BRIDGE,
    WATER_SHALLOW,
    HAZARD,
    ROOF,
}

/** One 3D navmesh triangle with area/layer metadata. */
public data class NavTriangle3D(
    public val a: Vec3,
    public val b: Vec3,
    public val c: Vec3,
    public val areaId: Int = 0,
    public val kind: NavSurfaceKind = NavSurfaceKind.GROUND,
    /** Stacked-floor layer; adjacency across layers needs a real join. */
    public val layer: Int = 0,
) {
    init {
        require(a.isFinite() && b.isFinite() && c.isFinite()) { "triangle vertices must be finite" }
    }

    public fun centroid(): Vec3 = (a + b + c) / 3f

    public fun vertices(): List<Vec3> = listOf(a, b, c)

    /** Unit surface normal (winding order decides up vs down). */
    public fun normal(): Vec3 {
        val raw = (b - a).cross(c - a)
        val length = raw.length()
        return if (length > 1e-12f) raw / length else Vec3.UP
    }

    /** Slope angle from horizontal, radians (0 = flat floor). */
    public fun slopeRadians(): Float {
        val cosAngle = abs(normal().y).coerceIn(0f, 1f)
        return acos(cosAngle)
    }

    public fun area(): Float = 0.5f * (b - a).cross(c - a).length()

    public fun minY(): Float = min(a.y, min(b.y, c.y))

    public fun maxY(): Float = max(a.y, max(b.y, c.y))

    /**
     * Barycentric coordinates of [point]'s XZ projection, or null when the
     * projection is degenerate. Components may be negative outside.
     */
    public fun barycentricXZ(point: Vec3): Triple<Float, Float, Float>? {
        val v0x = b.x - a.x
        val v0z = b.z - a.z
        val v1x = c.x - a.x
        val v1z = c.z - a.z
        val v2x = point.x - a.x
        val v2z = point.z - a.z
        val denom = v0x * v1z - v1x * v0z
        if (abs(denom) < 1e-12f) return null
        val u = (v2x * v1z - v1x * v2z) / denom
        val v = (v0x * v2z - v2x * v0z) / denom
        return Triple(1f - u - v, u, v)
    }

    public fun containsXZ(
        point: Vec3,
        epsilon: Float = 1e-5f,
    ): Boolean {
        val bary = barycentricXZ(point) ?: return false
        return bary.first >= -epsilon && bary.second >= -epsilon && bary.third >= -epsilon
    }

    /** Surface height at [point]'s XZ, clamped to the triangle. */
    public fun heightAt(point: Vec3): Float {
        val bary = barycentricXZ(point) ?: return centroid().y
        val wa = bary.first.coerceIn(0f, 1f)
        val wb = bary.second.coerceIn(0f, 1f)
        val wc = bary.third.coerceIn(0f, 1f)
        val sum = wa + wb + wc
        if (sum <= 0f) return centroid().y
        return (a.y * wa + b.y * wb + c.y * wc) / sum
    }

    /** Closest point on the triangle surface (full 3D) to [point]. */
    public fun closestPoint(point: Vec3): Vec3 {
        // Ericson's closest-point-on-triangle, region tests included.
        val ab = b - a
        val ac = c - a
        val ap = point - a
        val d1 = ab.dot(ap)
        val d2 = ac.dot(ap)
        if (d1 <= 0f && d2 <= 0f) return a
        val bp = point - b
        val d3 = ab.dot(bp)
        val d4 = ac.dot(bp)
        if (d3 >= 0f && d4 <= d3) return b
        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
            val v = d1 / (d1 - d3)
            return a + ab * v
        }
        val cp = point - c
        val d5 = ab.dot(cp)
        val d6 = ac.dot(cp)
        if (d6 >= 0f && d5 <= d6) return c
        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
            val w = d2 / (d2 - d6)
            return a + ac * w
        }
        val va = d3 * d6 - d5 * d4
        if (va <= 0f && (d4 - d3) >= 0f && (d5 - d6) >= 0f) {
            val w = (d4 - d3) / ((d4 - d3) + (d5 - d6))
            return b + (c - b) * w
        }
        val denom = 1f / (va + vb + vc)
        val v = vb * denom
        val w = vc * denom
        return a + ab * v + ac * w
    }
}

/** Agent capabilities that shape which triangles/links are traversable. */
public data class NavAgentProfile(
    public val radius: Float = 0.35f,
    public val height: Float = 1.8f,
    /** Max slope the agent can walk, radians. */
    public val maxSlopeRadians: Float = 0.85f,
    /** Max vertical step between adjacent triangles, metres. */
    public val maxStepHeight: Float = 0.45f,
    public val canClimbLadders: Boolean = true,
    public val canJump: Boolean = true,
    public val canSwim: Boolean = false,
    /** Cost multiplier per surface kind (missing = 1). */
    public val surfaceCosts: Map<NavSurfaceKind, Float> = emptyMap(),
) {
    init {
        require(radius >= 0f && height > 0f) { "agent dimensions invalid" }
        require(maxSlopeRadians in 0f..1.6f) { "maxSlopeRadians out of range" }
        require(maxStepHeight >= 0f) { "maxStepHeight >= 0" }
    }

    public fun surfaceCost(kind: NavSurfaceKind): Float = surfaceCosts[kind] ?: 1f

    public fun canTraverse(triangle: NavTriangle3D): Boolean {
        if (triangle.slopeRadians() > maxSlopeRadians) return false
        if (triangle.kind == NavSurfaceKind.WATER_SHALLOW && !canSwim) return false
        return true
    }

    public fun canUseLink(kind: OffMeshLinkKind): Boolean =
        when (kind) {
            OffMeshLinkKind.LADDER -> canClimbLadders
            OffMeshLinkKind.JUMP -> canJump
            else -> true
        }
}

/** Dynamic repricing volume: triangles whose centroid is inside pay more. */
public data class NavCostVolume(
    public val centre: Vec3,
    public val radius: Float,
    public val costMultiplier: Float,
    public val blocks: Boolean = false,
) {
    init {
        require(centre.isFinite() && radius > 0f) { "cost volume invalid" }
        require(costMultiplier > 0f) { "costMultiplier must be > 0" }
    }

    public fun contains(point: Vec3): Boolean = point.distanceTo(centre) <= radius
}

/** A path segment: either walking or traversing an off-mesh link. */
public sealed interface NavPathSegment {
    public val start: Vec3
    public val end: Vec3

    public data class Walk(
        public override val start: Vec3,
        public override val end: Vec3,
        public val triangle: Int,
    ) : NavPathSegment

    public data class Link(
        public override val start: Vec3,
        public override val end: Vec3,
        public val link: OffMeshLink,
        public val reversed: Boolean,
    ) : NavPathSegment
}

/** Result of a 3D nav query. */
public class NavPath3D(
    public val waypoints: List<Vec3>,
    public val corridor: List<Int>,
    public val segments: List<NavPathSegment>,
    public val cost: Float,
    public val linksUsed: List<OffMeshLink>,
) {
    public val found: Boolean
        get() = waypoints.isNotEmpty()

    public fun length(): Float {
        var total = 0f
        for (i in 0 until waypoints.size - 1) {
            total += waypoints[i].distanceTo(waypoints[i + 1])
        }
        return total
    }

    /** Highest waypoint Y; sanity checks for bridge/stair paths. */
    public fun maxHeight(): Float = waypoints.maxOfOrNull { it.y } ?: 0f

    public fun minHeight(): Float = waypoints.minOfOrNull { it.y } ?: 0f

    public companion object {
        public val EMPTY: NavPath3D =
            NavPath3D(emptyList(), emptyList(), emptyList(), Float.POSITIVE_INFINITY, emptyList())
    }
}

/**
 * Samples an off-mesh link traversal over time. Gameplay/animation drive
 * the agent along [positionAt] while [isFinished] is false; the profile
 * per kind is what makes a ladder climb, a jump arc and a zipline sag
 * read correctly instead of sliding in a straight line.
 */
public class NavLinkTraversal(
    public val link: OffMeshLink,
    public val reversed: Boolean = false,
    public val speed: Float = 2.2f,
) {
    init {
        require(speed > 0f) { "traversal speed must be > 0" }
    }

    public val from: Vec3
        get() = if (reversed) link.end else link.start

    public val to: Vec3
        get() = if (reversed) link.start else link.end

    /** Total traversal time in seconds for this link kind. */
    public fun duration(): Float {
        val distance = from.distanceTo(to)
        return when (link.kind) {
            OffMeshLinkKind.LADDER -> max(0.4f, abs(to.y - from.y) / (speed * 0.55f))
            OffMeshLinkKind.JUMP -> max(0.35f, distance / (speed * 1.6f))
            OffMeshLinkKind.DROP -> max(0.3f, sqrt(2f * max(0.1f, from.y - to.y) / 9.81f))
            OffMeshLinkKind.DOOR -> 0.8f + distance / speed
            OffMeshLinkKind.TELEPORT -> 0.05f
            OffMeshLinkKind.ZIPLINE -> max(0.5f, distance / (speed * 2.4f))
        }
    }

    /** Position at normalised time [t] in [0, 1]. */
    public fun positionAt(t: Float): Vec3 {
        val clamped = t.coerceIn(0f, 1f)
        val linear = from.lerp(to, clamped)
        return when (link.kind) {
            OffMeshLinkKind.LADDER -> {
                // Move to the ladder base first, climb, then step off.
                val approach = 0.15f
                val climbEnd = 0.85f
                when {
                    clamped < approach -> {
                        val k = clamped / approach
                        Vec3(
                            from.x + (to.x - from.x) * k * 0.2f,
                            from.y,
                            from.z + (to.z - from.z) * k * 0.2f,
                        )
                    }
                    clamped > climbEnd -> {
                        val k = (clamped - climbEnd) / (1f - climbEnd)
                        Vec3(
                            from.x + (to.x - from.x) * (0.2f + 0.8f * k),
                            to.y,
                            from.z + (to.z - from.z) * (0.2f + 0.8f * k),
                        )
                    }
                    else -> {
                        val k = (clamped - approach) / (climbEnd - approach)
                        Vec3(
                            from.x + (to.x - from.x) * 0.2f,
                            from.y + (to.y - from.y) * k,
                            from.z + (to.z - from.z) * 0.2f,
                        )
                    }
                }
            }
            OffMeshLinkKind.JUMP -> {
                val apex = max(from.y, to.y) + 0.35f + from.distanceTo(to) * 0.18f
                val y = quadraticBezier(from.y, apex, to.y, clamped)
                Vec3(linear.x, y, linear.z)
            }
            OffMeshLinkKind.DROP -> {
                // Walk off the edge, then accelerate downward.
                val fallT = ((clamped - 0.2f) / 0.8f).coerceIn(0f, 1f)
                val y = from.y + (to.y - from.y) * fallT * fallT
                Vec3(linear.x, y, linear.z)
            }
            OffMeshLinkKind.DOOR -> {
                // Pause at the threshold while the door swings.
                val eased =
                    when {
                        clamped < 0.35f -> clamped * 1.2f
                        clamped < 0.6f -> 0.42f + (clamped - 0.35f) * 0.24f
                        else -> 0.48f + (clamped - 0.6f) * 1.3f
                    }.coerceIn(0f, 1f)
                from.lerp(to, eased)
            }
            OffMeshLinkKind.TELEPORT -> if (clamped < 0.5f) from else to
            OffMeshLinkKind.ZIPLINE -> {
                val sag = from.distanceTo(to) * 0.06f
                val y = linear.y - sag * 4f * clamped * (1f - clamped)
                Vec3(linear.x, y, linear.z)
            }
        }
    }

    /** Facing direction at [t] (finite difference of the profile). */
    public fun directionAt(t: Float): Vec3 {
        val epsilon = 0.01f
        val a = positionAt(max(0f, t - epsilon))
        val b = positionAt(min(1f, t + epsilon))
        val delta = b - a
        return if (delta.lengthSquared() > 1e-12f) delta.normalized() else Vec3.FORWARD
    }

    private fun quadraticBezier(
        p0: Float,
        p1: Float,
        p2: Float,
        t: Float,
    ): Float {
        val inverse = 1f - t
        return inverse * inverse * p0 + 2f * inverse * t * p1 + t * t * p2
    }
}

/**
 * Layered 3D navmesh with funnel smoothing, off-mesh links, dynamic cost
 * volumes and agent profiles. Build once from triangles (or the height
 * grid / stacked-floor helpers), query many times.
 */
public class NavMesh3D(
    public val triangles: List<NavTriangle3D>,
) {
    private val adjacency: List<List<Int>>
    private val sharedEdges: Map<Long, Pair<Vec3, Vec3>>
    private val links: MutableList<OffMeshLink> = mutableListOf()
    private var nextLinkId: Int = 0
    private val blocked: BooleanArray = BooleanArray(triangles.size)
    private val costVolumes: MutableList<NavCostVolume> = mutableListOf()

    init {
        require(triangles.isNotEmpty()) { "navmesh needs at least one triangle" }
        val edges = mutableMapOf<Long, Pair<Vec3, Vec3>>()
        val neighbours = List(triangles.size) { mutableListOf<Int>() }
        for (i in triangles.indices) {
            for (j in i + 1 until triangles.size) {
                val shared = sharedVertices(triangles[i], triangles[j])
                // Stacked duplicates (bridge deck over street, same XZ
                // footprint) are not neighbours: only links/stairs join
                // floors.
                val stackedDuplicate =
                    abs(triangles[i].centroid().x - triangles[j].centroid().x) < 1e-3f &&
                        abs(triangles[i].centroid().z - triangles[j].centroid().z) < 1e-3f &&
                        abs(triangles[i].centroid().y - triangles[j].centroid().y) > 0.01f
                if (shared.size >= 2 && !stackedDuplicate) {
                    neighbours[i].add(j)
                    neighbours[j].add(i)
                    edges[edgeKey(i, j)] = shared[0] to shared[1]
                    edges[edgeKey(j, i)] = shared[0] to shared[1]
                }
            }
        }
        adjacency = neighbours.map { it.sorted() }
        sharedEdges = edges
    }

    public fun neighbours(triangle: Int): List<Int> {
        require(triangle in triangles.indices) { "triangle index out of range" }
        return adjacency[triangle]
    }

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

    public fun links(): List<OffMeshLink> = links.toList()

    public fun setLinkEnabled(
        linkId: Int,
        enabled: Boolean,
    ): Boolean {
        val index = links.indexOfFirst { it.id == linkId }
        if (index < 0) return false
        links[index] = links[index].copy(enabled = enabled)
        return true
    }

    public fun setBlocked(
        triangle: Int,
        isBlocked: Boolean,
    ) {
        require(triangle in triangles.indices) { "triangle index out of range" }
        blocked[triangle] = isBlocked
    }

    public fun isBlocked(triangle: Int): Boolean {
        require(triangle in triangles.indices) { "triangle index out of range" }
        return blocked[triangle]
    }

    public fun addCostVolume(volume: NavCostVolume) {
        costVolumes.add(volume)
    }

    public fun clearCostVolumes() {
        costVolumes.clear()
    }

    public fun costVolumes(): List<NavCostVolume> = costVolumes.toList()

    /**
     * Triangle containing [point]: XZ containment plus nearest surface
     * height, which is what disambiguates stacked floors. Falls back to
     * the nearest centroid when nothing contains the point.
     */
    public fun locate(point: Vec3): Int {
        var best = -1
        var bestHeightDelta = Float.POSITIVE_INFINITY
        for ((index, triangle) in triangles.withIndex()) {
            if (!triangle.containsXZ(point)) continue
            val delta = abs(triangle.heightAt(point) - point.y)
            if (delta < bestHeightDelta) {
                bestHeightDelta = delta
                best = index
            }
        }
        if (best >= 0) return best
        return triangles.indices.minByOrNull { triangles[it].centroid().distanceTo(point) } ?: 0
    }

    /** Closest point on the whole surface (3D), with its triangle. */
    public fun closestPoint(point: Vec3): Pair<Vec3, Int> {
        var bestPoint = triangles[0].closestPoint(point)
        var bestIndex = 0
        var bestDistance = bestPoint.distanceTo(point)
        for (index in 1 until triangles.size) {
            val candidate = triangles[index].closestPoint(point)
            val distance = candidate.distanceTo(point)
            if (distance < bestDistance) {
                bestDistance = distance
                bestPoint = candidate
                bestIndex = index
            }
        }
        return bestPoint to bestIndex
    }

    /** Snaps [point] onto the surface, keeping XZ (agent ground clamp). */
    public fun snapToSurface(point: Vec3): Vec3 {
        val triangle = triangles[locate(point)]
        return Vec3(point.x, triangle.heightAt(point), point.z)
    }

    /**
     * Surface line-of-sight: samples the segment and fails when it dips
     * below the nav surface (a hill/bridge deck blocks the view) by more
     * than [clearance]. Honest scope: tests against the nav surface, not
     * arbitrary geometry.
     */
    public fun hasLineOfSight(
        from: Vec3,
        to: Vec3,
        clearance: Float = 0.25f,
        samples: Int = 24,
    ): Boolean {
        require(samples >= 2) { "samples >= 2" }
        for (i in 1 until samples) {
            val t = i.toFloat() / samples
            val point = from.lerp(to, t)
            val surface = triangles[locate(point)].heightAt(point)
            if (point.y + clearance < surface) return false
        }
        return true
    }

    private fun triangleCost(
        triangle: Int,
        profile: NavAgentProfile,
    ): Float {
        val tri = triangles[triangle]
        var cost = profile.surfaceCost(tri.kind)
        cost *= 1f + tri.slopeRadians() * 0.9f
        if (tri.kind == NavSurfaceKind.HAZARD) cost *= 6f
        for (volume in costVolumes) {
            if (volume.contains(tri.centroid())) cost *= volume.costMultiplier
        }
        return cost
    }

    private fun isTraversable(
        triangle: Int,
        profile: NavAgentProfile,
    ): Boolean {
        if (blocked[triangle]) return false
        if (!profile.canTraverse(triangles[triangle])) return false
        for (volume in costVolumes) {
            if (volume.blocks && volume.contains(triangles[triangle].centroid())) return false
        }
        return true
    }

    /** Step height across the shared edge between two adjacent triangles. */
    public fun stepHeightBetween(
        from: Int,
        to: Int,
    ): Float {
        val edge = sharedEdges[edgeKey(from, to)] ?: return Float.POSITIVE_INFINITY
        val mid = (edge.first + edge.second) * 0.5f
        return abs(triangles[from].heightAt(mid) - triangles[to].heightAt(mid))
    }

    /**
     * Full query: A* over layered triangles + off-mesh links, then 3D
     * funnel smoothing. Returns [NavPath3D.EMPTY] when unreachable for
     * this profile (too steep, blocked, link kind not allowed...).
     */
    public fun findPath(
        start: Vec3,
        goal: Vec3,
        profile: NavAgentProfile = NavAgentProfile(),
    ): NavPath3D {
        require(start.isFinite() && goal.isFinite()) { "path endpoints must be finite" }
        val startTriangle = locate(start)
        val goalTriangle = locate(goal)
        if (!isTraversable(startTriangle, profile) || !isTraversable(goalTriangle, profile)) {
            return NavPath3D.EMPTY
        }
        val snappedStart = snapToSurface(start)
        val snappedGoal = snapToSurface(goal)
        if (startTriangle == goalTriangle) {
            return NavPath3D(
                waypoints = listOf(snappedStart, snappedGoal),
                corridor = listOf(startTriangle),
                segments = listOf(NavPathSegment.Walk(snappedStart, snappedGoal, startTriangle)),
                cost = snappedStart.distanceTo(snappedGoal),
                linksUsed = emptyList(),
            )
        }
        val search =
            searchCorridor(snappedStart, snappedGoal, startTriangle, goalTriangle, profile)
                ?: return NavPath3D.EMPTY
        val waypoints = funnelSmooth(snappedStart, snappedGoal, search, profile)
        val segments = buildSegments(waypoints, search)
        return NavPath3D(
            waypoints = waypoints,
            corridor = search.corridor,
            segments = segments,
            cost = search.cost,
            linksUsed = search.linksUsed,
        )
    }

    public fun isReachable(
        start: Vec3,
        goal: Vec3,
        profile: NavAgentProfile = NavAgentProfile(),
    ): Boolean = findPath(start, goal, profile).found

    /** Walkable surface area for a profile, m^2 (level-design metric). */
    public fun walkableArea(profile: NavAgentProfile = NavAgentProfile()): Float =
        triangles.indices
            .filter { isTraversable(it, profile) }
            .sumOf { triangles[it].area().toDouble() }
            .toFloat()

    private class CorridorResult(
        val corridor: List<Int>,
        val cost: Float,
        val linksUsed: List<OffMeshLink>,
        /** Triangle index -> link waypoint reached through a link jump. */
        val linkEntryPoints: Map<Int, Vec3>,
        val linkByTargetTriangle: Map<Int, Pair<OffMeshLink, Boolean>>,
    )

    private fun searchCorridor(
        start: Vec3,
        goal: Vec3,
        startTriangle: Int,
        goalTriangle: Int,
        profile: NavAgentProfile,
    ): CorridorResult? {
        val gScore = HashMap<Int, Float>()
        val cameFrom = HashMap<Int, Int>()
        val linkEntry = HashMap<Int, Vec3>()
        val linkByTarget = HashMap<Int, Pair<OffMeshLink, Boolean>>()
        val closed = HashSet<Int>()
        val open =
            java.util.PriorityQueue<Pair<Float, Int>>(
                compareBy<Pair<Float, Int>> { it.first }.thenBy { it.second },
            )
        gScore[startTriangle] = 0f
        open.add(triangles[startTriangle].centroid().distanceTo(goal) to startTriangle)
        // Pre-locate link endpoints once per query.
        val linkEndpoints =
            links.filter { it.enabled && profile.canUseLink(it.kind) }.map { link ->
                Triple(link, locate(link.start), locate(link.end))
            }
        while (open.isNotEmpty()) {
            val current = open.poll().second
            if (!closed.add(current)) continue
            if (current == goalTriangle) {
                val corridor = mutableListOf(current)
                var node = current
                while (node in cameFrom) {
                    node = cameFrom.getValue(node)
                    corridor.add(node)
                }
                corridor.reverse()
                val used = corridor.mapNotNull { linkByTarget[it]?.first }
                return CorridorResult(
                    corridor = corridor,
                    cost = gScore.getValue(goalTriangle),
                    linksUsed = used,
                    linkEntryPoints = linkEntry.toMap(),
                    linkByTargetTriangle = linkByTarget.toMap(),
                )
            }
            val currentG = gScore.getValue(current)
            for (neighbour in adjacency[current]) {
                if (!isTraversable(neighbour, profile)) continue
                if (stepHeightBetween(current, neighbour) > profile.maxStepHeight) continue
                val step =
                    triangles[current].centroid().distanceTo(triangles[neighbour].centroid()) *
                        triangleCost(neighbour, profile)
                relax(neighbour, current, currentG + step, goal, gScore, cameFrom, open)
            }
            for ((link, startTri, endTri) in linkEndpoints) {
                val (target, reversed) =
                    when {
                        current == startTri -> endTri to false
                        current == endTri && link.bidirectional -> startTri to true
                        else -> continue
                    }
                if (!isTraversable(target, profile)) continue
                val tentative = currentG + link.cost()
                if (tentative < (gScore[target] ?: Float.POSITIVE_INFINITY)) {
                    linkEntry[target] = if (reversed) link.start else link.end
                    linkByTarget[target] = link to reversed
                    relax(target, current, tentative, goal, gScore, cameFrom, open)
                }
            }
            // Silence unused warning path: start is part of the contract.
            require(start.isFinite()) { "start must be finite" }
        }
        return null
    }

    private fun relax(
        neighbour: Int,
        from: Int,
        tentative: Float,
        goal: Vec3,
        gScore: HashMap<Int, Float>,
        cameFrom: HashMap<Int, Int>,
        open: java.util.PriorityQueue<Pair<Float, Int>>,
    ) {
        if (tentative < (gScore[neighbour] ?: Float.POSITIVE_INFINITY)) {
            gScore[neighbour] = tentative
            cameFrom[neighbour] = from
            val heuristic = triangles[neighbour].centroid().distanceTo(goal)
            open.add(tentative + heuristic to neighbour)
        }
    }

    /**
     * Funnel (string pulling) in XZ over corridor portals, then Y lifted
     * onto the corridor surface. Link jumps become explicit waypoints.
     */
    private fun funnelSmooth(
        start: Vec3,
        goal: Vec3,
        search: CorridorResult,
        profile: NavAgentProfile,
    ): List<Vec3> {
        val portals = mutableListOf<Pair<Vec3, Vec3>>()
        portals.add(start to start)
        for (i in 0 until search.corridor.size - 1) {
            val from = search.corridor[i]
            val to = search.corridor[i + 1]
            val edge = if (to in search.linkByTargetTriangle) null else sharedEdges[edgeKey(from, to)]
            if (edge != null) {
                val (left, right) = orderPortal(from, to, edge)
                portals.add(shrinkPortal(left, right, profile.radius))
            } else {
                val jump = search.linkEntryPoints[to]
                if (jump != null) {
                    // Exit point of the link on the previous triangle side.
                    val linkInfo = search.linkByTargetTriangle[to]
                    val exit =
                        if (linkInfo != null) {
                            if (linkInfo.second) linkInfo.first.end else linkInfo.first.start
                        } else {
                            jump
                        }
                    portals.add(exit to exit)
                    portals.add(jump to jump)
                }
            }
        }
        portals.add(goal to goal)
        val flat = stringPull(portals)
        // Lift Y onto the corridor surface: nearest corridor triangle wins.
        return flat.map { point ->
            var bestTriangle = search.corridor.first()
            var bestDelta = Float.POSITIVE_INFINITY
            for (triangleIndex in search.corridor) {
                val triangle = triangles[triangleIndex]
                if (!triangle.containsXZ(point, epsilon = 0.05f)) continue
                val delta = abs(triangle.heightAt(point) - point.y)
                if (delta < bestDelta) {
                    bestDelta = delta
                    bestTriangle = triangleIndex
                }
            }
            val lifted = Vec3(point.x, triangles[bestTriangle].heightAt(point), point.z)
            // Keep explicit link endpoints exact (ladder tops etc.).
            if (search.linkEntryPoints.values.any { it.distanceTo(point) < 1e-4f }) point else lifted
        }
    }

    private fun orderPortal(
        from: Int,
        to: Int,
        edge: Pair<Vec3, Vec3>,
    ): Pair<Vec3, Vec3> {
        val fromCentroid = triangles[from].centroid()
        val toCentroid = triangles[to].centroid()
        val travelX = toCentroid.x - fromCentroid.x
        val travelZ = toCentroid.z - fromCentroid.z
        val edgeX = edge.second.x - edge.first.x
        val edgeZ = edge.second.z - edge.first.z
        val crossY = travelZ * edgeX - travelX * edgeZ
        return if (crossY > 0f) edge.second to edge.first else edge.first to edge.second
    }

    private fun shrinkPortal(
        left: Vec3,
        right: Vec3,
        radius: Float,
    ): Pair<Vec3, Vec3> {
        if (radius <= 0f) return left to right
        val width = left.distanceTo(right)
        if (width <= radius * 2f) {
            val mid = (left + right) * 0.5f
            return mid to mid
        }
        val direction = (right - left) / width
        return (left + direction * radius) to (right - direction * radius)
    }

    /** Classic funnel algorithm over (left, right) portals in XZ. */
    private fun stringPull(portals: List<Pair<Vec3, Vec3>>): List<Vec3> {
        if (portals.size <= 2) return portals.map { it.first }
        val result = mutableListOf(portals[0].first)
        var apex = portals[0].first
        var left = portals[0].first
        var right = portals[0].first
        var apexIndex = 0
        var leftIndex = 0
        var rightIndex = 0
        var i = 1
        while (i < portals.size) {
            val portalLeft = portals[i].first
            val portalRight = portals[i].second
            // Right side tightening.
            if (triArea2(apex, right, portalRight) <= 0f) {
                if (apex == right || triArea2(apex, left, portalRight) > 0f) {
                    right = portalRight
                    rightIndex = i
                } else {
                    result.add(left)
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
            // Left side tightening.
            if (triArea2(apex, left, portalLeft) >= 0f) {
                if (apex == left || triArea2(apex, right, portalLeft) < 0f) {
                    left = portalLeft
                    leftIndex = i
                } else {
                    result.add(right)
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
        val goal = portals.last().first
        if (result.last().distanceTo(goal) > 1e-6f) result.add(goal)
        return result
    }

    private fun triArea2(
        a: Vec3,
        b: Vec3,
        c: Vec3,
    ): Float {
        val abx = b.x - a.x
        val abz = b.z - a.z
        val acx = c.x - a.x
        val acz = c.z - a.z
        return acx * abz - abx * acz
    }

    private fun buildSegments(
        waypoints: List<Vec3>,
        search: CorridorResult,
    ): List<NavPathSegment> {
        val segments = mutableListOf<NavPathSegment>()
        for (i in 0 until waypoints.size - 1) {
            val from = waypoints[i]
            val to = waypoints[i + 1]
            val linkEntry =
                search.linkByTargetTriangle.entries.firstOrNull { (_, info) ->
                    val entry = if (info.second) info.first.start else info.first.end
                    val exit = if (info.second) info.first.end else info.first.start
                    from.distanceTo(exit) < 0.01f && to.distanceTo(entry) < 0.01f
                }
            if (linkEntry != null) {
                segments.add(
                    NavPathSegment.Link(from, to, linkEntry.value.first, linkEntry.value.second),
                )
            } else {
                segments.add(NavPathSegment.Walk(from, to, locate(from)))
            }
        }
        return segments
    }

    private fun sharedVertices(
        first: NavTriangle3D,
        second: NavTriangle3D,
    ): List<Vec3> {
        // Weld by XZ: stair treads and ramps join floors at a height
        // step, so exact 3D vertex equality would disconnect them. The
        // step-height profile check in A* decides traversability, which
        // also keeps stacked floors (same XZ, different Y) separated for
        // normal agents.
        val shared = mutableListOf<Vec3>()
        for (vertex in first.vertices()) {
            val match =
                second.vertices().firstOrNull {
                    abs(it.x - vertex.x) < 1e-3f && abs(it.z - vertex.z) < 1e-3f
                }
            if (match != null &&
                shared.none { abs(it.x - vertex.x) < 1e-3f && abs(it.z - vertex.z) < 1e-3f }
            ) {
                shared.add(vertex)
            }
        }
        return shared
    }

    private fun edgeKey(
        from: Int,
        to: Int,
    ): Long = from.toLong() * 1_000_003L + to.toLong()

    public companion object {
        /**
         * Builds a navmesh from a height grid: two triangles per cell,
         * slope/kind derived from height differences, cells whose centre
         * fails [walkable] are omitted (holes, buildings, water).
         */
        public fun fromHeightGrid(
            heights: List<List<Float>>,
            cellSize: Float,
            origin: Vec3 = Vec3.ZERO,
            walkable: (Int, Int, Float) -> Boolean = { _, _, _ -> true },
        ): NavMesh3D {
            require(heights.size >= 2 && heights.all { it.size == heights[0].size && it.size >= 2 }) {
                "height grid must be at least 2x2 and rectangular"
            }
            require(cellSize > 0f) { "cellSize must be > 0" }
            val rows = heights.size
            val cols = heights[0].size

            fun point(
                row: Int,
                col: Int,
            ): Vec3 =
                Vec3(
                    origin.x + col * cellSize,
                    origin.y + heights[row][col],
                    origin.z + row * cellSize,
                )
            val triangles = mutableListOf<NavTriangle3D>()
            for (row in 0 until rows - 1) {
                for (col in 0 until cols - 1) {
                    val centreHeight =
                        (
                            heights[row][col] + heights[row][col + 1] +
                                heights[row + 1][col] + heights[row + 1][col + 1]
                        ) * 0.25f
                    if (!walkable(col, row, centreHeight)) continue
                    val p00 = point(row, col)
                    val p10 = point(row, col + 1)
                    val p01 = point(row + 1, col)
                    val p11 = point(row + 1, col + 1)
                    val kind = kindForCell(p00, p10, p01, p11)
                    triangles.add(NavTriangle3D(p00, p11, p10, kind = kind))
                    triangles.add(NavTriangle3D(p00, p01, p11, kind = kind))
                }
            }
            require(triangles.isNotEmpty()) { "height grid produced no walkable cells" }
            return NavMesh3D(triangles)
        }

        private fun kindForCell(
            p00: Vec3,
            p10: Vec3,
            p01: Vec3,
            p11: Vec3,
        ): NavSurfaceKind {
            val maxDelta =
                max(
                    abs(p10.y - p00.y),
                    max(abs(p01.y - p00.y), abs(p11.y - p00.y)),
                )
            return if (maxDelta > 0.05f) NavSurfaceKind.RAMP else NavSurfaceKind.GROUND
        }

        /** Flat rectangle at [height], optionally on a stacked [layer]. */
        public fun flatRectangle(
            minX: Float,
            minZ: Float,
            maxX: Float,
            maxZ: Float,
            height: Float = 0f,
            layer: Int = 0,
            kind: NavSurfaceKind = NavSurfaceKind.GROUND,
            subdivisions: Int = 1,
        ): List<NavTriangle3D> {
            require(maxX > minX && maxZ > minZ) { "rectangle must have positive extent" }
            require(subdivisions >= 1) { "subdivisions >= 1" }
            val triangles = mutableListOf<NavTriangle3D>()
            val stepX = (maxX - minX) / subdivisions
            val stepZ = (maxZ - minZ) / subdivisions
            for (row in 0 until subdivisions) {
                for (col in 0 until subdivisions) {
                    val x0 = minX + col * stepX
                    val x1 = x0 + stepX
                    val z0 = minZ + row * stepZ
                    val z1 = z0 + stepZ
                    val p00 = Vec3(x0, height, z0)
                    val p10 = Vec3(x1, height, z0)
                    val p01 = Vec3(x0, height, z1)
                    val p11 = Vec3(x1, height, z1)
                    triangles.add(NavTriangle3D(p00, p11, p10, kind = kind, layer = layer))
                    triangles.add(NavTriangle3D(p00, p01, p11, kind = kind, layer = layer))
                }
            }
            return triangles
        }

        /**
         * Staircase strip from [bottom] to [top] with [steps] treads;
         * each tread is a flat STAIRS quad, joined by shared edges whose
         * step height the profile check validates.
         */
        public fun staircase(
            bottom: Vec3,
            top: Vec3,
            width: Float,
            steps: Int,
            widthSegments: Int = 2,
        ): List<NavTriangle3D> {
            require(width > 0f && steps >= 1 && widthSegments >= 1) { "staircase parameters invalid" }
            val direction = Vec3(top.x - bottom.x, 0f, top.z - bottom.z)
            require(direction.lengthSquared() > 0f) { "staircase needs horizontal extent" }
            val forward = direction.normalized()
            val side = Vec3(-forward.z, 0f, forward.x) * (width * 0.5f)
            val triangles = mutableListOf<NavTriangle3D>()
            for (step in 0 until steps) {
                val t0 = step.toFloat() / steps
                val t1 = (step + 1).toFloat() / steps
                val y = bottom.y + (top.y - bottom.y) * ((step + 0.5f) / steps)
                val centre0 = bottom + direction * t0
                val centre1 = bottom + direction * t1
                // Width segments align tread vertices with typical floor
                // grids so shared-edge adjacency joins stairs to floors.
                for (segment in 0 until widthSegments) {
                    val s0 = -1f + 2f * segment / widthSegments
                    val s1 = -1f + 2f * (segment + 1) / widthSegments
                    val p00 = Vec3(centre0.x + side.x * s0, y, centre0.z + side.z * s0)
                    val p10 = Vec3(centre0.x + side.x * s1, y, centre0.z + side.z * s1)
                    val p01 = Vec3(centre1.x + side.x * s0, y, centre1.z + side.z * s0)
                    val p11 = Vec3(centre1.x + side.x * s1, y, centre1.z + side.z * s1)
                    triangles.add(NavTriangle3D(p00, p11, p10, kind = NavSurfaceKind.STAIRS, layer = 1))
                    triangles.add(NavTriangle3D(p00, p01, p11, kind = NavSurfaceKind.STAIRS, layer = 1))
                }
            }
            return triangles
        }
    }
}

/**
 * Follows a [NavPath3D] at a speed, handing off to link traversals when a
 * segment is an off-mesh link. The agent's gameplay code reads [position]
 * and [state] each tick; animation reads [currentLinkKind].
 */
public class NavPathFollower(
    public val path: NavPath3D,
    public val speed: Float = 3f,
) {
    public enum class State {
        WALKING,
        TRAVERSING_LINK,
        FINISHED,
    }

    init {
        require(speed > 0f) { "speed must be > 0" }
    }

    public var position: Vec3 = path.waypoints.firstOrNull() ?: Vec3.ZERO
        private set

    public var state: State =
        if (path.found && path.waypoints.size > 1) State.WALKING else State.FINISHED
        private set

    private var segmentIndex: Int = 0
    private var segmentProgress: Float = 0f
    private var activeTraversal: NavLinkTraversal? = null
    private var traversalElapsed: Float = 0f

    public val currentLinkKind: OffMeshLinkKind?
        get() = activeTraversal?.link?.kind

    public fun remainingDistance(): Float {
        if (state == State.FINISHED) return 0f
        var total = 0f
        for (index in segmentIndex until path.segments.size) {
            val segment = path.segments[index]
            val length = segment.start.distanceTo(segment.end)
            total += if (index == segmentIndex) length * (1f - segmentProgress) else length
        }
        return total
    }

    /** Advances by [dt]; returns the new position. */
    public fun update(dt: Float): Vec3 {
        require(dt >= 0f) { "dt must be >= 0" }
        var remaining = dt
        while (remaining > 0f && state != State.FINISHED) {
            val segment = path.segments.getOrNull(segmentIndex)
            if (segment == null) {
                state = State.FINISHED
                break
            }
            when (segment) {
                is NavPathSegment.Link -> {
                    val traversal =
                        activeTraversal ?: NavLinkTraversal(segment.link, segment.reversed, speed)
                            .also { activeTraversal = it }
                    state = State.TRAVERSING_LINK
                    traversalElapsed += remaining
                    val duration = traversal.duration()
                    val t = (traversalElapsed / duration).coerceIn(0f, 1f)
                    position = traversal.positionAt(t)
                    segmentProgress = t
                    if (t >= 1f) {
                        remaining = max(0f, traversalElapsed - duration)
                        traversalElapsed = 0f
                        activeTraversal = null
                        segmentIndex++
                        segmentProgress = 0f
                        state = State.WALKING
                        position = segment.end
                    } else {
                        remaining = 0f
                    }
                }
                is NavPathSegment.Walk -> {
                    state = State.WALKING
                    val length = segment.start.distanceTo(segment.end)
                    if (length < 1e-9f) {
                        segmentIndex++
                        continue
                    }
                    val travel = speed * remaining
                    val advance = travel / length
                    if (segmentProgress + advance >= 1f) {
                        val usedFraction = (1f - segmentProgress) / advance
                        remaining *= (1f - usedFraction)
                        position = segment.end
                        segmentIndex++
                        segmentProgress = 0f
                    } else {
                        segmentProgress += advance
                        position = segment.start.lerp(segment.end, segmentProgress)
                        remaining = 0f
                    }
                }
            }
        }
        if (segmentIndex >= path.segments.size) {
            state = State.FINISHED
            position = path.waypoints.lastOrNull() ?: position
        }
        return position
    }

    /** Deterministic hash of follower state for replay checks. */
    public fun stateHash(): Long {
        var hash = segmentIndex.toLong() * 1099511628211L xor state.ordinal.toLong()
        hash = hash * 1099511628211L xor (position.x.toRawBits().toLong() and 0xFFFFFFFFL)
        hash = hash * 1099511628211L xor (position.y.toRawBits().toLong() and 0xFFFFFFFFL)
        hash = hash * 1099511628211L xor (position.z.toRawBits().toLong() and 0xFFFFFFFFL)
        hash = hash * 1099511628211L xor (segmentProgress.toRawBits().toLong() and 0xFFFFFFFFL)
        return hash
    }
}
