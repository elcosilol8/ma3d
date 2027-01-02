//! Deterministic data-parallel primitives over slices, built on
//! scoped threads.
//!
//! The rule that makes these safe for simulation: the *result* never
//! depends on the lane count or on thread scheduling. Work is split
//! into fixed chunks by index, each lane writes only its own chunk,
//! and merges happen in chunk order on the calling thread. Running
//! with 1 lane or 16 produces bit-identical output — lanes only
//! change wall time. (Float reductions here are integer/exact or
//! order-fixed for the same reason; see
//! `DeterministicParallel::sum_doubles` for the float case.)
//!
//! Lane count is clamped to the hardware parallelism and to the
//! amount of work, so small inputs stay on the calling thread.

use super::{ScheduleError, ScheduleResult};

/// Effective lane count for `items` of work: requested lanes clamped
/// to `[1, hardware]`, and 1 when there is too little work to split.
#[must_use]
pub fn effective_lanes(requested: i32, items: usize, min_chunk: usize) -> usize {
    if items <= min_chunk {
        return 1;
    }
    let hardware = match std::thread::available_parallelism() {
        Ok(count) => count.get(),
        Err(_) => 1,
    };
    let requested = if requested <= 0 {
        hardware
    } else {
        requested as usize
    };
    requested.min(hardware).min(items / min_chunk.max(1)).max(1)
}

fn chunk_bounds(items: usize, lanes: usize) -> Vec<(usize, usize)> {
    let mut bounds = Vec::with_capacity(lanes);
    let base = items / lanes;
    let extra = items % lanes;
    let mut start = 0usize;
    for lane in 0..lanes {
        let len = base + usize::from(lane < extra);
        bounds.push((start, start + len));
        start += len;
    }
    bounds
}

/// Runs `work(chunk_index, start, end)` on scoped threads, one call
/// per chunk, collecting results in chunk order. This is the shared
/// engine; the primitives below are thin deterministic wrappers.
pub fn run_chunks<R, F>(items: usize, lanes: i32, min_chunk: usize, work: F) -> Vec<R>
where
    R: Send,
    F: Fn(usize, usize, usize) -> R + Sync + Send,
{
    let lanes = effective_lanes(lanes, items, min_chunk);
    if lanes == 1 {
        return vec![work(0, 0, items)];
    }
    let bounds = chunk_bounds(items, lanes);
    std::thread::scope(|scope| {
        let work = &work;
        let handles: Vec<_> = bounds
            .iter()
            .enumerate()
            .map(|(index, &(start, end))| scope.spawn(move || work(index, start, end)))
            .collect();
        handles
            .into_iter()
            .map(|handle| handle.join().expect("parallel chunk panicked"))
            .collect()
    })
}

/// Deterministic parallel sort: each chunk is sorted locally, then
/// chunks are k-way merged in order. Equal elements keep their
/// original relative order (stable), independent of lane count.
pub fn par_sort<T, F>(values: &mut [T], lanes: i32, compare: F)
where
    T: Clone + Send + Sync,
    F: Fn(&T, &T) -> std::cmp::Ordering + Sync,
{
    let n = values.len();
    if n < 2 {
        return;
    }
    let lanes = effective_lanes(lanes, n, 4096);
    if lanes == 1 {
        values.sort_by(&compare);
        return;
    }
    let bounds = chunk_bounds(n, lanes);
    // Sort owned chunk copies in parallel (T: Clone), then merge.
    // Copying is the price of avoiding unsafe disjoint-slice splits
    // across scoped threads; sort dominates for large inputs.
    let sorted_chunks: Vec<Vec<T>> = run_chunks(n, lanes as i32, 4096, |_, start, end| {
        let mut chunk: Vec<T> = values[start..end].to_vec();
        chunk.sort_by(&compare);
        chunk
    });
    debug_assert_eq!(sorted_chunks.len(), bounds.len());
    // Stable k-way merge; earlier chunk wins ties.
    let mut merged: Vec<T> = Vec::with_capacity(n);
    let mut cursors = vec![0usize; sorted_chunks.len()];
    for _ in 0..n {
        let mut best: Option<usize> = None;
        for (lane, chunk) in sorted_chunks.iter().enumerate() {
            if cursors[lane] >= chunk.len() {
                continue;
            }
            best = Some(match best {
                None => lane,
                Some(current) => {
                    if compare(
                        &chunk[cursors[lane]],
                        &sorted_chunks[current][cursors[current]],
                    ) == std::cmp::Ordering::Less
                    {
                        lane
                    } else {
                        current
                    }
                }
            });
        }
        let lane = best.expect("merge cursor exhausted early");
        merged.push(sorted_chunks[lane][cursors[lane]].clone());
        cursors[lane] += 1;
    }
    values.clone_from_slice(&merged);
}

/// Inclusive prefix sums of `i64` values, chunked deterministically:
/// local scans per chunk, then chunk offsets added in order. Exact
/// integer arithmetic, lane-count independent.
#[must_use]
pub fn par_scan_inclusive(values: &[i64], lanes: i32) -> Vec<i64> {
    let n = values.len();
    if n == 0 {
        return Vec::new();
    }
    let bounds = chunk_bounds(n, effective_lanes(lanes, n, 4096));
    let partials: Vec<(Vec<i64>, i64)> = run_chunks(n, lanes, 4096, |index, start, end| {
        let _ = index;
        let mut out = Vec::with_capacity(end - start);
        let mut sum = 0i64;
        for &value in &values[start..end] {
            sum += value;
            out.push(sum);
        }
        (out, sum)
    });
    let mut result = Vec::with_capacity(n);
    let mut offset = 0i64;
    for (chunk, total) in partials {
        result.extend(chunk.into_iter().map(|value| value + offset));
        offset += total;
    }
    let _ = bounds;
    result
}

/// Exclusive prefix sums (first element 0), the layout primitive for
/// stream compaction and GPU upload offsets.
#[must_use]
pub fn par_scan_exclusive(values: &[i64], lanes: i32) -> Vec<i64> {
    let inclusive = par_scan_inclusive(values, lanes);
    let mut out = Vec::with_capacity(values.len());
    let mut previous = 0i64;
    for value in inclusive {
        out.push(previous);
        previous = value;
    }
    out
}

/// Histogram of byte values. Per-chunk histograms are summed in
/// chunk order; counts are exact.
#[must_use]
pub fn par_histogram_bytes(data: &[u8], lanes: i32) -> [u64; 256] {
    let partials = run_chunks(data.len(), lanes, 8192, |_, start, end| {
        let mut histogram = [0u64; 256];
        for &byte in &data[start..end] {
            histogram[byte as usize] += 1;
        }
        histogram
    });
    let mut total = [0u64; 256];
    for partial in partials {
        for (slot, count) in total.iter_mut().zip(partial.iter()) {
            *slot += count;
        }
    }
    total
}

/// Histogram over `buckets` for values produced by `bucket_of`
/// (must return `< buckets`; out-of-range values are ignored and
/// counted in the returned overflow).
pub fn par_histogram<T, F>(
    values: &[T],
    buckets: usize,
    lanes: i32,
    bucket_of: F,
) -> ScheduleResult<(Vec<u64>, u64)>
where
    T: Sync,
    F: Fn(&T) -> usize + Sync,
{
    if buckets == 0 {
        return Err(ScheduleError::InvalidPartition("buckets must be > 0"));
    }
    let partials = run_chunks(values.len(), lanes, 4096, |_, start, end| {
        let mut histogram = vec![0u64; buckets];
        let mut overflow = 0u64;
        for value in &values[start..end] {
            let bucket = bucket_of(value);
            if bucket < buckets {
                histogram[bucket] += 1;
            } else {
                overflow += 1;
            }
        }
        (histogram, overflow)
    });
    let mut total = vec![0u64; buckets];
    let mut overflow = 0u64;
    for (partial, partial_overflow) in partials {
        for (slot, count) in total.iter_mut().zip(partial.iter()) {
            *slot += count;
        }
        overflow += partial_overflow;
    }
    Ok((total, overflow))
}

/// Index of the first element matching `predicate`, or `None`.
/// Deterministic: chunk minima are combined by smallest index, so
/// the answer is the true first match regardless of scheduling.
pub fn par_find_first<T, F>(values: &[T], lanes: i32, predicate: F) -> Option<usize>
where
    T: Sync,
    F: Fn(&T) -> bool + Sync,
{
    let partials = run_chunks(values.len(), lanes, 4096, |_, start, end| {
        (start..end).find(|&index| predicate(&values[index]))
    });
    partials.into_iter().flatten().min()
}

/// Counts matching elements; exact, lane-count independent.
pub fn par_count<T, F>(values: &[T], lanes: i32, predicate: F) -> u64
where
    T: Sync,
    F: Fn(&T) -> bool + Sync,
{
    let partials = run_chunks(values.len(), lanes, 4096, |_, start, end| {
        values[start..end]
            .iter()
            .filter(|value| predicate(value))
            .count() as u64
    });
    partials.into_iter().sum()
}

/// Parallel FNV-1a-style hash of a byte slice: each fixed-size block
/// is hashed independently and block hashes are combined in order,
/// so the result depends only on the bytes and `block_size`, never
/// on lanes. (Not equal to serial FNV-1a; it is its own documented
/// hash for chunked asset verification.)
#[must_use]
pub fn par_hash_bytes(data: &[u8], lanes: i32, block_size: usize) -> u64 {
    const OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME: u64 = 0x0000_0100_0000_01b3;
    let block_size = block_size.max(1);
    let blocks = data.len().div_ceil(block_size);
    if blocks == 0 {
        return OFFSET;
    }
    let block_hashes = run_chunks(blocks, lanes, 4, |_, start, end| {
        let mut hashes = Vec::with_capacity(end - start);
        for block in start..end {
            let slice = &data[block * block_size..((block + 1) * block_size).min(data.len())];
            let mut hash = OFFSET ^ (block as u64).wrapping_mul(PRIME);
            for &byte in slice {
                hash ^= u64::from(byte);
                hash = hash.wrapping_mul(PRIME);
            }
            hashes.push(hash);
        }
        hashes
    });
    let mut combined = OFFSET;
    for hashes in block_hashes {
        for hash in hashes {
            combined ^= hash;
            combined = combined.wrapping_mul(PRIME);
        }
    }
    combined
}

/// Stream compaction: indices of elements matching `predicate`, in
/// ascending order. Chunk results concatenate in chunk order.
pub fn par_filter_indices<T, F>(values: &[T], lanes: i32, predicate: F) -> Vec<usize>
where
    T: Sync,
    F: Fn(&T) -> bool + Sync,
{
    let partials = run_chunks(values.len(), lanes, 4096, |_, start, end| {
        (start..end)
            .filter(|&index| predicate(&values[index]))
            .collect::<Vec<usize>>()
    });
    partials.into_iter().flatten().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pseudo_random(n: usize, seed: u32) -> Vec<i64> {
        let mut state = seed;
        (0..n)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                i64::from(state % 200_000) - 100_000
            })
            .collect()
    }

    #[test]
    fn par_sort_matches_serial_and_is_stable() {
        let mut values = pseudo_random(50_000, 42);
        let mut expected = values.clone();
        expected.sort_unstable();
        par_sort(&mut values, 8, Ord::cmp);
        assert_eq!(values, expected);
        // Stability: (key, original_index) pairs keep index order.
        let mut pairs: Vec<(i64, usize)> = pseudo_random(20_000, 7)
            .into_iter()
            .enumerate()
            .map(|(index, value)| (value % 10, index))
            .collect();
        par_sort(&mut pairs, 8, |a, b| a.0.cmp(&b.0));
        for window in pairs.windows(2) {
            assert!(window[0].0 <= window[1].0);
            if window[0].0 == window[1].0 {
                assert!(window[0].1 < window[1].1, "unstable sort");
            }
        }
        // Lane count does not change the result.
        let mut one = pseudo_random(10_000, 99);
        let mut many = one.clone();
        par_sort(&mut one, 1, Ord::cmp);
        par_sort(&mut many, 16, Ord::cmp);
        assert_eq!(one, many);
    }

    #[test]
    fn scans_match_serial() {
        let values = pseudo_random(30_000, 1234);
        let mut expected = Vec::new();
        let mut sum = 0i64;
        for &value in &values {
            sum += value;
            expected.push(sum);
        }
        assert_eq!(par_scan_inclusive(&values, 8), expected);
        assert_eq!(par_scan_inclusive(&values, 1), expected);
        let exclusive = par_scan_exclusive(&values, 8);
        assert_eq!(exclusive[0], 0);
        assert_eq!(exclusive[1], values[0]);
        assert_eq!(
            exclusive[values.len() - 1] + values[values.len() - 1],
            *expected.last().unwrap()
        );
        assert!(par_scan_inclusive(&[], 8).is_empty(), "empty scan");
    }

    #[test]
    fn histogram_count_find_filter() {
        let data: Vec<u8> = (0..100_000u32).map(|i| (i % 251) as u8).collect();
        let histogram = par_histogram_bytes(&data, 8);
        assert_eq!(histogram.iter().sum::<u64>(), 100_000);
        assert_eq!(histogram, par_histogram_bytes(&data, 1));
        let values = pseudo_random(40_000, 555);
        let (buckets, overflow) =
            par_histogram(&values, 10, 8, |v| v.rem_euclid(10) as usize).unwrap();
        assert_eq!(buckets.iter().sum::<u64>(), 40_000);
        assert_eq!(overflow, 0);
        assert!(par_histogram(&values, 0, 8, |_| 0).is_err());
        let first_negative = values.iter().position(|&v| v < -99_000);
        assert_eq!(par_find_first(&values, 8, |&v| v < -99_000), first_negative);
        assert_eq!(par_find_first(&values, 8, |&v| v > 1_000_000), None);
        let expected_count = values.iter().filter(|&&v| v >= 0).count() as u64;
        assert_eq!(par_count(&values, 8, |&v| v >= 0), expected_count);
        let indices = par_filter_indices(&values, 8, |&v| v >= 99_000);
        assert!(indices.windows(2).all(|w| w[0] < w[1]));
        assert!(indices.iter().all(|&i| values[i] >= 99_000));
    }

    #[test]
    fn hash_is_lane_independent_and_sensitive() {
        let data: Vec<u8> = (0..300_000u32).map(|i| ((i / 31) % 256) as u8).collect();
        let a = par_hash_bytes(&data, 1, 65_536);
        let b = par_hash_bytes(&data, 8, 65_536);
        assert_eq!(a, b);
        let mut changed = data.clone();
        changed[123_456] ^= 0xFF;
        assert_ne!(par_hash_bytes(&changed, 8, 65_536), a);
        assert_eq!(par_hash_bytes(&[], 8, 1024), par_hash_bytes(&[], 1, 1024));
    }

    #[test]
    fn effective_lanes_clamps() {
        assert_eq!(effective_lanes(8, 10, 4096), 1);
        assert!(effective_lanes(8, 1_000_000, 4096) >= 1);
        assert_eq!(effective_lanes(1, 1_000_000, 4096), 1);
    }
}
