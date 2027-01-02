//! Reusable spatial-hash grid over structure-of-arrays sphere data.
//!
//! This is the dense-scene broadphase the fixed-step world uses once a
//! scene outgrows the exact brute-force pair loop. Design points, all
//! driven by the determinism contract (ADR-0044):
//!
//! - Bodies live in flat `f32` columns (`px`, `py`, `pz`, `radius`),
//!   so the candidate scan streams dense memory and the compiler can
//!   auto-vectorise the distance rejects. No per-body allocation, no
//!   pointer chasing, no `Vec3` temporaries in the hot loop.
//! - The hash table is a flat open bucket array (`head` + intrusive
//!   `next` links) rebuilt in place each step; scratch buffers are
//!   owned by the grid and reused, so a step allocates nothing once
//!   capacities have grown to scene size.
//! - Candidate pairs are emitted packed into `u64` (`i << 32 | j`,
//!   `i < j`) and sorted ascending before returning. Hash-bucket
//!   visitation order therefore never leaks into solver order: the
//!   pair sequence is exactly the ascending `(i, j)` order the old
//!   O(n^2) loop visited, restricted to pairs that can touch.
//! - Pairs are generated with a *margin*: a pair is a candidate when
//!   `dist < ri + rj + margin` at broadphase time. The margin covers
//!   the positional corrections the solver applies during the step,
//!   so pairs that only start overlapping mid-solve are still solved
//!   in the same step. A pair pushed together by more than `margin`
//!   of cascade in one step is picked up next step instead; that is
//!   the one documented deviation from brute-force semantics in very
//!   dense piles (see `world::BroadphaseMode`).

/// Packed candidate pair `(i, j)` with `i < j`, sortable as `u64`.
#[must_use]
pub fn pack_pair(i: usize, j: usize) -> u64 {
    debug_assert!(i < j);
    ((i as u64) << 32) | (j as u64)
}

/// Inverse of [`pack_pair`].
#[must_use]
pub fn unpack_pair(packed: u64) -> (usize, usize) {
    ((packed >> 32) as usize, (packed & 0xFFFF_FFFF) as usize)
}

fn hash_cell(x: i32, y: i32, z: i32) -> u64 {
    // Splitmix-style avalanche over the three coordinates. The exact
    // hash only affects bucket spread, never output order (pairs are
    // sorted), so it may change without breaking determinism.
    let mut h = u64::from(x as u32).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    h ^= u64::from(y as u32).wrapping_mul(0xC2B2_AE3D_27D4_EB4F);
    h ^= u64::from(z as u32).wrapping_mul(0x1656_6679_19E3_779F);
    h ^= h >> 29;
    h = h.wrapping_mul(0xBF58_476D_1CE4_E5B9);
    h ^= h >> 32;
    h
}

/// Spatial hash over sphere centres, rebuilt per step from `SoA` columns.
///
/// Each body occupies exactly one cell (its centre cell); neighbour
/// search scans the 27 surrounding cells, which is complete as long
/// as `cell_size >= ri + rj + margin` for every pair. The world sets
/// `cell_size = 2 * max_radius + margin` to guarantee that.
#[derive(Debug, Clone)]
pub struct SpatialHashGrid {
    cell_size: f32,
    inv_cell_size: f32,
    /// Bucket heads: index into `entries`, or -1 when empty.
    heads: Vec<i32>,
    /// Intrusive linked list through `entries`.
    next: Vec<i32>,
    /// Body index per entry (entries are in ascending body order).
    entry_body: Vec<i32>,
    /// Cell coordinates per entry, used to reject hash collisions
    /// when scanning a bucket for one specific neighbour cell.
    entry_cell: Vec<[i32; 3]>,
    /// Number of live entries from the last rebuild.
    entry_count: usize,
}

impl Default for SpatialHashGrid {
    fn default() -> Self {
        Self::new(1.0)
    }
}

impl SpatialHashGrid {
    #[must_use]
    pub fn new(cell_size: f32) -> Self {
        let cell_size = if cell_size.is_finite() && cell_size > 0.0 {
            cell_size
        } else {
            1.0
        };
        Self {
            cell_size,
            inv_cell_size: 1.0 / cell_size,
            heads: Vec::new(),
            next: Vec::new(),
            entry_body: Vec::new(),
            entry_cell: Vec::new(),
            entry_count: 0,
        }
    }

    #[must_use]
    pub fn cell_size(&self) -> f32 {
        self.cell_size
    }

    /// Changes the cell size; takes effect on the next rebuild.
    pub fn set_cell_size(&mut self, cell_size: f32) {
        if cell_size.is_finite() && cell_size > 0.0 {
            self.cell_size = cell_size;
            self.inv_cell_size = 1.0 / cell_size;
        }
    }

    #[must_use]
    pub fn entry_count(&self) -> usize {
        self.entry_count
    }

    fn cell_coord(&self, value: f32) -> i32 {
        // `as` saturates on overflow in Rust, so extreme coordinates
        // clamp into the outermost cells instead of wrapping; pairs
        // out there still distance-test correctly, they just share a
        // bucket with more neighbours.
        (value * self.inv_cell_size).floor() as i32
    }

    fn bucket_of(&self, cell: [i32; 3]) -> usize {
        (hash_cell(cell[0], cell[1], cell[2]) as usize) & (self.heads.len() - 1)
    }

    /// Rebuilds the grid from `SoA` columns. `include[i]` decides
    /// whether body `i` participates (alive spheres); excluded bodies
    /// still occupy their index so pair indices match body ids.
    pub fn rebuild(&mut self, px: &[f32], py: &[f32], pz: &[f32], include: &[bool]) {
        let n = px.len();
        debug_assert_eq!(py.len(), n);
        debug_assert_eq!(pz.len(), n);
        debug_assert_eq!(include.len(), n);
        let included = include.iter().filter(|&&flag| flag).count();
        // Load factor <= 0.5 keeps bucket chains short in dense piles.
        let mut buckets = 64usize;
        while buckets < included.saturating_mul(2) {
            buckets *= 2;
        }
        if self.heads.len() == buckets {
            self.heads.fill(-1);
        } else {
            self.heads = vec![-1; buckets];
        }
        self.next.clear();
        self.entry_body.clear();
        self.entry_cell.clear();
        self.next.reserve(included);
        self.entry_body.reserve(included);
        self.entry_cell.reserve(included);
        for i in 0..n {
            if !include[i] {
                continue;
            }
            let cell = [
                self.cell_coord(px[i]),
                self.cell_coord(py[i]),
                self.cell_coord(pz[i]),
            ];
            let bucket = self.bucket_of(cell);
            let entry = self.entry_body.len() as i32;
            self.next.push(self.heads[bucket]);
            self.heads[bucket] = entry;
            self.entry_body.push(i as i32);
            self.entry_cell.push(cell);
        }
        self.entry_count = self.entry_body.len();
    }

    /// Appends every candidate pair `(i, j)`, `i < j`, whose centres
    /// are closer than `radius[i] + radius[j] + margin`, sorted
    /// ascending. `out` is cleared first and reused across steps.
    ///
    /// Completeness requires `cell_size >= 2 * max_radius + margin`;
    /// with a smaller cell, pairs two cells apart are missed. The
    /// world maintains that invariant; direct users must too.
    pub fn candidate_pairs(
        &self,
        px: &[f32],
        py: &[f32],
        pz: &[f32],
        radius: &[f32],
        margin: f32,
        out: &mut Vec<u64>,
    ) {
        out.clear();
        if self.entry_count < 2 {
            return;
        }
        for entry in 0..self.entry_count {
            let i = self.entry_body[entry] as usize;
            let cell = self.entry_cell[entry];
            let (xi, yi, zi, ri) = (px[i], py[i], pz[i], radius[i]);
            for dx in -1..=1 {
                for dy in -1..=1 {
                    for dz in -1..=1 {
                        let neighbour = [cell[0] + dx, cell[1] + dy, cell[2] + dz];
                        let bucket = self.bucket_of(neighbour);
                        let mut other = self.heads[bucket];
                        while other >= 0 {
                            let other_entry = other as usize;
                            other = self.next[other_entry];
                            if self.entry_cell[other_entry] != neighbour {
                                continue; // hash collision, other cell
                            }
                            let j = self.entry_body[other_entry] as usize;
                            if j <= i {
                                continue;
                            }
                            let reach = ri + radius[j] + margin;
                            let ddx = px[j] - xi;
                            if ddx > reach || ddx < -reach {
                                continue;
                            }
                            let ddy = py[j] - yi;
                            if ddy > reach || ddy < -reach {
                                continue;
                            }
                            let ddz = pz[j] - zi;
                            if ddz > reach || ddz < -reach {
                                continue;
                            }
                            if ddx * ddx + ddy * ddy + ddz * ddz < reach * reach {
                                out.push(pack_pair(i, j));
                            }
                        }
                    }
                }
            }
        }
        out.sort_unstable();
        out.dedup();
    }

    /// Appends ids of included bodies whose centre cell neighbourhood
    /// intersects the sphere `(centre, search_radius)`, ascending.
    /// This is a broadphase query: callers confirm exact overlap.
    /// Complete when `search_radius <= cell_size`; larger radii scan
    /// a wider cell range (computed from the radius), so any radius
    /// works, it just visits more cells.
    pub fn query_sphere(&self, centre: [f32; 3], search_radius: f32, out: &mut Vec<i32>) {
        out.clear();
        if self.entry_count == 0 || !search_radius.is_finite() || search_radius < 0.0 {
            return;
        }
        let span = (search_radius * self.inv_cell_size).ceil() as i32;
        let span = span.clamp(0, 64);
        let base = [
            self.cell_coord(centre[0]),
            self.cell_coord(centre[1]),
            self.cell_coord(centre[2]),
        ];
        for dx in -span..=span {
            for dy in -span..=span {
                for dz in -span..=span {
                    let cell = [base[0] + dx, base[1] + dy, base[2] + dz];
                    let bucket = self.bucket_of(cell);
                    let mut entry = self.heads[bucket];
                    while entry >= 0 {
                        let e = entry as usize;
                        entry = self.next[e];
                        if self.entry_cell[e] == cell {
                            out.push(self.entry_body[e]);
                        }
                    }
                }
            }
        }
        out.sort_unstable();
        out.dedup();
    }

    /// Longest bucket chain from the last rebuild; a tuning
    /// diagnostic (hash quality / cell size sanity).
    #[must_use]
    pub fn max_bucket_chain(&self) -> usize {
        let mut best = 0usize;
        for &head in &self.heads {
            let mut len = 0usize;
            let mut entry = head;
            while entry >= 0 {
                len += 1;
                entry = self.next[entry as usize];
            }
            best = best.max(len);
        }
        best
    }

    /// Occupied buckets from the last rebuild.
    #[must_use]
    pub fn occupied_buckets(&self) -> usize {
        self.heads.iter().filter(|&&head| head >= 0).count()
    }
}

/// Brute-force candidate generation with the same contract as
/// [`SpatialHashGrid::candidate_pairs`], for small scenes and as the
/// reference the grid is validated against. Pairs come out in
/// ascending order naturally.
pub fn brute_force_pairs(
    px: &[f32],
    py: &[f32],
    pz: &[f32],
    radius: &[f32],
    include: &[bool],
    margin: f32,
    out: &mut Vec<u64>,
) {
    out.clear();
    let n = px.len();
    for i in 0..n {
        if !include[i] {
            continue;
        }
        for j in i + 1..n {
            if !include[j] {
                continue;
            }
            let reach = radius[i] + radius[j] + margin;
            let dx = px[j] - px[i];
            if dx > reach || dx < -reach {
                continue;
            }
            let dy = py[j] - py[i];
            if dy > reach || dy < -reach {
                continue;
            }
            let dz = pz[j] - pz[i];
            if dz > reach || dz < -reach {
                continue;
            }
            if dx * dx + dy * dy + dz * dz < reach * reach {
                out.push(pack_pair(i, j));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn columns(points: &[[f32; 3]]) -> (Vec<f32>, Vec<f32>, Vec<f32>) {
        (
            points.iter().map(|p| p[0]).collect(),
            points.iter().map(|p| p[1]).collect(),
            points.iter().map(|p| p[2]).collect(),
        )
    }

    #[test]
    fn pack_unpack_round_trip_and_order() {
        assert_eq!(unpack_pair(pack_pair(3, 17)), (3, 17));
        assert!(pack_pair(1, 100) < pack_pair(2, 3));
        assert!(pack_pair(2, 3) < pack_pair(2, 4));
    }

    #[test]
    fn grid_matches_brute_force_on_random_scene() {
        let mut state = 0x1234_5678u32;
        let mut rand = move || {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            (state % 20_000) as f32 / 100.0 - 100.0
        };
        let n = 3_000;
        let points: Vec<[f32; 3]> = (0..n).map(|_| [rand(), rand(), rand()]).collect();
        // Dense cluster in the middle so pairs definitely exist.
        let mut points = points;
        for p in points.iter_mut().take(500) {
            p[0] *= 0.05;
            p[1] *= 0.05;
            p[2] *= 0.05;
        }
        let (px, py, pz) = columns(&points);
        let radius = vec![0.5f32; n];
        let include = vec![true; n];
        for margin in [0.0f32, 0.25, 1.0] {
            let mut grid = SpatialHashGrid::new(2.0 * 0.5 + margin);
            grid.rebuild(&px, &py, &pz, &include);
            let mut from_grid = Vec::new();
            grid.candidate_pairs(&px, &py, &pz, &radius, margin, &mut from_grid);
            let mut from_brute = Vec::new();
            brute_force_pairs(&px, &py, &pz, &radius, &include, margin, &mut from_brute);
            assert!(!from_brute.is_empty(), "expected pairs at margin {margin}");
            assert_eq!(from_grid, from_brute, "margin {margin}");
            assert!(grid.max_bucket_chain() < 256, "chain too long");
        }
    }

    #[test]
    fn excluded_bodies_never_pair() {
        let points = [[0.0, 0.0, 0.0], [0.5, 0.0, 0.0], [1.0, 0.0, 0.0]];
        let (px, py, pz) = columns(&points);
        let radius = vec![0.5f32; 3];
        let include = vec![true, false, true];
        let mut grid = SpatialHashGrid::new(1.0);
        grid.rebuild(&px, &py, &pz, &include);
        assert_eq!(grid.entry_count(), 2);
        let mut pairs = Vec::new();
        grid.candidate_pairs(&px, &py, &pz, &radius, 0.0, &mut pairs);
        // 0 and 2 exactly touch (dist == ri + rj): not a candidate.
        assert!(pairs.is_empty(), "pairs: {pairs:?}");
        grid.candidate_pairs(&px, &py, &pz, &radius, 0.1, &mut pairs);
        assert_eq!(pairs, vec![pack_pair(0, 2)]);
    }

    #[test]
    fn query_sphere_finds_neighbourhood() {
        let points = [
            [0.0, 0.0, 0.0],
            [0.9, 0.0, 0.0],
            [5.0, 5.0, 5.0],
            [-0.9, 0.0, 0.0],
        ];
        let (px, py, pz) = columns(&points);
        let include = vec![true; 4];
        let mut grid = SpatialHashGrid::new(1.0);
        grid.rebuild(&px, &py, &pz, &include);
        let mut hits = Vec::new();
        grid.query_sphere([0.0, 0.0, 0.0], 1.0, &mut hits);
        assert_eq!(hits, vec![0, 1, 3]);
        grid.query_sphere([5.0, 5.0, 5.0], 0.1, &mut hits);
        assert_eq!(hits, vec![2]);
        grid.query_sphere([100.0, 100.0, 100.0], 1.0, &mut hits);
        assert!(hits.is_empty(), "no hits expected");
        // Rebuild with nothing included empties the grid.
        grid.rebuild(&px, &py, &pz, &[false; 4]);
        assert_eq!(grid.entry_count(), 0);
        grid.query_sphere([0.0, 0.0, 0.0], 10.0, &mut hits);
        assert!(hits.is_empty(), "no hits expected");
    }

    #[test]
    fn negative_and_far_coordinates() {
        let points = [
            [-1.0e6, -1.0e6, 0.0],
            [-1.0e6 + 0.5, -1.0e6, 0.0],
            [1.0e6, 1.0e6, 0.0],
        ];
        let (px, py, pz) = columns(&points);
        let radius = vec![0.5f32; 3];
        let include = vec![true; 3];
        let mut grid = SpatialHashGrid::new(1.0);
        grid.rebuild(&px, &py, &pz, &include);
        let mut pairs = Vec::new();
        grid.candidate_pairs(&px, &py, &pz, &radius, 0.0, &mut pairs);
        assert_eq!(pairs, vec![pack_pair(0, 1)]);
        assert!(grid.occupied_buckets() >= 2);
    }
}
