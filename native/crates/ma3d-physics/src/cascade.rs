//! Hierarchical spatial-hash cascade (wave 9): broadphase for
//! scenes whose bodies span very different sizes.
//!
//! A single uniform grid (see [`super::grid::SpatialHashGrid`])
//! forces one cell size: pick it for the small bodies and a huge
//! body lands in thousands of cells; pick it for the huge body
//! and every small body shares a bucket. The cascade keeps
//! several grid levels with cell sizes doubling per level
//! (`base, 2*base, 4*base, ...`). Each entry is stored once, in
//! the coarsest level whose cell still fits its AABB extent, in
//! the single cell containing its centre (loose-grid style: the
//! entry may poke outside its cell by up to half a cell, which
//! the query radius accounts for).
//!
//! Pair generation: an entry at level L must be tested against
//! entries at levels `<= L` in neighbouring cells of those levels
//! (finer levels need a wider cell neighbourhood because the
//! entry is big relative to their cells) and against same-level
//! neighbours. The implementation walks, for each entry, every
//! level up to its own and scans the cell range its expanded
//! AABB covers at that level, emitting each unordered pair once
//! (only when the partner's level is lower, or same level with a
//! higher index). Correctness is pinned against brute force in
//! the tests over randomised scenes with mixed sizes.
//!
//! Determinism: entries are stored in insertion order, buckets
//! are `BTreeMap`s keyed by packed cell coordinates, and emitted
//! pairs are sorted. No hash iteration order can leak into
//! results. Updates are incremental: [`CascadeGrid::update`]
//! moves one entry between cells/levels without a rebuild,
//! which is what a physics step with mostly-sleeping bodies
//! wants.

use super::{Aabb, PhysicsError, PhysicsResult, Vec3};
use std::collections::BTreeMap;

/// One entry in the cascade: an id plus its world AABB.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct CascadeEntry {
    pub id: i32,
    pub aabb: Aabb,
}

/// Diagnostics for tuning: how entries distribute over levels and
/// how full the fullest bucket is. Honest counters from the
/// actual structure, not estimates.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CascadeStats {
    pub entries: usize,
    pub levels_used: usize,
    pub entries_per_level: Vec<usize>,
    pub occupied_cells: usize,
    pub max_bucket: usize,
}

/// Multi-level loose spatial hash. See module docs.
#[derive(Debug, Clone)]
pub struct CascadeGrid {
    base_cell_size: f32,
    max_levels: usize,
    entries: Vec<CascadeEntry>,
    /// Per entry: (level, cell coords) it currently lives in.
    placement: Vec<(usize, [i32; 3])>,
    /// Per level: cell -> entry indices.
    levels: Vec<BTreeMap<[i32; 3], Vec<usize>>>,
}

impl CascadeGrid {
    /// `base_cell_size` is the finest level's cell; each higher
    /// level doubles. `max_levels` caps growth (entries bigger
    /// than the top level still work: they live at the top and
    /// queries scan wider neighbourhoods there).
    pub fn new(base_cell_size: f32, max_levels: usize) -> PhysicsResult<Self> {
        if !base_cell_size.is_finite() || base_cell_size <= 0.0 {
            return Err(PhysicsError("cascade base cell size must be > 0"));
        }
        if max_levels == 0 || max_levels > 24 {
            return Err(PhysicsError("cascade max levels must be in 1..=24"));
        }
        Ok(Self {
            base_cell_size,
            max_levels,
            entries: Vec::new(),
            placement: Vec::new(),
            levels: vec![BTreeMap::new(); max_levels],
        })
    }

    #[must_use]
    pub fn base_cell_size(&self) -> f32 {
        self.base_cell_size
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.entries.len()
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// Cell size at `level` (`base * 2^level`).
    #[must_use]
    pub fn cell_size(&self, level: usize) -> f32 {
        self.base_cell_size * (1u32 << level.min(30)) as f32
    }

    /// Level an AABB of this extent belongs to: the finest level
    /// whose cell fits the largest extent, capped at the top.
    /// Fitting in one cell (centre-anchored, loose) is what keeps
    /// neighbourhood scans bounded.
    #[must_use]
    pub fn level_for(&self, aabb: &Aabb) -> usize {
        let size = aabb.size();
        let extent = size.x.max(size.y).max(size.z);
        let mut level = 0usize;
        while level + 1 < self.max_levels && self.cell_size(level) < extent {
            level += 1;
        }
        level
    }

    fn cell_coords(&self, level: usize, point: Vec3) -> [i32; 3] {
        let inv = 1.0 / self.cell_size(level);
        [
            (point.x * inv).floor() as i32,
            (point.y * inv).floor() as i32,
            (point.z * inv).floor() as i32,
        ]
    }

    /// Inserts an entry, returning its index (stable until
    /// [`CascadeGrid::clear`]; removal is by tombstone-free
    /// swap-remove, see [`CascadeGrid::remove`]).
    pub fn insert(&mut self, entry: CascadeEntry) -> usize {
        let level = self.level_for(&entry.aabb);
        let cell = self.cell_coords(level, entry.aabb.center());
        let index = self.entries.len();
        self.entries.push(entry);
        self.placement.push((level, cell));
        self.levels[level].entry(cell).or_default().push(index);
        index
    }

    /// Rebuilds from scratch (the per-step path when everything
    /// moved anyway). Indices follow slice order.
    pub fn rebuild(&mut self, entries: &[CascadeEntry]) {
        self.clear();
        for entry in entries {
            self.insert(*entry);
        }
    }

    pub fn clear(&mut self) {
        self.entries.clear();
        self.placement.clear();
        for level in &mut self.levels {
            level.clear();
        }
    }

    /// Moves one entry to a new AABB, relocating it between
    /// cells/levels only when its placement actually changes.
    /// Returns `true` when the entry changed cell or level.
    pub fn update(&mut self, index: usize, aabb: Aabb) -> bool {
        let Some(entry) = self.entries.get_mut(index) else {
            return false;
        };
        entry.aabb = aabb;
        let level = self.level_for(&aabb);
        let cell = self.cell_coords(level, aabb.center());
        let (old_level, old_cell) = self.placement[index];
        if level == old_level && cell == old_cell {
            return false;
        }
        self.remove_from_bucket(old_level, old_cell, index);
        self.levels[level].entry(cell).or_default().push(index);
        self.placement[index] = (level, cell);
        true
    }

    /// Removes an entry by swap-remove: the last entry takes its
    /// index. Returns the id that moved into `index`, if any, so
    /// callers can fix their index maps. Bucket membership of the
    /// moved entry is patched in place.
    pub fn remove(&mut self, index: usize) -> Option<i32> {
        if index >= self.entries.len() {
            return None;
        }
        let last = self.entries.len() - 1;
        let (level, cell) = self.placement[index];
        self.remove_from_bucket(level, cell, index);
        if index == last {
            self.entries.pop();
            self.placement.pop();
            return None;
        }
        let (moved_level, moved_cell) = self.placement[last];
        self.remove_from_bucket(moved_level, moved_cell, last);
        self.entries[index] = self.entries[last];
        self.placement[index] = self.placement[last];
        self.entries.pop();
        self.placement.pop();
        self.levels[moved_level]
            .entry(moved_cell)
            .or_default()
            .push(index);
        Some(self.entries[index].id)
    }

    fn remove_from_bucket(&mut self, level: usize, cell: [i32; 3], index: usize) {
        if let Some(bucket) = self.levels[level].get_mut(&cell) {
            if let Some(pos) = bucket.iter().position(|&i| i == index) {
                bucket.swap_remove(pos);
            }
            if bucket.is_empty() {
                self.levels[level].remove(&cell);
            }
        }
    }

    #[must_use]
    pub fn entry(&self, index: usize) -> Option<&CascadeEntry> {
        self.entries.get(index)
    }

    #[must_use]
    pub fn level_of(&self, index: usize) -> Option<usize> {
        self.placement.get(index).map(|&(level, _)| level)
    }

    /// All candidate pairs `(i, j)`, `i < j`, whose AABBs
    /// overlap (expanded by `margin` on every side), sorted
    /// ascending. Exactly the brute-force overlap set — the
    /// cascade only prunes, never approximates.
    #[must_use]
    pub fn candidate_pairs(&self, margin: f32) -> Vec<(usize, usize)> {
        // Per-level scan growth, computed once: a partner centre
        // can sit up to half its extent outside our expanded AABB
        // while its box still overlaps (extent <= cell except at
        // the capped top level, where oversize entries live).
        let growth: Vec<f32> = (0..self.max_levels)
            .map(|level| {
                (self.cell_size(level) * 0.5).max(self.max_extent_at(level) * 0.5) + margin
            })
            .collect();
        // Expanded AABBs once, not per candidate check.
        let expanded_all: Vec<Aabb> = self
            .entries
            .iter()
            .map(|entry| expand(&entry.aabb, margin))
            .collect();
        let mut pairs = Vec::new();
        for (index, expanded) in expanded_all.iter().enumerate() {
            let (level, _) = self.placement[index];
            let expanded = *expanded;
            // Scan every level up to our own: partners there are
            // our size or smaller, and our expanded AABB covers a
            // bounded cell range at each of those levels. Partners
            // at coarser levels scan us when their turn comes.
            for (scan_level, &level_growth) in growth.iter().enumerate().take(level + 1) {
                let scan_region = expand(&expanded, level_growth);
                self.scan_level(scan_level, &scan_region, |partner| {
                    if partner == index {
                        return;
                    }
                    let partner_level = self.placement[partner].0;
                    // Emit once: coarser-or-equal side owns the
                    // pair; within a level the lower index owns it.
                    let owns_pair =
                        partner_level < level || (partner_level == level && partner > index);
                    if owns_pair && overlaps(&expanded, &expanded_all[partner]) {
                        pairs.push((index.min(partner), index.max(partner)));
                    }
                });
            }
        }
        pairs.sort_unstable();
        pairs.dedup();
        pairs
    }

    /// Indices of entries whose AABB overlaps `region`, ascending.
    #[must_use]
    pub fn query_aabb(&self, region: &Aabb) -> Vec<usize> {
        let mut out = Vec::new();
        for level in 0..self.max_levels {
            if self.levels[level].is_empty() {
                continue;
            }
            // Entries at this level poke out of their centre cell
            // by up to half a cell (loose placement), so the scan
            // region grows by that much at coarse levels. Using
            // the full cell size is the safe bound for top-level
            // entries bigger than their cell.
            let slack = self.cell_size(level) * 0.5 + self.max_extent_at(level) * 0.5;
            let scan = expand(region, slack);
            self.scan_level(level, &scan, |index| {
                if overlaps(region, &self.entries[index].aabb) {
                    out.push(index);
                }
            });
        }
        out.sort_unstable();
        out.dedup();
        out
    }

    /// Indices of entries whose AABB intersects the sphere
    /// (centre + radius), ascending.
    #[must_use]
    pub fn query_sphere(&self, centre: Vec3, radius: f32) -> Vec<usize> {
        let region = Aabb::from_min_max_unchecked(
            centre - Vec3::new(radius, radius, radius),
            centre + Vec3::new(radius, radius, radius),
        );
        self.query_aabb(&region)
            .into_iter()
            .filter(|&index| {
                let aabb = &self.entries[index].aabb;
                let closest = aabb.closest_point(centre);
                (closest - centre).length_squared() <= radius * radius
            })
            .collect()
    }

    /// Largest AABB extent among entries at `level` (0 when
    /// empty). Query slack needs it for top-level oversize
    /// entries; computed on demand, levels are few.
    fn max_extent_at(&self, level: usize) -> f32 {
        self.entries
            .iter()
            .zip(&self.placement)
            .filter(|(_, &(l, _))| l == level)
            .map(|(entry, _)| {
                let size = entry.aabb.size();
                size.x.max(size.y).max(size.z)
            })
            .fold(0.0, f32::max)
    }

    /// Visits entry indices stored in cells of `level`
    /// intersecting `region`. Cell range is clamped so a huge
    /// region over a fine level cannot iterate empty space
    /// forever: when the range dwarfs the occupied cells, walk
    /// the occupied map instead.
    fn scan_level<F: FnMut(usize)>(&self, level: usize, region: &Aabb, mut visit: F) {
        let map = &self.levels[level];
        if map.is_empty() {
            return;
        }
        let min_cell = self.cell_coords(level, region.min);
        let max_cell = self.cell_coords(level, region.max);
        let span = (i64::from(max_cell[0]) - i64::from(min_cell[0]) + 1)
            * (i64::from(max_cell[1]) - i64::from(min_cell[1]) + 1)
            * (i64::from(max_cell[2]) - i64::from(min_cell[2]) + 1);
        if span > 64 {
            // Walk occupied cells in the x-slab only: keys are
            // [x, y, z] lexicographic, so a BTreeMap range prunes
            // by x before the y/z filter. Without this, one huge
            // entry scanning a fine level walks every occupied
            // cell in the scene.
            let x_range =
                map.range([min_cell[0], i32::MIN, i32::MIN]..=[max_cell[0], i32::MAX, i32::MAX]);
            for (cell, bucket) in x_range {
                if cell[0] >= min_cell[0]
                    && cell[0] <= max_cell[0]
                    && cell[1] >= min_cell[1]
                    && cell[1] <= max_cell[1]
                    && cell[2] >= min_cell[2]
                    && cell[2] <= max_cell[2]
                {
                    for &index in bucket {
                        visit(index);
                    }
                }
            }
            return;
        }
        for x in min_cell[0]..=max_cell[0] {
            for y in min_cell[1]..=max_cell[1] {
                for z in min_cell[2]..=max_cell[2] {
                    if let Some(bucket) = map.get(&[x, y, z]) {
                        for &index in bucket {
                            visit(index);
                        }
                    }
                }
            }
        }
    }

    #[must_use]
    pub fn stats(&self) -> CascadeStats {
        let mut entries_per_level = vec![0usize; self.max_levels];
        for &(level, _) in &self.placement {
            entries_per_level[level] += 1;
        }
        let levels_used = entries_per_level.iter().filter(|&&n| n > 0).count();
        let mut occupied_cells = 0usize;
        let mut max_bucket = 0usize;
        for map in &self.levels {
            occupied_cells += map.len();
            for bucket in map.values() {
                max_bucket = max_bucket.max(bucket.len());
            }
        }
        CascadeStats {
            entries: self.entries.len(),
            levels_used,
            entries_per_level,
            occupied_cells,
            max_bucket,
        }
    }

    /// Suggested base cell size for a scene: median entry extent,
    /// so half the entries land at level 0 and the cascade only
    /// absorbs the big outliers. Falls back to 1.0 when empty.
    #[must_use]
    pub fn suggested_base_cell_size(entries: &[CascadeEntry]) -> f32 {
        if entries.is_empty() {
            return 1.0;
        }
        let mut extents: Vec<f32> = entries
            .iter()
            .map(|entry| {
                let size = entry.aabb.size();
                size.x.max(size.y).max(size.z)
            })
            .collect();
        extents.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        let median = extents[extents.len() / 2];
        if median.is_finite() && median > 0.0 {
            median
        } else {
            1.0
        }
    }
}

fn expand(aabb: &Aabb, margin: f32) -> Aabb {
    if margin == 0.0 {
        return *aabb;
    }
    let m = Vec3::new(margin, margin, margin);
    Aabb::from_min_max_unchecked(aabb.min - m, aabb.max + m)
}

fn overlaps(a: &Aabb, b: &Aabb) -> bool {
    a.min.x <= b.max.x
        && a.max.x >= b.min.x
        && a.min.y <= b.max.y
        && a.max.y >= b.min.y
        && a.min.z <= b.max.z
        && a.max.z >= b.min.z
}

/// Brute-force reference pair set (same overlap rule as
/// [`CascadeGrid::candidate_pairs`]), for equivalence tests and
/// tiny scenes.
#[must_use]
pub fn brute_force_overlap_pairs(entries: &[CascadeEntry], margin: f32) -> Vec<(usize, usize)> {
    let mut pairs = Vec::new();
    for i in 0..entries.len() {
        for j in (i + 1)..entries.len() {
            if overlaps(
                &expand(&entries[i].aabb, margin),
                &expand(&entries[j].aabb, margin),
            ) {
                pairs.push((i, j));
            }
        }
    }
    pairs
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(id: i32, center: Vec3, half: f32) -> CascadeEntry {
        CascadeEntry {
            id,
            aabb: Aabb::from_center_half_extents(center, Vec3::new(half, half, half)).unwrap(),
        }
    }

    fn xorshift(state: &mut u32) -> u32 {
        *state ^= *state << 13;
        *state ^= *state >> 17;
        *state ^= *state << 5;
        *state
    }

    fn rand_range(state: &mut u32, lo: f32, hi: f32) -> f32 {
        let unit = (xorshift(state) >> 8) as f32 / (1u32 << 24) as f32;
        lo + unit * (hi - lo)
    }

    fn mixed_scene(seed: u32, count: usize) -> Vec<CascadeEntry> {
        let mut state = seed;
        (0..count)
            .map(|i| {
                let center = Vec3::new(
                    rand_range(&mut state, -30.0, 30.0),
                    rand_range(&mut state, -10.0, 10.0),
                    rand_range(&mut state, -30.0, 30.0),
                );
                // Sizes spanning 0.1 .. 20: the cascade's raison d'etre.
                let scale = rand_range(&mut state, 0.0, 1.0);
                let half = 0.05 * (400.0f32).powf(scale);
                CascadeEntry {
                    id: i as i32,
                    aabb: Aabb::from_center_half_extents(
                        center,
                        Vec3::new(half, half * 0.7, half * 1.3),
                    )
                    .unwrap(),
                }
            })
            .collect()
    }

    #[test]
    fn level_assignment() {
        let grid = CascadeGrid::new(1.0, 8).unwrap();
        assert_eq!(grid.level_for(&entry(0, Vec3::ZERO, 0.4).aabb), 0);
        assert_eq!(grid.level_for(&entry(0, Vec3::ZERO, 0.6).aabb), 1);
        assert_eq!(grid.level_for(&entry(0, Vec3::ZERO, 3.0).aabb), 3);
        // Capped at top level.
        assert_eq!(grid.level_for(&entry(0, Vec3::ZERO, 10_000.0).aabb), 7);
        assert!(CascadeGrid::new(0.0, 4).is_err());
        assert!(CascadeGrid::new(1.0, 0).is_err());
    }

    #[test]
    fn pairs_match_brute_force_mixed_sizes() {
        for seed in [1u32, 42, 0xDEAD_BEEF, 777] {
            let entries = mixed_scene(seed, 300);
            let mut grid = CascadeGrid::new(0.5, 10).unwrap();
            grid.rebuild(&entries);
            for margin in [0.0, 0.05, 0.5] {
                assert_eq!(
                    grid.candidate_pairs(margin),
                    brute_force_overlap_pairs(&entries, margin),
                    "seed {seed} margin {margin}"
                );
            }
        }
    }

    #[test]
    fn pairs_match_brute_force_dense_small() {
        // Many tiny bodies in a small volume: one level, full buckets.
        let mut state = 99u32;
        let entries: Vec<CascadeEntry> = (0..500)
            .map(|i| {
                entry(
                    i,
                    Vec3::new(
                        rand_range(&mut state, -2.0, 2.0),
                        rand_range(&mut state, -2.0, 2.0),
                        rand_range(&mut state, -2.0, 2.0),
                    ),
                    0.15,
                )
            })
            .collect();
        let mut grid = CascadeGrid::new(0.3, 6).unwrap();
        grid.rebuild(&entries);
        assert_eq!(
            grid.candidate_pairs(0.0),
            brute_force_overlap_pairs(&entries, 0.0)
        );
        assert_ne!(grid.candidate_pairs(0.0).len(), 0);
    }

    #[test]
    fn huge_entry_pairs_with_everything_inside() {
        let mut entries = vec![entry(0, Vec3::ZERO, 50.0)];
        for i in 1..20 {
            entries.push(entry(i, Vec3::new(i as f32, 0.0, 0.0), 0.2));
        }
        entries.push(entry(99, Vec3::new(500.0, 0.0, 0.0), 0.2));
        let mut grid = CascadeGrid::new(0.5, 8).unwrap();
        grid.rebuild(&entries);
        let pairs = grid.candidate_pairs(0.0);
        assert_eq!(pairs, brute_force_overlap_pairs(&entries, 0.0));
        // The far entry pairs with nobody.
        assert!(pairs.iter().all(|&(i, j)| i != 20 && j != 20));
    }

    #[test]
    fn incremental_update_and_remove() {
        let entries = mixed_scene(7, 120);
        let mut grid = CascadeGrid::new(0.5, 10).unwrap();
        grid.rebuild(&entries);
        // Move entry 5 far away and grow it: placement must change.
        let moved = entry(5, Vec3::new(100.0, 0.0, 0.0), 4.0);
        assert!(grid.update(5, moved.aabb));
        let mut expected = entries.clone();
        expected[5] = moved;
        assert_eq!(
            grid.candidate_pairs(0.0),
            brute_force_overlap_pairs(&expected, 0.0)
        );
        // Small nudge inside the same cell: no relocation.
        let nudged = entry(5, Vec3::new(100.1, 0.0, 0.0), 4.0);
        let _ = grid.update(5, nudged.aabb);
        expected[5] = nudged;
        assert_eq!(
            grid.candidate_pairs(0.0),
            brute_force_overlap_pairs(&expected, 0.0)
        );
        // Remove from the middle; swap-remove keeps pairs exact.
        let moved_id = grid.remove(10).expect("an entry moves into slot 10");
        let last = expected.pop().unwrap();
        assert_eq!(moved_id, last.id);
        expected[10] = last;
        assert_eq!(grid.len(), expected.len());
        assert_eq!(
            grid.candidate_pairs(0.0),
            brute_force_overlap_pairs(&expected, 0.0)
        );
        // Remove last, then out of range.
        let last_index = grid.len() - 1;
        assert!(grid.remove(last_index).is_none());
        assert!(grid.remove(10_000).is_none());
    }

    #[test]
    fn queries_match_brute_force() {
        let entries = mixed_scene(1234, 250);
        let mut grid = CascadeGrid::new(0.5, 10).unwrap();
        grid.rebuild(&entries);
        let region = Aabb::new(Vec3::new(-5.0, -3.0, -5.0), Vec3::new(5.0, 3.0, 5.0)).unwrap();
        let found = grid.query_aabb(&region);
        let expected: Vec<usize> = entries
            .iter()
            .enumerate()
            .filter(|(_, e)| overlaps(&region, &e.aabb))
            .map(|(i, _)| i)
            .collect();
        assert_eq!(found, expected);

        let centre = Vec3::new(2.0, 0.0, -3.0);
        let radius = 4.0;
        let found = grid.query_sphere(centre, radius);
        let expected: Vec<usize> = entries
            .iter()
            .enumerate()
            .filter(|(_, e)| {
                (e.aabb.closest_point(centre) - centre).length_squared() <= radius * radius
            })
            .map(|(i, _)| i)
            .collect();
        assert_eq!(found, expected);
        // Empty region far away.
        let far = Aabb::new(Vec3::new(900.0, 0.0, 0.0), Vec3::new(901.0, 1.0, 1.0)).unwrap();
        assert_eq!(grid.query_aabb(&far).len(), 0);
    }

    #[test]
    fn stats_and_suggestion() {
        let entries = mixed_scene(5, 200);
        let mut grid = CascadeGrid::new(0.5, 10).unwrap();
        grid.rebuild(&entries);
        let stats = grid.stats();
        assert_eq!(stats.entries, 200);
        assert_eq!(stats.entries_per_level.iter().sum::<usize>(), 200);
        assert!(stats.levels_used > 3, "mixed sizes spread: {stats:?}");
        assert!(stats.max_bucket >= 1);
        let suggested = CascadeGrid::suggested_base_cell_size(&entries);
        assert!(suggested > 0.0);
        assert_eq!(CascadeGrid::suggested_base_cell_size(&[]), 1.0);
    }

    #[test]
    fn determinism_same_scene_same_pairs() {
        let entries = mixed_scene(31337, 200);
        let mut a = CascadeGrid::new(0.5, 10).unwrap();
        let mut b = CascadeGrid::new(0.5, 10).unwrap();
        a.rebuild(&entries);
        // Insert in reverse, then compare id-pair sets.
        for entry in entries.iter().rev() {
            b.insert(*entry);
        }
        let pairs_a: Vec<(i32, i32)> = a
            .candidate_pairs(0.1)
            .iter()
            .map(|&(i, j)| {
                (
                    entries[i].id.min(entries[j].id),
                    entries[i].id.max(entries[j].id),
                )
            })
            .collect();
        let pairs_b: Vec<(i32, i32)> = b
            .candidate_pairs(0.1)
            .iter()
            .map(|&(i, j)| {
                let (x, y) = (b.entry(i).unwrap().id, b.entry(j).unwrap().id);
                (x.min(y), x.max(y))
            })
            .collect();
        let mut sorted_b = pairs_b.clone();
        sorted_b.sort_unstable();
        assert_eq!(pairs_a, sorted_b);
    }
}
