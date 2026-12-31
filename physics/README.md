# physics

Deterministic fixed-step physics for Ma3d (Fase 1+2). Depends on `math` and
`ecs`. Right-handed, Y up, metres, radians.

## Pieces

- **Shapes + collisions** (`Shapes.kt`, `Collisions.kt`): `Sphere`, `Aabb`,
  `Plane`, `Capsule`; `Collisions.collide(a, b)` returns `Collision(normal,
  depth, point)` or null. Normal = direction to move the FIRST shape to
  separate; exactly touching is not a collision.
- **Rigid bodies** (`RigidBody.kt`): `PhysicsWorld(gravity, fixedTimeStep)`,
  `addSphere` / `addBox`, `addStaticPlane` / `addStaticBox`, `step()` (exactly
  one fixed step, semi-implicit Euler), `advance(frameDt)` accumulator,
  restitution + Coulomb-style friction vs statics, sphere-vs-sphere impulses,
  `contacts()` from the last step, `stateHash()` (FNV-1a over step count and
  body position/velocity bits) for replay checks, `raycast()`.
- **Character controller** (`CharacterController.kt`): capsule, feet position,
  `CharacterInput(move: Vec2 /* x=strafe, y=forward */, yawRadians, jump, run)`,
  `CharacterTuning` as plain data (Rotlang can feed it), gravity, jump with
  coyote time + input buffer, ground/slope limit, step-up, ground snap,
  wall slide, ceiling cancel, `animState()` / `rigState()` placeholder rig
  state (IDLE/WALK/RUN/AIRBORNE from speed). `step(input, world)` uses the
  world's statics and fixed timestep.
- **Raycast** (`Raycast.kt`): `Ray` (direction normalized), `Raycasts.raySphere`
  / `rayAabb` / `rayPlane`, nearest hit via `PhysicsWorld.raycast`. Origin
  inside a sphere/AABB reports distance 0; planes are double-sided.
- **Triggers** (`Triggers.kt`): `AabbTrigger` / `SphereTrigger` volumes,
  `TriggerSystem.update(step, actors)` returns ENTER/EXIT events sorted by
  (volumeId, actorId). Removing an actor/volume emits EXIT on next update.
  This is the pickup path: update with the character capsule each fixed step.
- **ECS bridge** (`EcsSync.kt`): `PhysicsBodyComponent(bodyId)` +
  `syncPhysicsPositions(ecs, world)` writes `PhysicsPositionComponent`.

## Determinism

Bodies, statics, volumes and actors are processed in ascending id/index order
from insertion-ordered lists. No wall-clock, no hash-map iteration in the
step. Same construction + same per-step inputs => bit-identical state on the
same JVM; covered by a 10,000-step seeded test comparing `stateHash()` and
full body states across two runs.

## Honest limits

- No rotation/torque/inertia: AABB bodies stay axis-aligned and do not collide
  with other dynamic bodies (only sphere-vs-sphere impulses exist).
- No sleeping, no continuous collision: very fast bodies can tunnel through
  thin statics; keep walls thick relative to per-step travel.
- Character does not push rigid bodies and ignores dynamic bodies; no moving
  platforms. Slope handling is basic (ground test + slide), not full
  slope-velocity projection. Step-up is AABB-only.
- Capsule-vs-AABB deep penetration uses the minimum axis-aligned exit
  (conservative depth; a diagonal exit can be shorter in corner cases).
- No capsule raycast yet.
