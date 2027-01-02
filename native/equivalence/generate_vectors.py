#!/usr/bin/env python3
"""Generates the shared Kotlin<->Rust equivalence vectors.

Provenance matters: expected values here are computed by this
independent Python transcription of the Kotlin semantics (read from
the Kotlin sources), NOT by running the Rust code. The Rust test
suites assert against these files; the coordinator wires the same
files into the Kotlin tests, so both implementations are pinned to
one contract. Regenerate with:  python3 generate_vectors.py
"""
import hashlib
import json
import math
import struct
from pathlib import Path

HERE = Path(__file__).parent


def f32(x):
    return struct.unpack("<f", struct.pack("<f", x))[0]


def write(name, doc):
    path = HERE / name
    path.write_text(json.dumps(doc, indent=1) + "\n")
    print("wrote", path.name)


# ---------------------------------------------------------------- codecs
def crc32(data):
    crc = 0xFFFFFFFF
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = (crc >> 1) ^ (0xEDB88320 if crc & 1 else 0)
    return crc ^ 0xFFFFFFFF


def adler32(data):
    a, b = 1, 0
    for i in range(0, len(data), 5552):
        for byte in data[i:i + 5552]:
            a += byte
            b += a
        a %= 65521
        b %= 65521
    return (b << 16) | a


def fnv1a64(data):
    h = 0xCBF29CE484222325
    for byte in data:
        h ^= byte
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


LENGTH_BASE = [3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258]
LENGTH_EXTRA = [0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0]
DIST_BASE = [1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577]
DIST_EXTRA = [0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13]


def m3dz_compress(data):
    # Tokenize: hash chains, 32KiB window, max chain 128 (Kotlin spec).
    tokens = []
    if data:
        heads = [-1] * 32768
        prev = [-1] * len(data)

        def hash3(p):
            v = (data[p] << 16) | (data[p + 1] << 8) | data[p + 2]
            return ((v * 2654435769) & 0xFFFFFFFF) >> 17

        def insert(p):
            if p + 3 > len(data):
                return
            b = hash3(p)
            prev[p] = heads[b]
            heads[b] = p

        pos = 0
        while pos < len(data):
            best_len, best_dist = 0, 0
            if pos + 3 <= len(data):
                cand, chain = heads[hash3(pos)], 0
                while cand >= 0 and pos - cand <= 32768 and chain < 128:
                    limit = min(258, len(data) - pos)
                    length = 0
                    while length < limit and data[cand + length] == data[pos + length]:
                        length += 1
                    if length > best_len:
                        best_len, best_dist = length, pos - cand
                        if length >= 258:
                            break
                    cand = prev[cand]
                    chain += 1
            if best_len >= 3:
                tokens.append((0, best_len, best_dist))
                end = pos + best_len
                while pos < end:
                    insert(pos)
                    pos += 1
            else:
                tokens.append((data[pos], 0, 0))
                insert(pos)
                pos += 1

    def length_code(length):
        i = len(LENGTH_BASE) - 1
        while LENGTH_BASE[i] > length:
            i -= 1
        return i

    def dist_code(dist):
        i = len(DIST_BASE) - 1
        while DIST_BASE[i] > dist:
            i -= 1
        return i

    lit_freq = [0] * 288
    dist_freq = [0] * 32
    for lit, length, dist in tokens:
        if length == 0:
            lit_freq[lit] += 1
        else:
            lit_freq[257 + length_code(length)] += 1
            dist_freq[dist_code(dist)] += 1
    lit_freq[256] = 1
    if all(f == 0 for f in dist_freq):
        dist_freq[0] = 1

    def tree_depths(freq):
        depths = [0] * len(freq)
        weights = list(freq)
        parents = [-1] * len(freq)
        active = [i for i, f in enumerate(freq) if f > 0]
        while len(active) > 1:
            active.sort(key=lambda i: (weights[i], i))
            first, second = active.pop(0), active.pop(0)
            merged = len(weights)
            weights.append(weights[first] + weights[second])
            parents.append(-1)
            parents[first] = merged
            parents[second] = merged
            active.append(merged)
        for leaf, f in enumerate(freq):
            if f == 0:
                continue
            depth, node = 0, leaf
            while parents[node] >= 0:
                depth += 1
                node = parents[node]
            depths[leaf] = depth
        return depths

    def code_lengths(freq, max_len=15):
        lengths = [0] * len(freq)
        used = [i for i, f in enumerate(freq) if f > 0]
        if not used:
            return lengths
        if len(used) == 1:
            lengths[used[0]] = 1
            return lengths
        scaled = list(freq)
        while True:
            depths = tree_depths(scaled)
            if max(depths) <= max_len:
                return depths
            scaled = [max(1, f // 2) if f > 0 else 0 for f in scaled]

    def canonical(lengths):
        max_len = max(lengths)
        bl = [0] * (max_len + 1)
        for length in lengths:
            if length:
                bl[length] += 1
        next_code = [0] * (max_len + 1)
        code = 0
        for bits in range(1, max_len + 1):
            code = (code + bl[bits - 1]) << 1
            next_code[bits] = code
        codes = [0] * len(lengths)
        for symbol, length in enumerate(lengths):
            if length:
                codes[symbol] = next_code[length]
                next_code[length] += 1
        return codes

    lit_lengths = code_lengths(lit_freq)
    dist_lengths = code_lengths(dist_freq)
    lit_codes = canonical(lit_lengths)
    dist_codes = canonical(dist_lengths)

    out = bytearray(b"M3DZ")
    out.append(1)
    n = len(data)
    while True:
        low = n & 0x7F
        n >>= 7
        if n == 0:
            out.append(low)
            break
        out.append(low | 0x80)
    out += struct.pack("<I", crc32(data))

    def nibbles(lengths):
        i = 0
        while i < len(lengths):
            low = lengths[i]
            high = lengths[i + 1] if i + 1 < len(lengths) else 0
            out.append(low | (high << 4))
            i += 2

    nibbles(lit_lengths)
    nibbles(dist_lengths)

    acc, acc_bits = 0, 0

    def write_bits(value, count):
        nonlocal acc, acc_bits
        acc |= value << acc_bits
        acc_bits += count
        while acc_bits >= 8:
            out.append(acc & 0xFF)
            acc >>= 8
            acc_bits -= 8

    def write_code(code, length):
        reversed_code = 0
        for i in range(length):
            reversed_code = (reversed_code << 1) | ((code >> i) & 1)
        write_bits(reversed_code, length)

    for lit, length, dist in tokens:
        if length == 0:
            write_code(lit_codes[lit], lit_lengths[lit])
        else:
            li = length_code(length)
            write_code(lit_codes[257 + li], lit_lengths[257 + li])
            if LENGTH_EXTRA[li]:
                write_bits(length - LENGTH_BASE[li], LENGTH_EXTRA[li])
            di = dist_code(dist)
            write_code(dist_codes[di], dist_lengths[di])
            if DIST_EXTRA[di]:
                write_bits(dist - DIST_BASE[di], DIST_EXTRA[di])
    write_code(lit_codes[256], lit_lengths[256])
    if acc_bits > 0:
        out.append(acc & 0xFF)
    return bytes(out)


def zigzag(v):
    return ((v << 1) ^ (v >> 31)) & 0xFFFFFFFF


def uleb(v):
    out = bytearray()
    while True:
        low = v & 0x7F
        v >>= 7
        if v == 0:
            out.append(low)
            return bytes(out)
        out.append(low | 0x80)


def encode_varints(values):
    return b"".join(uleb(zigzag(v)) for v in values)


def encode_deltas(values):
    if not values:
        return b""
    deltas = [values[0]] + [values[i] - values[i - 1] for i in range(1, len(values))]
    # Kotlin Int wrapping
    deltas = [((d + 2**31) % 2**32) - 2**31 for d in deltas]
    return encode_varints(deltas)


def encode_for(values):
    out = bytearray(uleb(len(values)))
    if not values:
        return bytes(out)
    minimum, maximum = min(values), max(values)
    out += uleb(zigzag(minimum))
    rng = maximum - minimum
    width = 0 if rng == 0 else rng.bit_length()
    out.append(width)
    acc, acc_bits = 0, 0
    for v in values:
        if width == 0:
            break
        acc |= (v - minimum) << acc_bits
        acc_bits += width
        while acc_bits >= 8:
            out.append(acc & 0xFF)
            acc >>= 8
            acc_bits -= 8
    if acc_bits:
        out.append(acc & 0xFF)
    return bytes(out)


def encode_rle(data):
    out = bytearray()
    i = 0
    while i < len(data):
        run = 1
        while i + run < len(data) and data[i + run] == data[i]:
            run += 1
        out += uleb(run)
        out.append(data[i])
        i += run
    return bytes(out)


codecs_inputs = [
    b"",
    b"a",
    b"hello ma3d hello ma3d hello rotlang",
    bytes(range(256)),
    b"x" * 5000,
    b"the quick brown fox jumps over the lazy dog. " * 40,
    bytes((i * i + i // 7) % 251 for i in range(3000)),
]
write("codecs.json", {
    "system": "codecs",
    "kotlinSource": "core/src/main/kotlin/dev/ma3d/core/Compression.kt",
    "rustCrate": "ma3d-codecs",
    "comparison": "exact bytes/integers",
    "vectors": [
        {
            "name": f"input-{i}",
            "inputHex": data.hex(),
            "crc32": crc32(data),
            "adler32": adler32(data),
            "fnv1a64": str(fnv1a64(data)),
            "sha256Hex": hashlib.sha256(data).hexdigest(),
            "m3dzHex": m3dz_compress(data).hex(),
        }
        for i, data in enumerate(codecs_inputs)
    ],
    "intSequences": [
        {
            "values": values,
            "varintsHex": encode_varints(values).hex(),
            "deltasHex": encode_deltas(values).hex(),
            "frameOfReferenceHex": encode_for(values).hex(),
        }
        for values in [
            [],
            [0, -1, 1, 63, -64, 300, -300],
            [100, 101, 99, 250, 100, -5],
            list(range(0, 500, 7)),
        ]
    ],
    "runLength": [
        {"inputHex": data.hex(), "encodedHex": encode_rle(data).hex()}
        for data in [b"", b"aaaabbbccddddddddddde", bytes([7] * 300 + [1, 2, 3])]
    ],
})

# ------------------------------------------------------------------- ecs
# Scripted operations; expected state derived from the Kotlin
# ArchetypeWorld rules (swap-remove, re-stamp on move, burned index).
write("ecs.json", {
    "system": "ecs",
    "kotlinSource": "ecs/src/main/kotlin/dev/ma3d/ecs/ArchetypeWorld.kt",
    "rustCrate": "ma3d-core-ecs",
    "comparison": "exact",
    "components": [
        {"name": "dev.ma3d.sample.Health", "size": 4},
        {"name": "dev.ma3d.sample.Position", "size": 12},
        {"name": "dev.ma3d.sample.Velocity", "size": 12},
    ],
    "notes": "Register in listed (qualified-name) order. Position/Velocity "
             "values are 3 little-endian f32; Health is i32 LE. "
             "changedAt -1 in Kotlin == absent in Rust.",
    "scenario": {
        "steps": [
            "create e0 {Position(1,0,0), Health(10)} at tick 0",
            "create e1 {Position(2,0,0), Health(20)} at tick 0",
            "create e2 {Position(3,0,0), Health(30)} at tick 0",
            "create e3 {Position(4,0,0)} at tick 0",
            "advanceTick -> 1",
            "set e3 Velocity(0,1,0)  (moves archetype, restamps Position to 1)",
            "destroy e0  (swap-remove: e2 takes e0's row)",
            "failed create {Position, Position} burns index 4",
            "create e5 {Health(50)} at tick 1",
        ],
        "expected": {
            "aliveEntities": [1, 2, 3, 5],
            "nextEntityIndex": 6,
            "entityCount": 4,
            "archetypeCount": 3,
            "forEachPositionOrder": [2, 1, 3],
            "countPosition": 3,
            "countHealth": 3,
            "healthOf": {"1": 20, "2": 30, "5": 50},
            "changedAtPosition": {"1": 0, "2": 0, "3": 1},
            "changedAtVelocity": {"3": 1},
            "changedSincePositionAfter0": [3],
            "componentsOf3": [1, 2],
        },
    },
})

# --------------------------------------------------------------- physics
def broadphase_pairs(entries):
    pairs = []
    for i in range(len(entries)):
        for j in range(i + 1, len(entries)):
            a, b = entries[i], entries[j]
            if (a[1][0] <= b[2][0] and b[1][0] <= a[2][0]
                    and a[1][1] <= b[2][1] and b[1][1] <= a[2][1]
                    and a[1][2] <= b[2][2] and b[1][2] <= a[2][2]):
                pairs.append(sorted([a[0], b[0]]))
    return sorted(pairs)


bp_entries = [
    (0, [0.0, 0.0, 0.0], [1.0, 1.0, 1.0]),
    (1, [0.5, 0.5, 0.5], [1.5, 1.5, 1.5]),
    (2, [5.0, 5.0, 5.0], [6.0, 6.0, 6.0]),
    (3, [1.0, 0.0, 0.0], [2.0, 1.0, 1.0]),
    (4, [5.5, 5.0, 5.0], [6.5, 6.0, 6.0]),
    (7, [-2.0, -2.0, -2.0], [-1.0, -1.0, -1.0]),
    (9, [-1.5, -1.5, -1.5], [0.0, 0.0, 0.0]),
]


class F32:
    """Float32 arithmetic emulation, rounding after every operation."""
    def __init__(self, v):
        self.v = f32(v)
    def __add__(self, o): return F32(f32(self.v + o.v))
    def __sub__(self, o): return F32(f32(self.v - o.v))
    def __mul__(self, o): return F32(f32(self.v * o.v))
    def __truediv__(self, o): return F32(f32(self.v / o.v))
    def __neg__(self): return F32(-self.v)


def vec(x, y, z):
    return [F32(x), F32(y), F32(z)]


def vadd(a, b): return [a[i] + b[i] for i in range(3)]
def vsub(a, b): return [a[i] - b[i] for i in range(3)]
def vmul(a, s): return [a[i] * s for i in range(3)]
def vdot(a, b): return F32(f32(f32(a[0].v * b[0].v) + f32(a[1].v * b[1].v)) + f32(a[2].v * b[2].v))


def simulate_world():
    """Kotlin PhysicsWorld: gravity -9.81, dt 1/60, ground plane,
    two spheres (no mutual contact), 180 steps, f32 arithmetic."""
    gravity = vec(0.0, -9.81, 0.0)
    dt = F32(1.0 / 60.0)
    bodies = [
        {"pos": vec(0.0, 2.0, 0.0), "vel": vec(1.0, 0.0, 0.0),
         "radius": F32(0.5), "restitution": F32(0.5), "friction": F32(0.5),
         "gravity_scale": F32(1.0), "damping": F32(0.0), "inv_mass": F32(1.0)},
        {"pos": vec(5.0, 3.0, 0.0), "vel": vec(0.0, 0.0, 0.0),
         "radius": F32(0.25), "restitution": F32(0.0), "friction": F32(0.5),
         "gravity_scale": F32(1.0), "damping": F32(0.0), "inv_mass": F32(1.0)},
    ]
    normal = vec(0.0, 1.0, 0.0)
    step_count = 0
    for _ in range(180):
        step_count += 1
        for body in bodies:
            accel = vmul(gravity, body["gravity_scale"])
            body["vel"] = vadd(body["vel"], vmul(accel, dt))
            body["pos"] = vadd(body["pos"], vmul(body["vel"], dt))
        for _iteration in range(4):
            for body in bodies:
                # sphere vs ground plane (distance 0)
                dist = vdot(normal, body["pos"])
                depth = body["radius"] - dist
                if depth.v <= 0:
                    continue
                normal_speed = vdot(body["vel"], normal)
                body["pos"] = vadd(body["pos"], vmul(normal, depth))
                if normal_speed.v >= 0:
                    continue
                combined = body["restitution"] * F32(1.0)
                e = F32(0.0) if -normal_speed.v < 1.0 else combined
                normal_delta_v = -(F32(1.0) + e) * normal_speed
                body["vel"] = vadd(body["vel"], vmul(normal, normal_delta_v))
                mu = body["friction"] * F32(1.0)
                if mu.v > 0:
                    tangent = vsub(body["vel"], vmul(normal, vdot(body["vel"], normal)))
                    tangent_speed = F32(math.sqrt(vdot(tangent, tangent).v))
                    # sqrt must be f32-rounded
                    tangent_speed = F32(f32(math.sqrt(f32(vdot(tangent, tangent).v))))
                    if tangent_speed.v > 0:
                        reduction = F32(min(tangent_speed.v, f32(mu.v * normal_delta_v.v)))
                        body["vel"] = vsub(body["vel"], vmul(tangent, reduction / tangent_speed))

    def mix(h, value):
        v = value & 0xFFFFFFFFFFFFFFFF
        for _ in range(8):
            h ^= v & 0xFF
            h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
            v >>= 8
        return h

    def raw_bits(x):
        return struct.unpack("<i", struct.pack("<f", x))[0]

    h = 0xCBF29CE484222325
    h = mix(h, step_count)
    out_bodies = []
    for i, body in enumerate(bodies):
        h = mix(h, i)
        for comp in body["pos"] + body["vel"]:
            h = mix(h, raw_bits(comp.v))
        out_bodies.append({
            "id": i,
            "position": [c.v for c in body["pos"]],
            "velocity": [c.v for c in body["vel"]],
            "positionBits": [raw_bits(c.v) for c in body["pos"]],
            "velocityBits": [raw_bits(c.v) for c in body["vel"]],
        })
    return {"stepCount": step_count, "bodies": out_bodies,
            "stateHashUnsigned": str(h)}


write("physics.json", {
    "system": "physics",
    "kotlinSource": "physics/src/main/kotlin/dev/ma3d/physics/{Broadphase,RigidBody}.kt",
    "rustCrate": "ma3d-physics",
    "comparison": "exact pairs; float state bit-exact when both sides use "
                  "IEEE f32 ops in Kotlin order without FMA contraction",
    "broadphase": {
        "entries": [{"id": i, "min": mn, "max": mx} for i, mn, mx in bp_entries],
        "expectedPairs": broadphase_pairs(bp_entries),
        "query": {"min": [0.9, 0.9, 0.9], "max": [1.1, 1.1, 1.1],
                  "excludeId": -1, "expectedIds": [0, 1, 3]},
    },
    "world": {
        "gravity": [0.0, -9.81, 0.0],
        "fixedTimeStep": f32(1.0 / 60.0),
        "statics": [{"kind": "plane", "normal": [0.0, 1.0, 0.0], "distance": 0.0,
                     "restitution": 1.0, "friction": 1.0}],
        "spheres": [
            {"position": [0.0, 2.0, 0.0], "velocity": [1.0, 0.0, 0.0],
             "radius": 0.5, "mass": 1.0, "restitution": 0.5, "friction": 0.5},
            {"position": [5.0, 3.0, 0.0], "velocity": [0.0, 0.0, 0.0],
             "radius": 0.25, "mass": 1.0, "restitution": 0.0, "friction": 0.5},
        ],
        "steps": 180,
        "expected": simulate_world(),
    },
})

# ------------------------------------------------------------------ jobs
def plan_jobs(tasks, lanes):
    by_id = {t["id"]: t for t in tasks}
    wave_of = {}
    remaining = list(tasks)
    wave = 0
    while remaining:
        ready = [t for t in remaining if all(d in wave_of for d in t["dependencies"])]
        assert ready, "cycle"
        for t in ready:
            wave_of[t["id"]] = wave
        remaining = [t for t in remaining if t["id"] not in wave_of]
        wave += 1
    lane_available = [0] * lanes
    end_cost = {}
    scheduled = []
    ordered = sorted(tasks, key=lambda t: (wave_of[t["id"]], t["priority"], t["id"]))
    for t in ordered:
        dep_end = max([end_cost[d] for d in t["dependencies"]], default=0)
        best_lane, best_start = 0, None
        for lane in range(lanes):
            start = max(lane_available[lane], dep_end)
            better = (best_start is None or start < best_start
                      or (start == best_start and lane_available[lane] < lane_available[best_lane]))
            if better:
                best_start, best_lane = start, lane
        entry = {"id": t["id"], "wave": wave_of[t["id"]], "lane": best_lane,
                 "startCost": best_start, "estimatedCost": t["estimatedCost"]}
        scheduled.append(entry)
        lane_available[best_lane] = best_start + t["estimatedCost"]
        end_cost[t["id"]] = best_start + t["estimatedCost"]
    return scheduled


def critical_path(tasks):
    by_id = {t["id"]: t for t in tasks}
    memo = {}

    def longest(tid):
        if tid in memo:
            return memo[tid]
        t = by_id[tid]
        best = max([longest(d) for d in t["dependencies"]], default=0)
        memo[tid] = best + t["estimatedCost"]
        return memo[tid]

    return max([longest(t["id"]) for t in tasks], default=0)


def partition(count, lanes, strategy, fixed=256):
    if count == 0:
        return []
    ranges = []
    if strategy == "static":
        chunks = min(lanes, count)
        base, rem = divmod(count, chunks)
        start = 0
        for c in range(chunks):
            size = base + (1 if c < rem else 0)
            ranges.append([start, start + size])
            start += size
    elif strategy == "guided":
        start = 0
        while start < count:
            size = max(1, (count - start) // (lanes * 2))
            end = min(count, start + size)
            ranges.append([start, end])
            start = end
    else:
        start = 0
        while start < count:
            end = min(count, start + fixed)
            ranges.append([start, end])
            start = end
    return ranges


job_tasks = [
    {"id": "input", "dependencies": [], "priority": 0, "estimatedCost": 2},
    {"id": "physics", "dependencies": ["input"], "priority": 0, "estimatedCost": 10},
    {"id": "animation", "dependencies": ["input"], "priority": 1, "estimatedCost": 4},
    {"id": "render", "dependencies": ["physics", "animation"], "priority": 0, "estimatedCost": 6},
    {"id": "audio", "dependencies": [], "priority": 2, "estimatedCost": 3},
    {"id": "ai", "dependencies": ["input"], "priority": 0, "estimatedCost": 7},
]
write("jobs.json", {
    "system": "jobs",
    "kotlinSource": "core/src/main/kotlin/dev/ma3d/core/DeterministicJobs.kt",
    "rustCrate": "ma3d-jobs",
    "comparison": "exact",
    "tasks": job_tasks,
    "plans": [
        {"laneCount": lanes, "scheduled": plan_jobs(job_tasks, lanes),
         "makespan": max(s["startCost"] + s["estimatedCost"] for s in plan_jobs(job_tasks, lanes)),
         "criticalPathCost": critical_path(job_tasks)}
        for lanes in (1, 2, 4)
    ],
    "partitions": [
        {"itemCount": c, "laneCount": l, "strategy": s, "fixedChunkSize": f,
         "expected": partition(c, l, s, f)}
        for c, l, s, f in [(10, 3, "static", 256), (100, 2, "guided", 256),
                           (10, 8, "fixed", 3), (0, 4, "static", 256),
                           (7, 7, "static", 256), (1000, 4, "guided", 256)]
    ],
    "retry": {"maxAttempts": 5, "initialBackoffTicks": 3,
              "backoffMultiplier": 2, "maxBackoffTicks": 20,
              "expectedBackoff": [0, 3, 6, 12, 20]},
    "frameBudget": {
        "budgetCostPerFrame": 10, "agingFramesPerPriorityStep": 10,
        "enqueue": [
            {"id": "low", "priority": 5, "estimatedCost": 6, "frame": 0},
            {"id": "high", "priority": 0, "estimatedCost": 6, "frame": 0},
            {"id": "mid", "priority": 2, "estimatedCost": 4, "frame": 0},
        ],
        "admitAtFrame0": {"admitted": ["high", "mid"], "deferred": ["low"],
                          "spentCost": 10},
    },
})

# ----------------------------------------------------------------- audio
def biquad_coeffs(kind, freq, q, gain_db, sample_rate):
    f = min(max(freq, 10.0), sample_rate / 2.0 - 10.0)
    omega = 2 * math.pi * f / sample_rate
    alpha = math.sin(omega) / (2 * q)
    cos_o = math.cos(omega)
    big_a = 10 ** (gain_db / 40.0)
    if kind == "lowpass":
        nb = [(1 - cos_o) / 2, 1 - cos_o, (1 - cos_o) / 2]
        na = [1 + alpha, -2 * cos_o, 1 - alpha]
    elif kind == "highpass":
        nb = [(1 + cos_o) / 2, -(1 + cos_o), (1 + cos_o) / 2]
        na = [1 + alpha, -2 * cos_o, 1 - alpha]
    elif kind == "bandpass":
        nb = [alpha, 0.0, -alpha]
        na = [1 + alpha, -2 * cos_o, 1 - alpha]
    elif kind == "notch":
        nb = [1.0, -2 * cos_o, 1.0]
        na = [1 + alpha, -2 * cos_o, 1 - alpha]
    elif kind == "peaking":
        nb = [1 + alpha * big_a, -2 * cos_o, 1 - alpha * big_a]
        na = [1 + alpha / big_a, -2 * cos_o, 1 - alpha / big_a]
    elif kind == "lowshelf":
        s = math.sqrt(big_a)
        nb = [big_a * ((big_a + 1) - (big_a - 1) * cos_o + 2 * s * alpha),
              2 * big_a * ((big_a - 1) - (big_a + 1) * cos_o),
              big_a * ((big_a + 1) - (big_a - 1) * cos_o - 2 * s * alpha)]
        na = [(big_a + 1) + (big_a - 1) * cos_o + 2 * s * alpha,
              -2 * ((big_a - 1) + (big_a + 1) * cos_o),
              (big_a + 1) + (big_a - 1) * cos_o - 2 * s * alpha]
    else:  # highshelf
        s = math.sqrt(big_a)
        nb = [big_a * ((big_a + 1) + (big_a - 1) * cos_o + 2 * s * alpha),
              -2 * big_a * ((big_a - 1) + (big_a + 1) * cos_o),
              big_a * ((big_a + 1) + (big_a - 1) * cos_o - 2 * s * alpha)]
        na = [(big_a + 1) - (big_a - 1) * cos_o + 2 * s * alpha,
              2 * ((big_a - 1) - (big_a + 1) * cos_o),
              (big_a + 1) - (big_a - 1) * cos_o - 2 * s * alpha]
    return [nb[0] / na[0], nb[1] / na[0], nb[2] / na[0], na[1] / na[0], na[2] / na[0]]


def biquad_impulse(coeffs, count):
    b0, b1, b2, a1, a2 = coeffs
    x1 = x2 = y1 = y2 = 0.0
    out = []
    for i in range(count):
        x = 1.0 if i == 0 else 0.0
        y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2, x1, y2, y1 = x1, x, y1, y
        out.append(f32(y))
    return out



def adsr_levels():
    """Kotlin AdsrEnvelope state machine, f32 level arithmetic."""
    attack_step = f32(1.0 / (0.01 * 1000))
    decay_step = f32((1.0 - 0.5) / (0.01 * 1000))
    level, stage, out = 0.0, "attack", []
    for _ in range(25):
        if stage == "attack":
            level = f32(level + attack_step)
            if level >= 1.0:
                level, stage = 1.0, "decay"
        elif stage == "decay":
            level = f32(level - decay_step)
            if level <= 0.5:
                level, stage = 0.5, "sustain"
        else:
            level = 0.5
        out.append(level)
    release_step = f32(level / (0.01 * 1000))
    stage = "release"
    for _ in range(15):
        if stage == "release":
            level = f32(level - release_step)
            if level <= 0.0:
                level, stage = 0.0, "idle"
        else:
            level = 0.0
        out.append(level)
    return out

audio_vectors = []
for kind, type_id, freq, q, gain in [
    ("lowpass", 0, 1000.0, 0.7071, 0.0),
    ("highpass", 1, 500.0, 0.7071, 0.0),
    ("peaking", 4, 2000.0, 1.2, 6.0),
    ("lowshelf", 5, 200.0, 0.9, -4.0),
    ("highshelf", 6, 8000.0, 0.9, 3.0),
]:
    coeffs = biquad_coeffs(kind, freq, q, gain, 44100)
    audio_vectors.append({
        "type": kind, "typeId": type_id, "frequencyHz": freq, "q": q,
        "gainDb": gain, "sampleRate": 44100,
        "coefficients": coeffs,
        "impulseResponse16": biquad_impulse(coeffs, 16),
    })

write("audio.json", {
    "system": "audio",
    "kotlinSource": "audio/src/main/kotlin/dev/ma3d/audio/Dsp.kt",
    "rustCrate": "ma3d-audio-dsp",
    "comparison": "coefficients abs tol 1e-12, samples abs tol 1e-6 "
                  "(libm sin/cos/pow may differ by ulps)",
    "biquads": audio_vectors,
    "adsr": {
        "attackSeconds": 0.01, "decaySeconds": 0.01, "sustainLevel": 0.5,
        "releaseSeconds": 0.01, "sampleRate": 1000,
        "noteOnSamples": 25, "noteOffSamples": 15,
        "expectedLevels": adsr_levels(),
    },
})

# ------------------------------------------------------------------- net
GF_EXP = [0] * 512
GF_LOG = [0] * 256
_v = 1
for _i in range(255):
    GF_EXP[_i] = _v
    GF_LOG[_v] = _i
    _v <<= 1
    if _v & 0x100:
        _v ^= 0x11D
for _i in range(255, 512):
    GF_EXP[_i] = GF_EXP[_i - 255]


def gf_mul(a, b):
    return 0 if a == 0 or b == 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]


def gf_pow(a, e):
    if e == 0:
        return 1
    if a == 0:
        return 0
    return GF_EXP[(GF_LOG[a] * e) % 255]


def gf_inv(a):
    return GF_EXP[255 - GF_LOG[a]]


def invert(matrix):
    size = len(matrix)
    aug = [row[:] + [1 if j == i else 0 for j in range(size)]
           for i, row in enumerate(matrix)]
    for col in range(size):
        pivot = next(r for r in range(col, size) if aug[r][col] != 0)
        aug[col], aug[pivot] = aug[pivot], aug[col]
        if aug[col][col] != 1:
            inv = gf_inv(aug[col][col])
            aug[col] = [gf_mul(v, inv) for v in aug[col]]
        for row in range(size):
            if row != col and aug[row][col]:
                factor = aug[row][col]
                aug[row] = [v ^ gf_mul(factor, aug[col][k])
                            for k, v in enumerate(aug[row])]
    return [row[size:] for row in aug]


def rs_parity(data_shards, parity_shards, data):
    total = data_shards + parity_shards
    vandermonde = [[gf_pow(row, col) for col in range(data_shards)]
                   for row in range(total)]
    top_inv = invert(vandermonde[:data_shards])
    matrix = [[
        __import__("functools").reduce(
            int.__xor__,
            [gf_mul(vandermonde[row][k], top_inv[k][col])
             for k in range(data_shards)], 0)
        for col in range(data_shards)]
        for row in range(total)]
    parity = []
    for p in range(parity_shards):
        row = matrix[data_shards + p]
        out = bytearray(len(data[0]))
        for col, coef in enumerate(row):
            if coef:
                for i in range(len(out)):
                    out[i] ^= gf_mul(coef, data[col][i])
        parity.append(bytes(out))
    return parity


rs_data = [bytes((shard * 37 + i * 11) % 256 for i in range(16)) for shard in range(4)]
rs_par = rs_parity(4, 2, rs_data)

# packet codec bytes
def packet_bytes(channel, seq, ack, ack_bits, msg, frag_i, frag_c, payload):
    out = bytearray(24 + len(payload))
    struct.pack_into("<H", out, 0, 0x4D33)
    out[2] = 1
    out[3] = channel
    struct.pack_into("<i", out, 4, seq)
    struct.pack_into("<i", out, 8, ack)
    struct.pack_into("<i", out, 12, ack_bits)
    struct.pack_into("<i", out, 16, msg)
    struct.pack_into("<H", out, 20, frag_i)
    struct.pack_into("<H", out, 22, frag_c)
    out[24:] = payload
    return bytes(out)


# RTT estimator trace
srtt, rttvar, min_rtt, count = 100.0, 50.0, math.inf, 0
rtt_trace = []
for sample in [100.0, 120.0, 90.0, 200.0, 95.0]:
    if count == 0:
        srtt, rttvar = sample, sample / 2
    else:
        err = abs(srtt - sample)
        rttvar = 0.75 * rttvar + 0.25 * err
        srtt = 0.875 * srtt + 0.125 * sample
    min_rtt = min(min_rtt, sample)
    count += 1
    rtt_trace.append({"sample": sample, "smoothed": srtt, "variation": rttvar,
                      "rto": min(max(srtt + 4 * rttvar, 20.0), 10000.0)})

write("net.json", {
    "system": "net",
    "kotlinSource": "net/src/main/kotlin/dev/ma3d/net/{ForwardErrorCorrection,UdpReliableTransport}.kt",
    "rustCrate": "ma3d-net",
    "comparison": "exact bytes; estimator doubles abs tol 1e-9",
    "reedSolomon": {
        "dataShards": 4, "parityShards": 2,
        "dataHex": [d.hex() for d in rs_data],
        "expectedParityHex": [p.hex() for p in rs_par],
    },
    "packetCodec": {
        "packet": {"channelId": 3, "packetSequence": 42, "ack": 40,
                   "ackBits": 5, "messageId": 7, "fragmentIndex": 1,
                   "fragmentCount": 3, "payloadHex": b"hello".hex()},
        "encodedHex": packet_bytes(3, 42, 40, 5, 7, 1, 3, b"hello").hex(),
    },
    "rttEstimator": {"initialRttMillis": 100.0, "trace": rtt_trace},
    "ackTracker": {"recorded": [10, 11, 13, 14],
                   "expectedAck": 14, "expectedAckBits": 0b1101},
})

# ---------------------------------------------------------------- render
write("render.json", {
    "system": "render",
    "kotlinSource": "render/ (draw-list contract; CPU reference in Rust)",
    "rustCrate": "ma3d-render-core",
    "comparison": "exact entity order for the fixed camera scene",
    "camera": {"eye": [0.0, 0.0, 0.0], "target": [0.0, 0.0, -1.0],
               "fovYDegrees": 60.0, "aspect": 16.0 / 9.0,
               "near": 0.1, "far": 100.0, "vulkanDepth": True},
    "items": [
        {"entity": 1, "meshId": 1, "materialId": 1, "queue": "opaque",
         "center": [0.0, 0.0, -20.0], "halfExtents": [0.5, 0.5, 0.5]},
        {"entity": 2, "meshId": 1, "materialId": 1, "queue": "opaque",
         "center": [0.0, 0.0, -5.0], "halfExtents": [0.5, 0.5, 0.5]},
        {"entity": 3, "meshId": 1, "materialId": 1, "queue": "opaque",
         "center": [0.0, 0.0, 5.0], "halfExtents": [0.5, 0.5, 0.5]},
        {"entity": 4, "meshId": 2, "materialId": 2, "queue": "transparent",
         "center": [1.0, 0.0, -8.0], "halfExtents": [0.5, 0.5, 0.5]},
        {"entity": 5, "meshId": 2, "materialId": 2, "queue": "transparent",
         "center": [-1.0, 0.0, -15.0], "halfExtents": [0.5, 0.5, 0.5]},
        {"entity": 6, "meshId": 1, "materialId": 1, "queue": "opaque",
         "center": [100.0, 0.0, -10.0], "halfExtents": [0.5, 0.5, 0.5]},
    ],
    "expected": {"drawOrder": [2, 1, 5, 4], "submitted": 6,
                 "frustumCulled": 2, "drawn": 4},
    "lod": {"ratios": [10.0, 20.0, 40.0], "cullRatio": 100.0,
            "cases": [{"distance": 5.0, "radius": 1.0, "expected": 0},
                      {"distance": 15.0, "radius": 1.0, "expected": 1},
                      {"distance": 50.0, "radius": 1.0, "expected": 3},
                      {"distance": 500.0, "radius": 1.0, "expected": None}]},
})
# ---------------------------------------------------------------- rotation
# Wave 9: rotation/torque/OBB has no Kotlin counterpart yet (the
# Kotlin world is translation-only), so these vectors are an
# independent Python implementation of the documented math
# (Hamilton quaternions, 15-axis SAT, solid-body inertia). When
# Kotlin grows rotation, the same file pins it.
def quat_axis_angle(axis, angle):
    length = math.sqrt(sum(a * a for a in axis))
    s = math.sin(angle / 2) / length
    return [axis[0] * s, axis[1] * s, axis[2] * s, math.cos(angle / 2)]

def quat_mul_full(a, b):
    ax, ay, az, aw = a
    bx, by, bz, bw = b
    return [
        aw * bx + ax * bw + ay * bz - az * by,
        aw * by - ax * bz + ay * bw + az * bx,
        aw * bz + ax * by - ay * bx + az * bw,
        aw * bw - ax * bx - ay * by - az * bz,
    ]

def quat_rotate(q, v):
    # v' = q * (v,0) * q^-1 via explicit quaternion products.
    p = quat_mul_full(q, [v[0], v[1], v[2], 0.0])
    conj = [-q[0], -q[1], -q[2], q[3]]
    r = quat_mul_full(p, conj)
    return r[:3]

def quat_slerp(a, b, t):
    dot = sum(x * y for x, y in zip(a, b))
    if dot < 0:
        b = [-x for x in b]
        dot = -dot
    theta = math.acos(max(-1.0, min(1.0, dot)))
    if theta < 1e-9:
        return a
    wa = math.sin((1 - t) * theta) / math.sin(theta)
    wb = math.sin(t * theta) / math.sin(theta)
    return [a[i] * wa + b[i] * wb for i in range(4)]

rotation_cases = []
for axis, angle, vector in [
    ([0, 1, 0], math.pi / 2, [1, 0, 0]),
    ([1, 2, 3], 1.234, [0.3, -0.7, 1.1]),
    ([1, 0, 0], -0.5, [0, 1, 0]),
    ([0.2, -0.9, 0.4], 2.9, [-2, 0.5, 3]),
]:
    q = quat_axis_angle(axis, angle)
    rotation_cases.append({
        "axis": axis, "angle": angle, "vector": vector,
        "quat": q, "rotated": quat_rotate(q, vector),
    })

euler_cases = []
for yaw, pitch, roll in [(0.7, -0.4, 1.9), (0.0, 0.0, 0.0), (-2.0, 1.2, 0.3)]:
    q = quat_mul_full(
        quat_mul_full(quat_axis_angle([0, 1, 0], yaw),
                      quat_axis_angle([1, 0, 0], pitch)),
        quat_axis_angle([0, 0, 1], roll))
    euler_cases.append({
        "yaw": yaw, "pitch": pitch, "roll": roll, "quat": q,
        "rotatedX": quat_rotate(q, [1, 0, 0]),
        "rotatedY": quat_rotate(q, [0, 1, 0]),
    })

slerp_cases = []
for a_axis, a_angle, b_axis, b_angle, t in [
    ([0, 0, 1], 0.0, [0, 0, 1], 2.0943951, 0.5),
    ([0, 1, 0], 0.3, [1, 0, 0], -0.8, 0.25),
]:
    qa = quat_axis_angle(a_axis, a_angle)
    qb = quat_axis_angle(b_axis, b_angle)
    q = quat_slerp(qa, qb, t)
    slerp_cases.append({
        "a": qa, "b": qb, "t": t, "quat": q,
        "rotatedX": quat_rotate(q, [1, 0, 0]),
    })

def inertia_box(mass, half):
    k = mass / 3.0
    x, y, z = half
    return [k * (y * y + z * z), k * (x * x + z * z), k * (x * x + y * y)]

def inertia_capsule(mass, radius, height):
    vol_cyl = math.pi * radius * radius * height
    vol_sph = 4.0 / 3.0 * math.pi * radius ** 3
    density = mass / (vol_cyl + vol_sph)
    m_cyl = density * vol_cyl
    m_sph = density * vol_sph
    axial = 0.5 * m_cyl * radius ** 2 + 0.4 * m_sph * radius ** 2
    transverse = (m_cyl / 12.0 * (3 * radius ** 2 + height ** 2)
                  + 0.4 * m_sph * radius ** 2
                  + m_sph * (height / 2) ** 2)
    return [transverse, axial, transverse]

inertia_cases = [
    {"kind": "box", "mass": 6.0, "halfExtents": [1, 1, 1],
     "principal": inertia_box(6.0, [1, 1, 1])},
    {"kind": "box", "mass": 3.0, "halfExtents": [2, 0.5, 0.25],
     "principal": inertia_box(3.0, [2, 0.5, 0.25])},
    {"kind": "sphere", "mass": 5.0, "radius": 2.0,
     "principal": [0.4 * 5.0 * 4.0] * 3},
    {"kind": "cylinderY", "mass": 2.0, "radius": 1.0, "height": 3.0,
     "principal": [2.0 / 12.0 * (3.0 + 9.0), 0.5 * 2.0, 2.0 / 12.0 * (3.0 + 9.0)]},
    {"kind": "capsuleY", "mass": 5.0, "radius": 0.5, "height": 3.0,
     "principal": inertia_capsule(5.0, 0.5, 3.0)},
]

def obb_axes(quat):
    return [quat_rotate(quat, axis) for axis in ([1, 0, 0], [0, 1, 0], [0, 0, 1])]

def dot3(a, b):
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

def cross3(a, b):
    return [a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0]]

def projected_radius(obb, axis):
    axes = obb_axes(obb["quat"])
    return sum(abs(dot3(axes[i], axis)) * obb["halfExtents"][i] for i in range(3))

def sat_obb(a, b):
    axes_a = obb_axes(a["quat"])
    axes_b = obb_axes(b["quat"])
    delta = [a["center"][i] - b["center"][i] for i in range(3)]
    candidates = list(axes_a) + list(axes_b)
    for axis_a in axes_a:
        for axis_b in axes_b:
            candidates.append(cross3(axis_a, axis_b))
    best = None
    for axis in candidates:
        length = math.sqrt(dot3(axis, axis))
        if length < 1e-9:
            continue
        unit = [x / length for x in axis]
        overlap = (projected_radius(a, unit) + projected_radius(b, unit)
                   - abs(dot3(delta, unit)))
        if overlap <= 0:
            return None
        if best is None or overlap < best[1]:
            sign = 1.0 if dot3(delta, unit) >= 0 else -1.0
            best = ([x * sign for x in unit], overlap)
    return {"normal": best[0], "depth": best[1]}

def obb(center, half, axis, angle):
    return {"center": center, "halfExtents": half,
            "quat": quat_axis_angle(axis, angle)}

sat_cases = []
for a, b in [
    (obb([0, 0, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0),
     obb([0.75, 0, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0)),
    (obb([0, 0, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0),
     obb([2.0, 0, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0)),
    (obb([0, 0, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0),
     obb([1.1, 0, 0], [0.5, 0.5, 0.5], [0, 0, 1], math.pi / 4)),
    (obb([0, 0.9, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0),
     obb([0, 0, 0], [0.5, 0.5, 0.5], [0, 1, 0], 0.0)),
    (obb([0, 0, 0], [1.0, 0.3, 0.3], [0, 1, 0], 0.6),
     obb([0.8, 0.4, 0.2], [0.4, 0.4, 0.4], [1, 0, 0], 0.4)),
    (obb([0, 0, 0], [0.5, 0.5, 0.5], [1, 1, 0], 0.7),
     obb([0.9, 0.9, 0], [0.5, 0.5, 0.5], [0, 1, 1], -0.5)),
]:
    sat_cases.append({"a": a, "b": b, "expected": sat_obb(a, b)})

write("rotation.json", {
    "system": "rotation",
    "kotlinSource": "none yet (Kotlin world is translation-only); "
                    "independent Python implementation of the documented math",
    "rustCrate": "ma3d-physics (rotation, rigid6, cascade)",
    "comparison": "f64 reference vs f32 implementation, tolerance 1e-5",
    "axisAngle": rotation_cases,
    "eulerYxz": euler_cases,
    "slerp": slerp_cases,
    "inertia": inertia_cases,
    "satObb": sat_cases,
})
print("done")
