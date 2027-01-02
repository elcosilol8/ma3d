//! Cached archetype queries and chunked parallel iteration
//! (wave 9).
//!
//! [`World::query_entities`] re-tests every archetype against
//! the query filter on every call. With dozens of archetypes
//! and systems running per frame that is wasted work: the set
//! of matching archetypes only changes when a *new* archetype
//! is created, and archetypes in this world are append-only.
//! [`CachedQuery`] therefore remembers which archetype indices
//! matched and how many archetypes existed when it last looked;
//! refreshing scans only the archetypes created since. Entity
//! membership is still read live from the archetypes, so
//! creates/destroys/moves are always reflected exactly — the
//! cache only memoises the type-level match, never rows.
//!
//! On top of the cache:
//!
//! - typed two- and three-component iteration
//!   ([`CachedQuery::for_each2`], [`CachedQuery::for_each3`],
//!   mutable variants) — the shape real systems take
//!   (position+velocity, transform+sprite+material) without
//!   per-entity `get` lookups;
//! - change-filtered iteration
//!   ([`CachedQuery::changed_entities`]) combining the query
//!   filter with per-row change ticks;
//! - a deterministic chunk plan ([`CachedQuery::chunk_plan`])
//!   splitting matched rows into fixed-size chunks for the job
//!   scheduler, and [`CachedQuery::par_for_each_mut`] executing
//!   a mutable typed walk over scoped threads. Chunk boundaries
//!   depend only on row counts, never on thread timing, and
//!   each row is written by exactly one chunk, so parallel
//!   results are bit-identical to the serial walk (pinned by
//!   tests) — determinism survives parallelism.

use super::{ComponentId, Entity, Pod, Query, World};

impl Query {
    /// Query matching archetypes with at least one of `any`.
    #[must_use]
    pub fn any_of(any: &[ComponentId]) -> Self {
        Self {
            all: Vec::new(),
            any: any.to_vec(),
            none: Vec::new(),
        }
    }

    /// Adds an "at least one of" clause.
    #[must_use]
    pub fn with_any(mut self, any: &[ComponentId]) -> Self {
        self.any.extend_from_slice(any);
        self
    }

    /// Adds a "none of" clause (exclusion filter).
    #[must_use]
    pub fn with_none(mut self, none: &[ComponentId]) -> Self {
        self.none.extend_from_slice(none);
        self
    }

    /// Adds required components.
    #[must_use]
    pub fn with_all(mut self, all: &[ComponentId]) -> Self {
        self.all.extend_from_slice(all);
        self
    }
}

/// One deterministic slice of matched rows: `len` rows starting
/// at `start` inside archetype `archetype`. Chunks from
/// [`CachedQuery::chunk_plan`] are disjoint, ordered, and cover
/// every matched row exactly once.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QueryChunk {
    pub archetype: usize,
    pub start: usize,
    pub len: usize,
}

/// A [`Query`] with its matching-archetype set memoised.
/// Refresh is incremental over newly created archetypes.
#[derive(Debug, Clone)]
pub struct CachedQuery {
    query: Query,
    matched: Vec<usize>,
    seen_archetypes: usize,
    refreshes: u64,
    scanned_total: u64,
}

impl CachedQuery {
    #[must_use]
    pub fn new(query: Query) -> Self {
        Self {
            query,
            matched: Vec::new(),
            seen_archetypes: 0,
            refreshes: 0,
            scanned_total: 0,
        }
    }

    #[must_use]
    pub fn query(&self) -> &Query {
        &self.query
    }

    /// How many times the cache actually scanned new archetypes
    /// (diagnostics: a healthy per-frame system refreshes once,
    /// then only when structural changes create archetypes).
    #[must_use]
    pub fn refresh_count(&self) -> u64 {
        self.refreshes
    }

    /// Total archetypes examined across all refreshes. With the
    /// cache this grows by new archetypes only; the uncached
    /// path pays `archetypes * calls`.
    #[must_use]
    pub fn scanned_total(&self) -> u64 {
        self.scanned_total
    }

    /// Brings the matched set up to date, scanning only
    /// archetypes created since the last refresh. Returns how
    /// many archetypes were scanned this time (0 = cache hit).
    pub fn refresh(&mut self, world: &World) -> usize {
        let total = world.archetype_total();
        if total == self.seen_archetypes {
            return 0;
        }
        // Archetypes are append-only, so indices below
        // seen_archetypes keep their type sets forever. A total
        // smaller than seen means a different world: rebuild.
        if total < self.seen_archetypes {
            self.matched.clear();
            self.seen_archetypes = 0;
        }
        let mut scanned = 0usize;
        for index in self.seen_archetypes..total {
            scanned += 1;
            if let Some(types) = world.archetype_types(index) {
                if self.query.matches(types) {
                    self.matched.push(index);
                }
            }
        }
        self.seen_archetypes = total;
        self.refreshes += 1;
        self.scanned_total += scanned as u64;
        scanned
    }

    /// Matching archetype indices, ascending (creation order).
    pub fn matched_archetypes(&mut self, world: &World) -> &[usize] {
        self.refresh(world);
        &self.matched
    }

    /// All entities matching the query, archetype creation
    /// order, rows in storage order — identical to
    /// [`World::query_entities`], without re-matching types.
    pub fn entities(&mut self, world: &World) -> Vec<Entity> {
        self.refresh(world);
        let mut out = Vec::new();
        for &index in &self.matched {
            if let Some(entities) = world.archetype_entities(index) {
                out.extend_from_slice(entities);
            }
        }
        out
    }

    pub fn count(&mut self, world: &World) -> usize {
        self.refresh(world);
        self.matched
            .iter()
            .filter_map(|&index| world.archetype_entities(index))
            .map(<[Entity]>::len)
            .sum()
    }

    pub fn is_empty(&mut self, world: &World) -> bool {
        self.count(world) == 0
    }

    /// First matching entity in iteration order, if any.
    pub fn first(&mut self, world: &World) -> Option<Entity> {
        self.refresh(world);
        self.matched
            .iter()
            .filter_map(|&index| world.archetype_entities(index))
            .find_map(|entities| entities.first().copied())
    }

    /// Entities matching the query whose `component` row changed
    /// after `since_tick`, in iteration order. Combines the
    /// archetype filter with change detection (the
    /// render-sync / replication-delta shape).
    pub fn changed_entities(
        &mut self,
        world: &World,
        component: ComponentId,
        since_tick: u64,
    ) -> Vec<Entity> {
        self.refresh(world);
        let mut out = Vec::new();
        for &index in &self.matched {
            let Some(entities) = world.archetype_entities(index) else {
                continue;
            };
            let Some((_, changed_at)) = world.archetype_column(index, component) else {
                continue;
            };
            for (row, &entity) in entities.iter().enumerate() {
                if changed_at.get(row).is_some_and(|&tick| tick > since_tick) {
                    out.push(entity);
                }
            }
        }
        out
    }

    /// Typed two-component walk over matched archetypes. Rows
    /// are visited in the deterministic iteration order;
    /// archetypes missing either component (possible when the
    /// query's `all` does not name them) are skipped.
    pub fn for_each2<A: Pod, B: Pod, F: FnMut(Entity, A, B)>(
        &mut self,
        world: &World,
        component_a: ComponentId,
        component_b: ComponentId,
        mut visitor: F,
    ) -> usize {
        self.refresh(world);
        let mut visited = 0usize;
        for &index in &self.matched {
            let Some(entities) = world.archetype_entities(index) else {
                continue;
            };
            let (Some((data_a, _)), Some((data_b, _))) = (
                world.archetype_column(index, component_a),
                world.archetype_column(index, component_b),
            ) else {
                continue;
            };
            if data_a.len() != entities.len() * A::SIZE || data_b.len() != entities.len() * B::SIZE
            {
                continue;
            }
            for (row, &entity) in entities.iter().enumerate() {
                let a = A::read_from(&data_a[row * A::SIZE..(row + 1) * A::SIZE]);
                let b = B::read_from(&data_b[row * B::SIZE..(row + 1) * B::SIZE]);
                visitor(entity, a, b);
                visited += 1;
            }
        }
        visited
    }

    /// Typed three-component walk; see [`Self::for_each2`].
    pub fn for_each3<A: Pod, B: Pod, C: Pod, F: FnMut(Entity, A, B, C)>(
        &mut self,
        world: &World,
        component_a: ComponentId,
        component_b: ComponentId,
        component_c: ComponentId,
        mut visitor: F,
    ) -> usize {
        self.refresh(world);
        let mut visited = 0usize;
        for &index in &self.matched {
            let Some(entities) = world.archetype_entities(index) else {
                continue;
            };
            let (Some((data_a, _)), Some((data_b, _)), Some((data_c, _))) = (
                world.archetype_column(index, component_a),
                world.archetype_column(index, component_b),
                world.archetype_column(index, component_c),
            ) else {
                continue;
            };
            if data_a.len() != entities.len() * A::SIZE
                || data_b.len() != entities.len() * B::SIZE
                || data_c.len() != entities.len() * C::SIZE
            {
                continue;
            }
            for (row, &entity) in entities.iter().enumerate() {
                let a = A::read_from(&data_a[row * A::SIZE..(row + 1) * A::SIZE]);
                let b = B::read_from(&data_b[row * B::SIZE..(row + 1) * B::SIZE]);
                let c = C::read_from(&data_c[row * C::SIZE..(row + 1) * C::SIZE]);
                visitor(entity, a, b, c);
                visited += 1;
            }
        }
        visited
    }

    /// Mutable typed walk over one component within matched
    /// archetypes (integrate-in-place shape). Stamps visited
    /// rows with the current tick. Returns rows visited.
    pub fn for_each_mut<A: Pod, F: FnMut(Entity, &mut A)>(
        &mut self,
        world: &mut World,
        component: ComponentId,
        mut visitor: F,
    ) -> usize {
        self.refresh(world);
        if world.component_size(component) != Some(A::SIZE) {
            return 0;
        }
        let tick = world.tick();
        let matched = self.matched.clone();
        let mut visited = 0usize;
        for index in matched {
            let Some((entities, data, changed_at)) = world.archetype_column_mut(index, component)
            else {
                continue;
            };
            for (row, &entity) in entities.iter().enumerate() {
                let mut value = A::read_from(&data[row * A::SIZE..(row + 1) * A::SIZE]);
                visitor(entity, &mut value);
                value.write_to(&mut data[row * A::SIZE..(row + 1) * A::SIZE]);
                changed_at[row] = tick;
                visited += 1;
            }
        }
        visited
    }

    /// Deterministic chunk plan: matched rows split into chunks
    /// of at most `chunk_size`, archetype by archetype. The plan
    /// depends only on row counts, so a job scheduler executing
    /// chunks in any order still produces identical results as
    /// long as chunks write disjoint rows.
    pub fn chunk_plan(&mut self, world: &World, chunk_size: usize) -> Vec<QueryChunk> {
        self.refresh(world);
        let chunk_size = chunk_size.max(1);
        let mut chunks = Vec::new();
        for &index in &self.matched {
            let Some(entities) = world.archetype_entities(index) else {
                continue;
            };
            let mut start = 0usize;
            while start < entities.len() {
                let len = chunk_size.min(entities.len() - start);
                chunks.push(QueryChunk {
                    archetype: index,
                    start,
                    len,
                });
                start += len;
            }
        }
        chunks
    }

    /// Parallel mutable typed walk over matched archetypes using
    /// scoped threads. Rows are partitioned by
    /// [`Self::chunk_plan`] with a chunk size derived from
    /// `threads`; each chunk writes disjoint rows, so the
    /// result is bit-identical to [`Self::for_each_mut`] with
    /// the same visitor (the visitor must be a pure per-row
    /// function — that is the contract, as with ECS jobs).
    /// Stamps visited rows with the current tick.
    pub fn par_for_each_mut<A, F>(
        &mut self,
        world: &mut World,
        component: ComponentId,
        threads: usize,
        visitor: F,
    ) -> usize
    where
        A: Pod + Send,
        F: Fn(Entity, &mut A) + Sync,
    {
        self.refresh(world);
        if world.component_size(component) != Some(A::SIZE) || A::SIZE == 0 {
            return 0;
        }
        let threads = threads.max(1);
        let tick = world.tick();
        let matched = self.matched.clone();
        let mut visited = 0usize;
        for index in matched {
            let Some((entities, data, changed_at)) = world.archetype_column_mut(index, component)
            else {
                continue;
            };
            let rows = entities.len();
            if rows == 0 {
                continue;
            }
            visited += rows;
            if threads == 1 || rows < 4096 {
                for (row, &entity) in entities.iter().enumerate() {
                    let mut value = A::read_from(&data[row * A::SIZE..(row + 1) * A::SIZE]);
                    visitor(entity, &mut value);
                    value.write_to(&mut data[row * A::SIZE..(row + 1) * A::SIZE]);
                    changed_at[row] = tick;
                }
                continue;
            }
            let chunk_rows = rows.div_ceil(threads);
            let visitor_ref = &visitor;
            std::thread::scope(|scope| {
                let mut data_rest: &mut [u8] = data;
                let mut changed_rest: &mut [u64] = changed_at;
                let mut entities_rest: &[Entity] = &entities;
                while !entities_rest.is_empty() {
                    let take = chunk_rows.min(entities_rest.len());
                    let (data_chunk, data_tail) = data_rest.split_at_mut(take * A::SIZE);
                    let (changed_chunk, changed_tail) = changed_rest.split_at_mut(take);
                    let (entities_chunk, entities_tail) = entities_rest.split_at(take);
                    data_rest = data_tail;
                    changed_rest = changed_tail;
                    entities_rest = entities_tail;
                    scope.spawn(move || {
                        for (row, &entity) in entities_chunk.iter().enumerate() {
                            let mut value =
                                A::read_from(&data_chunk[row * A::SIZE..(row + 1) * A::SIZE]);
                            visitor_ref(entity, &mut value);
                            value.write_to(&mut data_chunk[row * A::SIZE..(row + 1) * A::SIZE]);
                            changed_chunk[row] = tick;
                        }
                    });
                }
            });
        }
        visited
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bytes3(v: [f32; 3]) -> [u8; 12] {
        let mut out = [0u8; 12];
        for i in 0..3 {
            out[i * 4..i * 4 + 4].copy_from_slice(&v[i].to_le_bytes());
        }
        out
    }

    struct Fixture {
        world: World,
        pos: ComponentId,
        vel: ComponentId,
        health: ComponentId,
        tag: ComponentId,
    }

    fn fixture() -> Fixture {
        let mut world = World::new();
        let pos = world.register_component("Position", 12).unwrap();
        let vel = world.register_component("Velocity", 12).unwrap();
        let health = world.register_component("Health", 4).unwrap();
        let tag = world.register_component("Frozen", 0).unwrap();
        Fixture {
            world,
            pos,
            vel,
            health,
            tag,
        }
    }

    #[test]
    fn cached_matches_uncached_and_refreshes_incrementally() {
        let mut f = fixture();
        let mut cached = CachedQuery::new(Query::all(&[f.pos, f.vel]));
        // Empty world.
        assert_eq!(cached.entities(&f.world), Vec::<Entity>::new());
        assert_eq!(cached.refresh(&f.world), 0, "second refresh is a cache hit");

        let e1 = f
            .world
            .create_entity(&[
                (f.pos, &bytes3([1.0, 0.0, 0.0])),
                (f.vel, &bytes3([0.0, 1.0, 0.0])),
            ])
            .unwrap();
        let _e2 = f
            .world
            .create_entity(&[(f.pos, &bytes3([2.0, 0.0, 0.0]))])
            .unwrap();
        let scanned = cached.refresh(&f.world);
        assert_eq!(scanned, 2, "only the two new archetypes scanned");
        assert_eq!(cached.entities(&f.world), vec![e1]);
        assert_eq!(
            cached.entities(&f.world),
            f.world.query_entities(&Query::all(&[f.pos, f.vel]))
        );
        // More entities in existing archetypes: no rescan, live rows.
        let e3 = f
            .world
            .create_entity(&[
                (f.pos, &bytes3([3.0, 0.0, 0.0])),
                (f.vel, &bytes3([0.0, 0.0, 1.0])),
            ])
            .unwrap();
        assert_eq!(cached.refresh(&f.world), 0);
        assert_eq!(cached.entities(&f.world), vec![e1, e3]);
        assert_eq!(cached.count(&f.world), 2);
        assert_eq!(cached.first(&f.world), Some(e1));
        // Destroy reflected live.
        assert!(f.world.destroy_entity(e1));
        assert_eq!(cached.entities(&f.world), vec![e3]);
        // Structural move creating a new archetype: one scan.
        f.world.set(e3, f.health, &50i32.to_le_bytes()).unwrap();
        assert_eq!(cached.refresh(&f.world), 1);
        assert_eq!(cached.entities(&f.world), vec![e3]);
    }

    #[test]
    fn any_none_filters() {
        let mut f = fixture();
        let mover = f
            .world
            .create_entity(&[
                (f.pos, &bytes3([0.0; 3])),
                (f.vel, &bytes3([1.0, 0.0, 0.0])),
            ])
            .unwrap();
        let frozen_mover = f
            .world
            .create_entity(&[
                (f.pos, &bytes3([0.0; 3])),
                (f.vel, &bytes3([1.0, 0.0, 0.0])),
                (f.tag, &[]),
            ])
            .unwrap();
        let _static_pos = f
            .world
            .create_entity(&[(f.pos, &bytes3([0.0; 3]))])
            .unwrap();
        let mut cached = CachedQuery::new(
            Query::all(&[f.pos])
                .with_any(&[f.vel, f.health])
                .with_none(&[f.tag]),
        );
        assert_eq!(cached.entities(&f.world), vec![mover]);
        assert_ne!(cached.entities(&f.world), vec![frozen_mover]);
        let mut any_cached = CachedQuery::new(Query::any_of(&[f.health, f.tag]));
        assert_eq!(any_cached.entities(&f.world), vec![frozen_mover]);
    }

    #[test]
    fn for_each2_and_3_typed() {
        let mut f = fixture();
        for i in 0..10 {
            f.world
                .create_entity(&[
                    (f.pos, &bytes3([i as f32, 0.0, 0.0])),
                    (f.vel, &bytes3([1.0, 0.0, 0.0])),
                    (f.health, &(100i32 - i).to_le_bytes()),
                ])
                .unwrap();
        }
        let mut cached = CachedQuery::new(Query::all(&[f.pos, f.vel]));
        let mut sum_x = 0.0f32;
        let visited =
            cached.for_each2::<[f32; 3], [f32; 3], _>(&f.world, f.pos, f.vel, |_, p, v| {
                sum_x += p[0] + v[0];
            });
        assert_eq!(visited, 10);
        assert_eq!(sum_x, 45.0 + 10.0);
        let mut sum_health = 0i32;
        let visited = cached.for_each3::<[f32; 3], [f32; 3], i32, _>(
            &f.world,
            f.pos,
            f.vel,
            f.health,
            |_, _, _, h| sum_health += h,
        );
        assert_eq!(visited, 10);
        assert_eq!(sum_health, 955);
    }

    #[test]
    fn for_each_mut_integrates_and_stamps() {
        let mut f = fixture();
        let e = f
            .world
            .create_entity(&[
                (f.pos, &bytes3([0.0, 0.0, 0.0])),
                (f.vel, &bytes3([2.0, 0.0, 0.0])),
            ])
            .unwrap();
        f.world.advance_tick();
        let mut cached = CachedQuery::new(Query::all(&[f.pos]));
        let visited = cached.for_each_mut::<[f32; 3], _>(&mut f.world, f.pos, |_, p| {
            p[0] += 2.0 * 0.5;
        });
        assert_eq!(visited, 1);
        assert_eq!(
            f.world.get_typed::<[f32; 3]>(e, f.pos),
            Some([1.0, 0.0, 0.0])
        );
        assert_eq!(f.world.changed_at(e, f.pos), Some(1));
    }

    #[test]
    fn changed_entities_combines_filter_and_ticks() {
        let mut f = fixture();
        let a = f
            .world
            .create_entity(&[(f.pos, &bytes3([0.0; 3])), (f.vel, &bytes3([0.0; 3]))])
            .unwrap();
        let b = f
            .world
            .create_entity(&[
                (f.pos, &bytes3([1.0, 0.0, 0.0])),
                (f.vel, &bytes3([0.0; 3])),
            ])
            .unwrap();
        let _c = f
            .world
            .create_entity(&[(f.pos, &bytes3([2.0, 0.0, 0.0]))])
            .unwrap();
        f.world.advance_tick();
        f.world
            .write_in_place(b, f.pos, &bytes3([9.0, 0.0, 0.0]))
            .unwrap();
        let mut cached = CachedQuery::new(Query::all(&[f.pos, f.vel]));
        assert_eq!(cached.changed_entities(&f.world, f.pos, 0), vec![b]);
        assert_eq!(
            cached.changed_entities(&f.world, f.pos, 1),
            Vec::<Entity>::new()
        );
        let _ = a;
    }

    #[test]
    fn chunk_plan_covers_rows_exactly() {
        let mut f = fixture();
        for i in 0..100 {
            f.world
                .create_entity(&[
                    (f.pos, &bytes3([i as f32, 0.0, 0.0])),
                    (f.vel, &bytes3([0.0; 3])),
                ])
                .unwrap();
        }
        for i in 0..30 {
            f.world
                .create_entity(&[(f.pos, &bytes3([i as f32, 0.0, 0.0]))])
                .unwrap();
        }
        let mut cached = CachedQuery::new(Query::all(&[f.pos]));
        let chunks = cached.chunk_plan(&f.world, 16);
        let total: usize = chunks.iter().map(|chunk| chunk.len).sum();
        assert_eq!(total, 130);
        assert!(chunks.iter().all(|chunk| chunk.len <= 16 && chunk.len > 0));
        // Disjoint + ordered within each archetype.
        for pair in chunks.windows(2) {
            if pair[0].archetype == pair[1].archetype {
                assert_eq!(pair[0].start + pair[0].len, pair[1].start);
            }
        }
        assert!(cached.chunk_plan(&f.world, 0).iter().all(|c| c.len == 1));
    }

    #[test]
    fn parallel_walk_matches_serial_bit_exact() {
        let build = || {
            let mut f = fixture();
            for i in 0..50_000 {
                f.world
                    .create_entity(&[
                        (f.pos, &bytes3([i as f32 * 0.001, 1.0, -2.0])),
                        (f.vel, &bytes3([0.5, 0.25, 0.125])),
                    ])
                    .unwrap();
            }
            f
        };
        let mut serial = build();
        let mut parallel = build();
        let mut q1 = CachedQuery::new(Query::all(&[serial.pos, serial.vel]));
        let mut q2 = CachedQuery::new(Query::all(&[parallel.pos, parallel.vel]));
        let n1 = q1.for_each_mut::<[f32; 3], _>(&mut serial.world, serial.pos, |_, p| {
            p[0] = p[0] * 1.5 + p[1];
            p[1] -= 0.25;
            p[2] *= -0.5;
        });
        let n2 =
            q2.par_for_each_mut::<[f32; 3], _>(&mut parallel.world, parallel.pos, 4, |_, p| {
                p[0] = p[0] * 1.5 + p[1];
                p[1] -= 0.25;
                p[2] *= -0.5;
            });
        assert_eq!(n1, n2);
        assert_eq!(serial.world.snapshot(), parallel.world.snapshot());
    }
}
