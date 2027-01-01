//! Broadphase collision pair generation: three deterministic
//! strategies sharing one contract (Kotlin `Broadphase.kt`).
//!
//! Given `(id, AABB)` entries they return every pair of ids whose
//! AABBs overlap, sorted ascending by `(first, second)` with
//! `first < second`, duplicates removed. Determinism is a hard
//! requirement (replay), so no hash-map iteration order ever leaks
//! into the output: candidate pairs are collected in a sorted set.
//!
//! - [`SweepAndPrune`]: sort endpoints on one axis, sweep with an
//!   active list. Best when bodies are spread along the axis.
//! - [`UniformGrid`]: spatial hash grid; best for uniform body sizes.
//! - [`BruteForceBroadphase`]: O(n^2) reference used to validate the
//!   other two in tests (and fine for tiny scenes).

use super::{Aabb, PhysicsError, PhysicsResult, Vec3};
use std::collections::{BTreeSet, HashMap, HashSet};

/// One broadphase input: a body id and its world AABB.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BroadphaseEntry {
    pub id: i32,
    pub aabb: Aabb,
}

impl BroadphaseEntry {
    pub fn new(id: i32, aabb: Aabb) -> PhysicsResult<Self> {
        if id < 0 {
            return Err(PhysicsError("entry id must be >= 0"));
        }
        Ok(Self { id, aabb })
    }
}

/// An overlapping pair of entry ids, always with `first < second`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct BroadphasePair {
    pub first: i32,
    pub second: i32,
}

impl BroadphasePair {
    #[must_use]
    pub fn of(a: i32, b: i32) -> Self {
        if a < b {
            Self {
                first: a,
                second: b,
            }
        } else {
            Self {
                first: b,
                second: a,
            }
        }
    }
}

/// The broadphase contract shared by all strategies.
pub trait Broadphase {
    /// All overlapping pairs among `entries`, sorted, no duplicates.
    fn pairs(&self, entries: &[BroadphaseEntry]) -> PhysicsResult<Vec<BroadphasePair>>;

    /// Ids whose AABB overlaps `query`, ascending, excluding
    /// `exclude_id` (-1 excludes nothing).
    fn query(
        &self,
        entries: &[BroadphaseEntry],
        query: &Aabb,
        exclude_id: i32,
    ) -> PhysicsResult<Vec<i32>>;
}

/// AABB overlap test shared by every broadphase (touching counts).
#[derive(Debug)]
pub struct AabbOverlap;

impl AabbOverlap {
    #[must_use]
    pub fn overlaps(a: &Aabb, b: &Aabb) -> bool {
        a.min.x <= b.max.x
            && b.min.x <= a.max.x
            && a.min.y <= b.max.y
            && b.min.y <= a.max.y
            && a.min.z <= b.max.z
            && b.min.z <= a.max.z
    }

    /// Overlap volume; 0 when the boxes only touch or are separated.
    #[must_use]
    pub fn overlap_volume(a: &Aabb, b: &Aabb) -> f32 {
        let dx = a.max.x.min(b.max.x) - a.min.x.max(b.min.x);
        let dy = a.max.y.min(b.max.y) - a.min.y.max(b.min.y);
        let dz = a.max.z.min(b.max.z) - a.min.z.max(b.min.z);
        if dx <= 0.0 || dy <= 0.0 || dz <= 0.0 {
            return 0.0;
        }
        dx * dy * dz
    }

    /// Intersection box, or `None` when separated.
    #[must_use]
    pub fn intersection(a: &Aabb, b: &Aabb) -> Option<Aabb> {
        let min = a.min.component_max(b.min);
        let max = a.max.component_min(b.max);
        if min.x > max.x || min.y > max.y || min.z > max.z {
            return None;
        }
        Some(Aabb::from_min_max_unchecked(min, max))
    }

    /// Smallest box containing both inputs.
    #[must_use]
    pub fn union(a: &Aabb, b: &Aabb) -> Aabb {
        Aabb::from_min_max_unchecked(a.min.component_min(b.min), a.max.component_max(b.max))
    }

    /// Surface area, the SAH cost metric for BVH-style structures.
    #[must_use]
    pub fn surface_area(a: &Aabb) -> f32 {
        let s = a.size();
        2.0 * (s.x * s.y + s.y * s.z + s.z * s.x)
    }

    #[must_use]
    pub fn volume(a: &Aabb) -> f32 {
        let s = a.size();
        s.x * s.y * s.z
    }

    /// Squared distance from `point` to the box; 0 when inside.
    #[must_use]
    pub fn distance_squared(a: &Aabb, point: Vec3) -> f32 {
        let closest = a.closest_point(point);
        (point - closest).length_squared()
    }

    #[must_use]
    pub fn distance(a: &Aabb, point: Vec3) -> f32 {
        Self::distance_squared(a, point).sqrt()
    }
}

fn validate_entries(entries: &[BroadphaseEntry]) -> PhysicsResult<()> {
    let mut seen = HashSet::with_capacity(entries.len());
    for entry in entries {
        if entry.id < 0 {
            return Err(PhysicsError("entry id must be >= 0"));
        }
        if !seen.insert(entry.id) {
            return Err(PhysicsError("duplicate broadphase entry id"));
        }
    }
    Ok(())
}

fn query_linear(entries: &[BroadphaseEntry], query: &Aabb, exclude_id: i32) -> Vec<i32> {
    let mut out: Vec<i32> = entries
        .iter()
        .filter(|e| e.id != exclude_id && AabbOverlap::overlaps(&e.aabb, query))
        .map(|e| e.id)
        .collect();
    out.sort_unstable();
    out
}

/// O(n^2) reference broadphase.
#[derive(Debug, Default, Clone, Copy)]
pub struct BruteForceBroadphase;

impl Broadphase for BruteForceBroadphase {
    fn pairs(&self, entries: &[BroadphaseEntry]) -> PhysicsResult<Vec<BroadphasePair>> {
        validate_entries(entries)?;
        let mut out = Vec::new();
        for i in 0..entries.len() {
            for j in i + 1..entries.len() {
                if AabbOverlap::overlaps(&entries[i].aabb, &entries[j].aabb) {
                    out.push(BroadphasePair::of(entries[i].id, entries[j].id));
                }
            }
        }
        out.sort_unstable();
        Ok(out)
    }

    fn query(
        &self,
        entries: &[BroadphaseEntry],
        query: &Aabb,
        exclude_id: i32,
    ) -> PhysicsResult<Vec<i32>> {
        validate_entries(entries)?;
        Ok(query_linear(entries, query, exclude_id))
    }
}

/// Sweep and prune on one axis (0 = X, 1 = Y, 2 = Z). Endpoints are
/// sorted by `(value, is_max, id)` so ties resolve deterministically;
/// a pair becomes a candidate while intervals overlap on the sweep
/// axis and is confirmed with a full AABB test.
#[derive(Debug, Clone, Copy, Default)]
pub struct SweepAndPrune {
    pub axis: usize,
}

impl SweepAndPrune {
    pub fn new(axis: usize) -> PhysicsResult<Self> {
        if axis > 2 {
            return Err(PhysicsError("axis must be 0, 1 or 2"));
        }
        Ok(Self { axis })
    }
}

/// Axis with the largest spread of centres; usually the best sweep
/// axis (Kotlin `SweepAndPrune.bestAxis`).
#[must_use]
pub fn best_axis(entries: &[BroadphaseEntry]) -> usize {
    if entries.is_empty() {
        return 0;
    }
    let mut best = 0usize;
    let mut best_spread = -1.0f32;
    for axis in 0..3 {
        let mut min = f32::MAX;
        let mut max = -f32::MAX;
        for entry in entries {
            let c = entry.aabb.center().component(axis);
            if c < min {
                min = c;
            }
            if c > max {
                max = c;
            }
        }
        let spread = max - min;
        if spread > best_spread {
            best_spread = spread;
            best = axis;
        }
    }
    best
}

impl Broadphase for SweepAndPrune {
    fn pairs(&self, entries: &[BroadphaseEntry]) -> PhysicsResult<Vec<BroadphasePair>> {
        validate_entries(entries)?;
        if entries.len() < 2 {
            return Ok(Vec::new());
        }
        // (value, is_max, id, entry_index)
        let mut endpoints: Vec<(f32, bool, i32, usize)> = Vec::with_capacity(entries.len() * 2);
        for (index, entry) in entries.iter().enumerate() {
            endpoints.push((entry.aabb.min.component(self.axis), false, entry.id, index));
            endpoints.push((entry.aabb.max.component(self.axis), true, entry.id, index));
        }
        endpoints.sort_by(|a, b| {
            a.0.partial_cmp(&b.0)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then(a.1.cmp(&b.1))
                .then(a.2.cmp(&b.2))
        });
        let mut active: Vec<usize> = Vec::new();
        let mut found: BTreeSet<BroadphasePair> = BTreeSet::new();
        for (_, is_max, _, entry_index) in endpoints {
            if !is_max {
                let entry = &entries[entry_index];
                for &other_index in &active {
                    let other = &entries[other_index];
                    if AabbOverlap::overlaps(&entry.aabb, &other.aabb) {
                        found.insert(BroadphasePair::of(entry.id, other.id));
                    }
                }
                active.push(entry_index);
            } else if let Some(pos) = active.iter().position(|&i| i == entry_index) {
                active.remove(pos);
            }
        }
        Ok(found.into_iter().collect())
    }

    fn query(
        &self,
        entries: &[BroadphaseEntry],
        query: &Aabb,
        exclude_id: i32,
    ) -> PhysicsResult<Vec<i32>> {
        validate_entries(entries)?;
        Ok(query_linear(entries, query, exclude_id))
    }
}

/// Uniform spatial hash grid. Each entry is inserted into every cell
/// its AABB touches; pairs sharing a cell are confirmed with a full
/// overlap test. `cell_size` should be near the typical body diameter.
#[derive(Debug, Clone, Copy)]
pub struct UniformGrid {
    pub cell_size: f32,
}

impl UniformGrid {
    pub fn new(cell_size: f32) -> PhysicsResult<Self> {
        if !cell_size.is_finite() || cell_size <= 0.0 {
            return Err(PhysicsError("cellSize must be positive and finite"));
        }
        Ok(Self { cell_size })
    }

    fn cell_coord(self, value: f32) -> i32 {
        (value / self.cell_size).floor() as i32
    }

    fn cells_for(self, aabb: &Aabb) -> Vec<(i32, i32, i32)> {
        let (x0, x1) = (self.cell_coord(aabb.min.x), self.cell_coord(aabb.max.x));
        let (y0, y1) = (self.cell_coord(aabb.min.y), self.cell_coord(aabb.max.y));
        let (z0, z1) = (self.cell_coord(aabb.min.z), self.cell_coord(aabb.max.z));
        let mut cells = Vec::new();
        for x in x0..=x1 {
            for y in y0..=y1 {
                for z in z0..=z1 {
                    cells.push((x, y, z));
                }
            }
        }
        cells
    }

    /// Number of cells an AABB would occupy; a tuning diagnostic.
    #[must_use]
    pub fn cell_count_for(&self, aabb: &Aabb) -> usize {
        self.cells_for(aabb).len()
    }
}

/// Heuristic cell size: mean body diameter (largest extent), clamped
/// to a sane range. Returns 1 for an empty scene.
#[must_use]
pub fn suggested_cell_size(entries: &[BroadphaseEntry]) -> f32 {
    if entries.is_empty() {
        return 1.0;
    }
    let mut sum = 0.0f32;
    for entry in entries {
        let s = entry.aabb.size();
        sum += s.x.max(s.y).max(s.z);
    }
    let mean = sum / entries.len() as f32;
    mean.clamp(0.05, 100.0)
}

impl Broadphase for UniformGrid {
    fn pairs(&self, entries: &[BroadphaseEntry]) -> PhysicsResult<Vec<BroadphasePair>> {
        validate_entries(entries)?;
        if entries.len() < 2 {
            return Ok(Vec::new());
        }
        let mut grid: HashMap<(i32, i32, i32), Vec<usize>> = HashMap::new();
        for (index, entry) in entries.iter().enumerate() {
            for cell in self.cells_for(&entry.aabb) {
                grid.entry(cell).or_default().push(index);
            }
        }
        let mut found: BTreeSet<BroadphasePair> = BTreeSet::new();
        for indices in grid.values() {
            for i in 0..indices.len() {
                for j in i + 1..indices.len() {
                    let a = &entries[indices[i]];
                    let b = &entries[indices[j]];
                    if a.id == b.id {
                        continue;
                    }
                    let pair = BroadphasePair::of(a.id, b.id);
                    if !found.contains(&pair) && AabbOverlap::overlaps(&a.aabb, &b.aabb) {
                        found.insert(pair);
                    }
                }
            }
        }
        Ok(found.into_iter().collect())
    }

    fn query(
        &self,
        entries: &[BroadphaseEntry],
        query: &Aabb,
        exclude_id: i32,
    ) -> PhysicsResult<Vec<i32>> {
        validate_entries(entries)?;
        let query_cells: HashSet<(i32, i32, i32)> = self.cells_for(query).into_iter().collect();
        let mut hits: BTreeSet<i32> = BTreeSet::new();
        for entry in entries {
            if entry.id == exclude_id {
                continue;
            }
            if !AabbOverlap::overlaps(&entry.aabb, query) {
                continue;
            }
            if self
                .cells_for(&entry.aabb)
                .iter()
                .any(|c| query_cells.contains(c))
            {
                hits.insert(entry.id);
            }
        }
        Ok(hits.into_iter().collect())
    }
}

/// Incremental pair tracker: diffs successive broadphase results into
/// added/removed pair events, the input contact manifolds and trigger
/// systems need. Deterministic: events are sorted.
#[derive(Debug, Default, Clone)]
pub struct PairTracker {
    current: BTreeSet<BroadphasePair>,
}

/// Pair diff produced by [`PairTracker::update`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PairDiff {
    pub added: Vec<BroadphasePair>,
    pub removed: Vec<BroadphasePair>,
    pub persisting: Vec<BroadphasePair>,
}

impl PairTracker {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    pub fn update(&mut self, pairs: &[BroadphasePair]) -> PairDiff {
        let next: BTreeSet<BroadphasePair> = pairs.iter().copied().collect();
        let added: Vec<_> = next.difference(&self.current).copied().collect();
        let removed: Vec<_> = self.current.difference(&next).copied().collect();
        let persisting: Vec<_> = next.intersection(&self.current).copied().collect();
        self.current = next;
        PairDiff {
            added,
            removed,
            persisting,
        }
    }

    #[must_use]
    pub fn current_pairs(&self) -> Vec<BroadphasePair> {
        self.current.iter().copied().collect()
    }

    pub fn clear(&mut self) {
        self.current.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(id: i32, min: [f32; 3], max: [f32; 3]) -> BroadphaseEntry {
        BroadphaseEntry::new(
            id,
            Aabb::new(
                Vec3::new(min[0], min[1], min[2]),
                Vec3::new(max[0], max[1], max[2]),
            )
            .unwrap(),
        )
        .unwrap()
    }

    fn scene() -> Vec<BroadphaseEntry> {
        vec![
            entry(0, [0.0, 0.0, 0.0], [1.0, 1.0, 1.0]),
            entry(1, [0.5, 0.5, 0.5], [1.5, 1.5, 1.5]),
            entry(2, [5.0, 5.0, 5.0], [6.0, 6.0, 6.0]),
            entry(3, [1.0, 0.0, 0.0], [2.0, 1.0, 1.0]), // touches 0, overlaps 1
            entry(4, [5.5, 5.0, 5.0], [6.5, 6.0, 6.0]),
        ]
    }

    #[test]
    fn all_strategies_agree() {
        let entries = scene();
        let expected = vec![
            BroadphasePair::of(0, 1),
            BroadphasePair::of(0, 3),
            BroadphasePair::of(1, 3),
            BroadphasePair::of(2, 4),
        ];
        assert_eq!(BruteForceBroadphase.pairs(&entries).unwrap(), expected);
        for axis in 0..3 {
            assert_eq!(
                SweepAndPrune::new(axis).unwrap().pairs(&entries).unwrap(),
                expected,
                "axis {axis}"
            );
        }
        for cell in [0.25f32, 1.0, 2.5, 100.0] {
            assert_eq!(
                UniformGrid::new(cell).unwrap().pairs(&entries).unwrap(),
                expected,
                "cell {cell}"
            );
        }
    }

    #[test]
    fn strategies_agree_on_random_scene() {
        let mut state = 0x9E37_79B9u32;
        let mut rand = move || {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            (state % 10_000) as f32 / 100.0
        };
        let entries: Vec<BroadphaseEntry> = (0..400)
            .map(|id| {
                let (x, y, z) = (rand(), rand(), rand());
                let s = 0.5 + rand() / 20.0;
                entry(id, [x, y, z], [x + s, y + s, z + s])
            })
            .collect();
        let expected = BruteForceBroadphase.pairs(&entries).unwrap();
        assert!(!expected.is_empty(), "expected pairs");
        assert_eq!(
            SweepAndPrune::new(best_axis(&entries))
                .unwrap()
                .pairs(&entries)
                .unwrap(),
            expected
        );
        assert_eq!(
            UniformGrid::new(suggested_cell_size(&entries))
                .unwrap()
                .pairs(&entries)
                .unwrap(),
            expected
        );
    }

    #[test]
    fn query_and_validation() {
        let entries = scene();
        let q = Aabb::new(Vec3::new(0.9, 0.9, 0.9), Vec3::new(1.1, 1.1, 1.1)).unwrap();
        assert_eq!(
            BruteForceBroadphase.query(&entries, &q, -1).unwrap(),
            vec![0, 1, 3]
        );
        assert_eq!(
            BruteForceBroadphase.query(&entries, &q, 1).unwrap(),
            vec![0, 3]
        );
        assert_eq!(
            UniformGrid::new(1.0)
                .unwrap()
                .query(&entries, &q, -1)
                .unwrap(),
            vec![0, 1, 3]
        );
        let dup = vec![entries[0], entries[0]];
        assert!(BruteForceBroadphase.pairs(&dup).is_err());
        assert!(SweepAndPrune::new(3).is_err());
        assert!(UniformGrid::new(0.0).is_err());
        assert!(BroadphaseEntry::new(-1, entries[0].aabb).is_err());
    }

    #[test]
    fn overlap_helpers() {
        let a = Aabb::new(Vec3::ZERO, Vec3::new(2.0, 2.0, 2.0)).unwrap();
        let b = Aabb::new(Vec3::new(1.0, 1.0, 1.0), Vec3::new(3.0, 3.0, 3.0)).unwrap();
        assert_eq!(AabbOverlap::overlap_volume(&a, &b), 1.0);
        assert_eq!(AabbOverlap::surface_area(&a), 24.0);
        assert_eq!(AabbOverlap::volume(&a), 8.0);
        let inter = AabbOverlap::intersection(&a, &b).unwrap();
        assert_eq!(inter.min, Vec3::new(1.0, 1.0, 1.0));
        assert_eq!(AabbOverlap::union(&a, &b).max, Vec3::new(3.0, 3.0, 3.0));
        assert_eq!(
            AabbOverlap::distance_squared(&a, Vec3::new(5.0, 1.0, 1.0)),
            9.0
        );
        assert_eq!(best_axis(&[]), 0);
        assert_eq!(suggested_cell_size(&[]), 1.0);
    }

    #[test]
    fn pair_tracker_diffs() {
        let mut tracker = PairTracker::new();
        let p = |a, b| BroadphasePair::of(a, b);
        let diff = tracker.update(&[p(0, 1), p(1, 2)]);
        assert_eq!(diff.added, vec![p(0, 1), p(1, 2)]);
        assert!(diff.removed.is_empty(), "no removals expected");
        let diff = tracker.update(&[p(1, 2), p(2, 3)]);
        assert_eq!(diff.added, vec![p(2, 3)]);
        assert_eq!(diff.removed, vec![p(0, 1)]);
        assert_eq!(diff.persisting, vec![p(1, 2)]);
        assert_eq!(tracker.current_pairs(), vec![p(1, 2), p(2, 3)]);
        tracker.clear();
        assert!(tracker.current_pairs().is_empty(), "no pairs expected");
    }
}
