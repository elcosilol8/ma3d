//! Deterministic job scheduling for simulation systems.
//!
//! Parallelism must never change simulation results: the same tick
//! produces the same state on a 2-core laptop and a 16-core desktop,
//! or replays and rollback desync. This crate therefore separates
//! *planning* (a pure function of the task graph and lane count:
//! which lane runs what, in which wave) from *execution* (waves run
//! on real threads, results merge in task-id order). Costs are
//! caller-estimated integers, never wall time, so the plan itself is
//! reproducible and testable.
//!
//! Migrated from Kotlin `dev.ma3d.core.DeterministicJobs` per
//! ADR-0044 with identical planning semantics: wave assignment by
//! longest dependency chain, list scheduling onto the earliest
//! available lane (ties to the least loaded lane, then lane index),
//! identical partitioning, reduction and frame-budget rules. The
//! shared vectors in `native/equivalence/jobs.json` pin the plans.

pub mod parallel;

use std::collections::BTreeMap;

/// One unit of deterministic work. Lower `priority` runs earlier
/// within a wave.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskSpec {
    pub id: String,
    pub dependencies: Vec<String>,
    pub priority: i32,
    pub estimated_cost: i32,
}

impl TaskSpec {
    pub fn new(id: &str, dependencies: &[&str], priority: i32, estimated_cost: i32) -> Self {
        Self {
            id: id.to_string(),
            dependencies: dependencies.iter().map(|d| (*d).to_string()).collect(),
            priority,
            estimated_cost,
        }
    }
}

/// Where one task landed in a [`SchedulePlan`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScheduledTask {
    pub id: String,
    pub wave: i32,
    pub lane: i32,
    pub start_cost: i64,
    pub estimated_cost: i32,
}

impl ScheduledTask {
    #[must_use]
    pub fn end_cost(&self) -> i64 {
        self.start_cost + i64::from(self.estimated_cost)
    }
}

/// Typed scheduling failure (Kotlin `ScheduleException`/`require`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ScheduleError {
    BlankTaskId,
    NonPositiveCost(String),
    SelfDependency(String),
    DuplicateTaskId(String),
    UnknownDependency {
        task: String,
        dependency: String,
    },
    /// Dependency cycle; carries the stuck task ids, sorted.
    Cycle(Vec<String>),
    InvalidLaneCount,
    InvalidPartition(&'static str),
    InvalidRetryPolicy(&'static str),
    InvalidFrameBudget(&'static str),
    DuplicateQueuedJob(String),
}

impl std::fmt::Display for ScheduleError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::BlankTaskId => write!(f, "task id must not be blank"),
            Self::NonPositiveCost(id) => write!(f, "estimatedCost must be positive for {id}"),
            Self::SelfDependency(id) => write!(f, "task {id} cannot depend on itself"),
            Self::DuplicateTaskId(id) => write!(f, "duplicate task id: {id}"),
            Self::UnknownDependency { task, dependency } => {
                write!(f, "task {task} depends on unknown task {dependency}")
            }
            Self::Cycle(stuck) => write!(f, "dependency cycle among tasks: {stuck:?}"),
            Self::InvalidLaneCount => write!(f, "laneCount must be >= 1"),
            Self::InvalidPartition(why) => write!(f, "invalid partition: {why}"),
            Self::InvalidRetryPolicy(why) => write!(f, "invalid retry policy: {why}"),
            Self::InvalidFrameBudget(why) => write!(f, "invalid frame budget: {why}"),
            Self::DuplicateQueuedJob(id) => write!(f, "duplicate queued job: {id}"),
        }
    }
}

impl std::error::Error for ScheduleError {}

pub type ScheduleResult<T> = Result<T, ScheduleError>;

/// Immutable execution plan: waves of tasks whose dependencies
/// finished in earlier waves, each task pinned to a lane by list
/// scheduling. `critical_path_cost` (on the scheduler) is the lower
/// bound any schedule must respect; `makespan_cost` is what this plan
/// achieves.
#[derive(Debug, Clone, PartialEq)]
pub struct SchedulePlan {
    pub tasks: Vec<ScheduledTask>,
    pub lane_count: i32,
}

impl SchedulePlan {
    #[must_use]
    pub fn wave_count(&self) -> i32 {
        self.tasks.iter().map(|t| t.wave).max().map_or(0, |w| w + 1)
    }

    #[must_use]
    pub fn makespan_cost(&self) -> i64 {
        self.tasks
            .iter()
            .map(ScheduledTask::end_cost)
            .max()
            .unwrap_or(0)
    }

    #[must_use]
    pub fn total_cost(&self) -> i64 {
        self.tasks.iter().map(|t| i64::from(t.estimated_cost)).sum()
    }

    #[must_use]
    pub fn task(&self, id: &str) -> Option<&ScheduledTask> {
        self.tasks.iter().find(|t| t.id == id)
    }

    /// Tasks of one wave sorted by (lane, id), as Kotlin `wave`.
    #[must_use]
    pub fn wave(&self, index: i32) -> Vec<&ScheduledTask> {
        let mut out: Vec<&ScheduledTask> = self.tasks.iter().filter(|t| t.wave == index).collect();
        out.sort_by(|a, b| a.lane.cmp(&b.lane).then(a.id.cmp(&b.id)));
        out
    }

    #[must_use]
    pub fn waves(&self) -> Vec<Vec<&ScheduledTask>> {
        (0..self.wave_count()).map(|w| self.wave(w)).collect()
    }

    #[must_use]
    pub fn lane_loads(&self) -> Vec<i64> {
        let mut loads = vec![0i64; self.lane_count.max(0) as usize];
        for task in &self.tasks {
            loads[task.lane as usize] += i64::from(task.estimated_cost);
        }
        loads
    }

    /// Makespan over the ideal totalCost/lanes; 1.0 is perfect balance.
    #[must_use]
    pub fn imbalance(&self) -> f64 {
        let total = self.total_cost();
        if total == 0 || self.lane_count == 0 {
            return 1.0;
        }
        let ideal = total as f64 / f64::from(self.lane_count);
        self.makespan_cost() as f64 / ideal
    }

    #[must_use]
    pub fn describe(&self) -> String {
        format!(
            "plan tasks={} waves={} lanes={} makespan={} total={} imbalance={:.2}",
            self.tasks.len(),
            self.wave_count(),
            self.lane_count,
            self.makespan_cost(),
            self.total_cost(),
            self.imbalance()
        )
    }
}

/// Builds and executes deterministic schedules. Planning validates
/// the graph (unknown dependencies, cycles) and is pure; execution
/// runs wave by wave on scoped threads, merging results in task-id
/// order regardless of completion order.
#[derive(Debug, Clone, Copy)]
pub struct DeterministicJobScheduler {
    pub lane_count: i32,
}

impl DeterministicJobScheduler {
    pub fn new(lane_count: i32) -> ScheduleResult<Self> {
        if lane_count < 1 {
            return Err(ScheduleError::InvalidLaneCount);
        }
        Ok(Self { lane_count })
    }

    pub fn plan(&self, tasks: &[TaskSpec]) -> ScheduleResult<SchedulePlan> {
        validate(tasks)?;
        // Waves are dependency depths (0 = no dependencies), computed
        // with Kahn's algorithm in O(tasks + edges): a task joins
        // the wave after its deepest dependency. This is exactly the
        // ready-set iteration the Kotlin planner performs, without
        // rescanning every remaining task per wave.
        let index_of: BTreeMap<&str, usize> = tasks
            .iter()
            .enumerate()
            .map(|(index, task)| (task.id.as_str(), index))
            .collect();
        let mut dependents: Vec<Vec<usize>> = vec![Vec::new(); tasks.len()];
        let mut pending_deps: Vec<usize> = vec![0; tasks.len()];
        for (index, task) in tasks.iter().enumerate() {
            pending_deps[index] = task.dependencies.len();
            for dependency in &task.dependencies {
                dependents[index_of[dependency.as_str()]].push(index);
            }
        }
        let mut wave_of: Vec<i32> = vec![-1; tasks.len()];
        let mut frontier: Vec<usize> = (0..tasks.len())
            .filter(|&index| pending_deps[index] == 0)
            .collect();
        let mut wave = 0i32;
        let mut placed = 0usize;
        while !frontier.is_empty() {
            let mut next: Vec<usize> = Vec::new();
            for &index in &frontier {
                wave_of[index] = wave;
                placed += 1;
                for &dependent in &dependents[index] {
                    pending_deps[dependent] -= 1;
                    if pending_deps[dependent] == 0 {
                        next.push(dependent);
                    }
                }
            }
            frontier = next;
            wave += 1;
        }
        if placed != tasks.len() {
            let mut stuck: Vec<String> = tasks
                .iter()
                .zip(wave_of.iter())
                .filter(|(_, &task_wave)| task_wave < 0)
                .map(|(task, _)| task.id.clone())
                .collect();
            stuck.sort();
            return Err(ScheduleError::Cycle(stuck));
        }
        let mut lane_available_at = vec![0i64; self.lane_count as usize];
        let mut end_cost_of: Vec<i64> = vec![0; tasks.len()];
        let mut scheduled = Vec::with_capacity(tasks.len());
        let mut ordered: Vec<usize> = (0..tasks.len()).collect();
        ordered.sort_by(|&a, &b| {
            wave_of[a]
                .cmp(&wave_of[b])
                .then(tasks[a].priority.cmp(&tasks[b].priority))
                .then(tasks[a].id.cmp(&tasks[b].id))
        });
        for index in ordered {
            let task = &tasks[index];
            let dependency_end = task
                .dependencies
                .iter()
                .map(|dep| end_cost_of[index_of[dep.as_str()]])
                .max()
                .unwrap_or(0);
            let mut best_lane = 0usize;
            let mut best_start = i64::MAX;
            for lane in 0..self.lane_count as usize {
                let start = lane_available_at[lane].max(dependency_end);
                // Earliest start wins; ties go to the least loaded
                // lane so dependency-bound chains do not pile onto
                // lane 0 (Kotlin parity).
                let better = start < best_start
                    || (start == best_start
                        && lane_available_at[lane] < lane_available_at[best_lane]);
                if better {
                    best_start = start;
                    best_lane = lane;
                }
            }
            let entry = ScheduledTask {
                id: task.id.clone(),
                wave: wave_of[index],
                lane: best_lane as i32,
                start_cost: best_start,
                estimated_cost: task.estimated_cost,
            };
            lane_available_at[best_lane] = entry.end_cost();
            end_cost_of[index] = entry.end_cost();
            scheduled.push(entry);
        }
        Ok(SchedulePlan {
            tasks: scheduled,
            lane_count: self.lane_count,
        })
    }

    /// Longest dependency chain cost: no schedule can beat this bound.
    pub fn critical_path_cost(&self, tasks: &[TaskSpec]) -> ScheduleResult<i64> {
        fn longest(
            id: &str,
            by_id: &BTreeMap<&str, &TaskSpec>,
            memo: &mut BTreeMap<String, i64>,
            visiting: &mut Vec<String>,
        ) -> ScheduleResult<i64> {
            if let Some(&cached) = memo.get(id) {
                return Ok(cached);
            }
            if visiting.iter().any(|v| v == id) {
                return Err(ScheduleError::Cycle(vec![id.to_string()]));
            }
            visiting.push(id.to_string());
            let task = by_id[id];
            let mut dependency_best = 0i64;
            for dep in &task.dependencies {
                dependency_best = dependency_best.max(longest(dep, by_id, memo, visiting)?);
            }
            visiting.retain(|v| v != id);
            let result = dependency_best + i64::from(task.estimated_cost);
            memo.insert(id.to_string(), result);
            Ok(result)
        }
        validate(tasks)?;
        let by_id: BTreeMap<&str, &TaskSpec> = tasks.iter().map(|t| (t.id.as_str(), t)).collect();
        let mut memo = BTreeMap::new();
        let mut best = 0i64;
        for task in tasks {
            best = best.max(longest(&task.id, &by_id, &mut memo, &mut Vec::new())?);
        }
        Ok(best)
    }

    /// Executes `work` for every task wave by wave. Within a wave,
    /// tasks run on scoped threads (at most `lane_count` at a time,
    /// in id order batches); results return keyed by task id in
    /// sorted order. The earliest failing task in id order is the
    /// error, exactly like the Kotlin executor.
    pub fn execute<R, E, F>(
        &self,
        tasks: &[TaskSpec],
        work: F,
    ) -> Result<BTreeMap<String, R>, ExecuteError<E>>
    where
        R: Send,
        E: Send,
        F: Fn(&str) -> Result<R, E> + Sync,
    {
        let plan = self.plan(tasks).map_err(ExecuteError::Schedule)?;
        let mut results: BTreeMap<String, R> = BTreeMap::new();
        for wave_tasks in plan.waves() {
            let mut ordered_ids: Vec<&str> = wave_tasks.iter().map(|t| t.id.as_str()).collect();
            ordered_ids.sort_unstable();
            for batch in ordered_ids.chunks(self.lane_count.max(1) as usize) {
                let batch_results: Vec<Result<R, E>> = std::thread::scope(|scope| {
                    let handles: Vec<_> = batch.iter().map(|id| scope.spawn(|| work(id))).collect();
                    handles
                        .into_iter()
                        .map(|handle| {
                            handle
                                .join()
                                .unwrap_or_else(|_| panic!("job thread panicked"))
                        })
                        .collect()
                });
                for (id, result) in batch.iter().zip(batch_results) {
                    match result {
                        Ok(value) => {
                            results.insert((*id).to_string(), value);
                        }
                        Err(error) => {
                            return Err(ExecuteError::Task {
                                id: (*id).to_string(),
                                error,
                            });
                        }
                    }
                }
            }
        }
        Ok(results)
    }
}

/// Execution failure: planning failed, or a task failed (earliest in
/// id order within its wave).
#[derive(Debug)]
pub enum ExecuteError<E> {
    Schedule(ScheduleError),
    Task { id: String, error: E },
}

fn validate(tasks: &[TaskSpec]) -> ScheduleResult<()> {
    let mut by_id: BTreeMap<&str, &TaskSpec> = BTreeMap::new();
    for task in tasks {
        if task.id.trim().is_empty() {
            return Err(ScheduleError::BlankTaskId);
        }
        if task.estimated_cost <= 0 {
            return Err(ScheduleError::NonPositiveCost(task.id.clone()));
        }
        if task.dependencies.iter().any(|d| d == &task.id) {
            return Err(ScheduleError::SelfDependency(task.id.clone()));
        }
        if by_id.insert(task.id.as_str(), task).is_some() {
            return Err(ScheduleError::DuplicateTaskId(task.id.clone()));
        }
    }
    for task in tasks {
        for dependency in &task.dependencies {
            if !by_id.contains_key(dependency.as_str()) {
                return Err(ScheduleError::UnknownDependency {
                    task: task.id.clone(),
                    dependency: dependency.clone(),
                });
            }
        }
    }
    Ok(())
}

/// How a range is split into deterministic chunks for parallel loops.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PartitionStrategy {
    /// Equal chunks, one per lane: best when per-item cost is uniform.
    Static,
    /// Many small chunks handed out in order: balances skewed costs,
    /// still deterministic merge.
    Guided,
    /// Fixed chunk size regardless of lane count.
    Fixed,
}

/// Half-open index range `[start, end_exclusive)`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct IndexRange {
    pub start: i32,
    pub end_exclusive: i32,
}

impl IndexRange {
    #[must_use]
    pub fn size(&self) -> i32 {
        self.end_exclusive - self.start
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.size() <= 0
    }
}

/// Pure range partitioning: same inputs, same chunks, every machine.
#[derive(Debug)]
pub struct WorkPartitioner;

impl WorkPartitioner {
    pub fn partition(
        item_count: i32,
        lane_count: i32,
        strategy: PartitionStrategy,
        fixed_chunk_size: i32,
    ) -> ScheduleResult<Vec<IndexRange>> {
        if item_count < 0 {
            return Err(ScheduleError::InvalidPartition(
                "itemCount must not be negative",
            ));
        }
        if lane_count < 1 {
            return Err(ScheduleError::InvalidPartition("laneCount must be >= 1"));
        }
        if fixed_chunk_size <= 0 {
            return Err(ScheduleError::InvalidPartition(
                "fixedChunkSize must be positive",
            ));
        }
        if item_count == 0 {
            return Ok(Vec::new());
        }
        Ok(match strategy {
            PartitionStrategy::Static => static_chunks(item_count, lane_count),
            PartitionStrategy::Guided => guided_chunks(item_count, lane_count),
            PartitionStrategy::Fixed => fixed_chunks(item_count, fixed_chunk_size),
        })
    }
}

fn static_chunks(item_count: i32, lane_count: i32) -> Vec<IndexRange> {
    let chunks = lane_count.min(item_count);
    let base = item_count / chunks;
    let remainder = item_count % chunks;
    let mut ranges = Vec::new();
    let mut start = 0;
    for chunk in 0..chunks {
        let size = base + i32::from(chunk < remainder);
        ranges.push(IndexRange {
            start,
            end_exclusive: start + size,
        });
        start += size;
    }
    ranges
}

fn guided_chunks(item_count: i32, lane_count: i32) -> Vec<IndexRange> {
    let mut ranges = Vec::new();
    let mut start = 0;
    while start < item_count {
        let remaining = item_count - start;
        let size = (remaining / (lane_count * 2)).max(1);
        let end = (start + size).min(item_count);
        ranges.push(IndexRange {
            start,
            end_exclusive: end,
        });
        start = end;
    }
    ranges
}

fn fixed_chunks(item_count: i32, chunk_size: i32) -> Vec<IndexRange> {
    let mut ranges = Vec::new();
    let mut start = 0;
    while start < item_count {
        let end = (start + chunk_size).min(item_count);
        ranges.push(IndexRange {
            start,
            end_exclusive: end,
        });
        start = end;
    }
    ranges
}

/// Deterministic parallel algorithms over indexed data. Partial
/// results combine in chunk order (reductions by a fixed pairwise
/// tree), so floating-point sums are bit-identical for any lane
/// count when chunking is fixed — and chunking depends only on item
/// count and strategy, not the machine, with
/// [`PartitionStrategy::Fixed`].
#[derive(Debug)]
pub struct DeterministicParallel;

impl DeterministicParallel {
    /// Parallel map preserving input order. Runs chunks on scoped
    /// threads in batches of `lane_count`.
    pub fn map<T, R, F>(
        items: &[T],
        lane_count: i32,
        strategy: PartitionStrategy,
        transform: F,
    ) -> ScheduleResult<Vec<R>>
    where
        T: Sync,
        R: Send,
        F: Fn(usize, &T) -> R + Sync,
    {
        let ranges = WorkPartitioner::partition(items.len() as i32, lane_count, strategy, 256)?;
        if ranges.len() <= 1 {
            return Ok(items
                .iter()
                .enumerate()
                .map(|(index, item)| transform(index, item))
                .collect());
        }
        // One scoped thread per lane, each walking a contiguous
        // block of ranges: same chunk boundaries and merge order as
        // spawning per range, without thread churn on many chunks.
        let lanes = (lane_count.max(1) as usize).min(ranges.len());
        let ranges_per_lane = ranges.len().div_ceil(lanes);
        let lane_results: Vec<Vec<R>> = std::thread::scope(|scope| {
            let handles: Vec<_> = ranges
                .chunks(ranges_per_lane)
                .map(|lane_ranges| {
                    let transform = &transform;
                    scope.spawn(move || {
                        let mut lane_out: Vec<R> = Vec::new();
                        for range in lane_ranges {
                            lane_out
                                .extend((range.start..range.end_exclusive).map(|index| {
                                    transform(index as usize, &items[index as usize])
                                }));
                        }
                        lane_out
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|h| h.join().unwrap_or_else(|_| panic!("job thread panicked")))
                .collect()
        });
        let mut out: Vec<R> = Vec::with_capacity(items.len());
        for chunk in lane_results {
            out.extend(chunk);
        }
        Ok(out)
    }

    /// Tree reduction: chunk partials combine pairwise in index
    /// order. `combine` must be associative for the result to be
    /// meaningful, but the association order is fixed either way —
    /// that is the determinism point.
    pub fn reduce<T, F>(
        items: &[T],
        lane_count: i32,
        identity: T,
        chunk_size: i32,
        combine: F,
    ) -> ScheduleResult<T>
    where
        T: Clone + Send + Sync,
        F: Fn(T, T) -> T + Sync,
    {
        if items.is_empty() {
            return Ok(identity);
        }
        let ranges = WorkPartitioner::partition(
            items.len() as i32,
            lane_count,
            PartitionStrategy::Fixed,
            chunk_size,
        )?;
        // One scoped thread per lane over contiguous range blocks;
        // partials stay in range order, so the tree reduction below
        // is bit-identical to spawning a thread per range.
        let lanes = (lane_count.max(1) as usize).min(ranges.len());
        let ranges_per_lane = ranges.len().div_ceil(lanes);
        let lane_partials: Vec<Vec<T>> = std::thread::scope(|scope| {
            let handles: Vec<_> = ranges
                .chunks(ranges_per_lane)
                .map(|lane_ranges| {
                    let combine = &combine;
                    let identity = identity.clone();
                    scope.spawn(move || {
                        lane_ranges
                            .iter()
                            .map(|range| {
                                let mut accumulator = identity.clone();
                                for index in range.start..range.end_exclusive {
                                    accumulator =
                                        combine(accumulator, items[index as usize].clone());
                                }
                                accumulator
                            })
                            .collect::<Vec<T>>()
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|h| h.join().unwrap_or_else(|_| panic!("job thread panicked")))
                .collect()
        });
        let mut partials: Vec<T> = Vec::with_capacity(ranges.len());
        for chunk in lane_partials {
            partials.extend(chunk);
        }
        while partials.len() > 1 {
            let mut next = Vec::with_capacity(partials.len() / 2 + 1);
            let mut iter = partials.into_iter();
            while let Some(first) = iter.next() {
                match iter.next() {
                    Some(second) => next.push(combine(first, second)),
                    None => next.push(first),
                }
            }
            partials = next;
        }
        Ok(partials.into_iter().next().expect("non-empty"))
    }

    /// Deterministic double sum: fixed chunking makes it
    /// lane-count independent.
    pub fn sum_doubles(values: &[f64], lane_count: i32, chunk_size: i32) -> ScheduleResult<f64> {
        Self::reduce(values, lane_count, 0.0, chunk_size, |a, b| a + b)
    }

    /// Prefix sums computed chunk-wise with deterministic carry
    /// propagation.
    pub fn prefix_sums(
        values: &[i64],
        lane_count: i32,
        chunk_size: i32,
    ) -> ScheduleResult<Vec<i64>> {
        let ranges = WorkPartitioner::partition(
            values.len() as i32,
            lane_count,
            PartitionStrategy::Fixed,
            chunk_size,
        )?;
        let chunk_totals: Vec<i64> = ranges
            .iter()
            .map(|range| {
                values[range.start as usize..range.end_exclusive as usize]
                    .iter()
                    .sum()
            })
            .collect();
        let mut carries = vec![0i64; ranges.len()];
        let mut running = 0i64;
        for i in 0..ranges.len() {
            carries[i] = running;
            running += chunk_totals[i];
        }
        let mut out = vec![0i64; values.len()];
        for (chunk_index, range) in ranges.iter().enumerate() {
            let mut accumulator = carries[chunk_index];
            for index in range.start..range.end_exclusive {
                accumulator += values[index as usize];
                out[index as usize] = accumulator;
            }
        }
        Ok(out)
    }
}

/// Retry policy with deterministic backoff (tick counts, never wall
/// time).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RetryPolicy {
    pub max_attempts: i32,
    pub initial_backoff_ticks: i64,
    pub backoff_multiplier: i64,
    pub max_backoff_ticks: i64,
}

impl Default for RetryPolicy {
    fn default() -> Self {
        Self {
            max_attempts: 3,
            initial_backoff_ticks: 1,
            backoff_multiplier: 2,
            max_backoff_ticks: 64,
        }
    }
}

impl RetryPolicy {
    pub fn new(
        max_attempts: i32,
        initial_backoff_ticks: i64,
        backoff_multiplier: i64,
        max_backoff_ticks: i64,
    ) -> ScheduleResult<Self> {
        if max_attempts < 1 {
            return Err(ScheduleError::InvalidRetryPolicy(
                "maxAttempts must be >= 1",
            ));
        }
        if initial_backoff_ticks < 0 {
            return Err(ScheduleError::InvalidRetryPolicy(
                "initialBackoffTicks must not be negative",
            ));
        }
        if backoff_multiplier < 1 {
            return Err(ScheduleError::InvalidRetryPolicy(
                "backoffMultiplier must be >= 1",
            ));
        }
        if max_backoff_ticks < initial_backoff_ticks {
            return Err(ScheduleError::InvalidRetryPolicy(
                "maxBackoffTicks below initial",
            ));
        }
        Ok(Self {
            max_attempts,
            initial_backoff_ticks,
            backoff_multiplier,
            max_backoff_ticks,
        })
    }

    /// Backoff before attempt `attempt` (1-based; attempt 1 is immediate).
    #[must_use]
    pub fn backoff_ticks(&self, attempt: i32) -> i64 {
        if attempt <= 1 {
            return 0;
        }
        let mut backoff = self.initial_backoff_ticks;
        for _ in 0..attempt - 2 {
            backoff = (backoff * self.backoff_multiplier).min(self.max_backoff_ticks);
        }
        backoff.min(self.max_backoff_ticks)
    }

    #[must_use]
    pub fn total_backoff_ticks(&self) -> i64 {
        (1..=self.max_attempts).map(|a| self.backoff_ticks(a)).sum()
    }
}

/// Outcome of [`run_with_retry`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RetryOutcome<R, E> {
    Success { value: R, attempts: i32 },
    Failure { error: E, attempts: i32 },
}

/// Runs `work` with retries; the tick waiter is injected so tests
/// never sleep and simulation time stays deterministic.
pub fn run_with_retry<R, E, W, F>(
    policy: &RetryPolicy,
    mut wait_ticks: W,
    mut work: F,
) -> RetryOutcome<R, E>
where
    W: FnMut(i64),
    F: FnMut(i32) -> Result<R, E>,
{
    let mut last_error: Option<E> = None;
    for attempt in 1..=policy.max_attempts {
        let backoff = policy.backoff_ticks(attempt);
        if backoff > 0 {
            wait_ticks(backoff);
        }
        match work(attempt) {
            Ok(value) => {
                return RetryOutcome::Success {
                    value,
                    attempts: attempt,
                }
            }
            Err(error) => last_error = Some(error),
        }
    }
    RetryOutcome::Failure {
        error: last_error.expect("at least one attempt ran"),
        attempts: policy.max_attempts,
    }
}

/// Frame job budget: admits tasks in priority order until the
/// estimated cost budget is spent; the rest defer to the next frame
/// in the same order. Admission is a pure function of the queue, so
/// deferral is deterministic and a starved low-priority task ages up
/// instead of waiting forever.
#[derive(Debug, Clone)]
pub struct FrameJobBudget {
    pub budget_cost_per_frame: i32,
    pub aging_frames_per_priority_step: i32,
    queue: Vec<QueuedJob>,
}

/// One queued frame job.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueuedJob {
    pub id: String,
    pub priority: i32,
    pub estimated_cost: i32,
    pub enqueued_frame: i64,
}

/// Admission result for one frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Admission {
    pub admitted: Vec<QueuedJob>,
    pub deferred: Vec<QueuedJob>,
    pub spent_cost: i32,
}

impl FrameJobBudget {
    pub fn new(
        budget_cost_per_frame: i32,
        aging_frames_per_priority_step: i32,
    ) -> ScheduleResult<Self> {
        if budget_cost_per_frame <= 0 {
            return Err(ScheduleError::InvalidFrameBudget(
                "budgetCostPerFrame must be positive",
            ));
        }
        if aging_frames_per_priority_step <= 0 {
            return Err(ScheduleError::InvalidFrameBudget(
                "agingFramesPerPriorityStep must be positive",
            ));
        }
        Ok(Self {
            budget_cost_per_frame,
            aging_frames_per_priority_step,
            queue: Vec::new(),
        })
    }

    #[must_use]
    pub fn pending_count(&self) -> usize {
        self.queue.len()
    }

    pub fn enqueue(
        &mut self,
        id: &str,
        priority: i32,
        estimated_cost: i32,
        frame: i64,
    ) -> ScheduleResult<()> {
        if id.trim().is_empty() {
            return Err(ScheduleError::BlankTaskId);
        }
        if estimated_cost <= 0 {
            return Err(ScheduleError::NonPositiveCost(id.to_string()));
        }
        if self.queue.iter().any(|job| job.id == id) {
            return Err(ScheduleError::DuplicateQueuedJob(id.to_string()));
        }
        self.queue.push(QueuedJob {
            id: id.to_string(),
            priority,
            estimated_cost,
            enqueued_frame: frame,
        });
        Ok(())
    }

    pub fn cancel(&mut self, id: &str) -> bool {
        let before = self.queue.len();
        self.queue.retain(|job| job.id != id);
        self.queue.len() != before
    }

    /// Effective priority after aging: long-waiting jobs rise.
    #[must_use]
    pub fn effective_priority(&self, job: &QueuedJob, frame: i64) -> i64 {
        let waited = (frame - job.enqueued_frame).max(0);
        i64::from(job.priority) - waited / i64::from(self.aging_frames_per_priority_step)
    }

    /// Admits jobs for `frame`. A single job larger than the whole
    /// budget is still admitted alone, so oversized work makes
    /// progress instead of deadlocking the queue.
    pub fn admit_frame(&mut self, frame: i64) -> Admission {
        let mut ordered = self.queue.clone();
        ordered.sort_by(|a, b| {
            self.effective_priority(a, frame)
                .cmp(&self.effective_priority(b, frame))
                .then(a.enqueued_frame.cmp(&b.enqueued_frame))
                .then(a.id.cmp(&b.id))
        });
        let mut admitted = Vec::new();
        let mut deferred = Vec::new();
        let mut spent = 0i32;
        for job in ordered {
            let fits = spent + job.estimated_cost <= self.budget_cost_per_frame;
            if fits || admitted.is_empty() {
                spent += job.estimated_cost;
                admitted.push(job);
            } else {
                deferred.push(job);
            }
        }
        let admitted_ids: Vec<&str> = admitted.iter().map(|j| j.id.as_str()).collect();
        self.queue
            .retain(|job| !admitted_ids.contains(&job.id.as_str()));
        Admission {
            admitted,
            deferred,
            spent_cost: spent,
        }
    }

    #[must_use]
    pub fn pending(&self) -> Vec<QueuedJob> {
        self.queue.clone()
    }

    pub fn clear(&mut self) {
        self.queue.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn graph() -> Vec<TaskSpec> {
        vec![
            TaskSpec::new("input", &[], 0, 2),
            TaskSpec::new("physics", &["input"], 0, 10),
            TaskSpec::new("animation", &["input"], 1, 4),
            TaskSpec::new("render", &["physics", "animation"], 0, 6),
            TaskSpec::new("audio", &[], 2, 3),
        ]
    }

    #[test]
    fn plan_waves_lanes_and_makespan() {
        let scheduler = DeterministicJobScheduler::new(2).unwrap();
        let plan = scheduler.plan(&graph()).unwrap();
        assert_eq!(plan.wave_count(), 3);
        assert_eq!(plan.task("input").unwrap().wave, 0);
        assert_eq!(plan.task("physics").unwrap().wave, 1);
        assert_eq!(plan.task("render").unwrap().wave, 2);
        assert_eq!(plan.total_cost(), 25);
        assert_eq!(scheduler.critical_path_cost(&graph()).unwrap(), 18);
        assert!(plan.makespan_cost() >= 18);
        // Deterministic: planning twice gives the identical plan.
        assert_eq!(plan, scheduler.plan(&graph()).unwrap());
        assert!(plan.describe().starts_with("plan tasks=5"));
    }

    #[test]
    fn plan_rejects_cycles_and_bad_graphs() {
        let scheduler = DeterministicJobScheduler::new(2).unwrap();
        let cyclic = vec![
            TaskSpec::new("a", &["b"], 0, 1),
            TaskSpec::new("b", &["a"], 0, 1),
        ];
        assert_eq!(
            scheduler.plan(&cyclic),
            Err(ScheduleError::Cycle(vec!["a".into(), "b".into()]))
        );
        assert!(matches!(
            scheduler.plan(&[TaskSpec::new("a", &["ghost"], 0, 1)]),
            Err(ScheduleError::UnknownDependency { .. })
        ));
        assert!(matches!(
            scheduler.plan(&[TaskSpec::new("a", &[], 0, 1), TaskSpec::new("a", &[], 0, 1)]),
            Err(ScheduleError::DuplicateTaskId(_))
        ));
        assert!(DeterministicJobScheduler::new(0).is_err());
    }

    #[test]
    fn execute_merges_in_id_order_and_reports_earliest_failure() {
        let scheduler = DeterministicJobScheduler::new(4).unwrap();
        let results = scheduler
            .execute(&graph(), |id| Ok::<_, String>(id.len()))
            .unwrap();
        let keys: Vec<&String> = results.keys().collect();
        assert_eq!(
            keys,
            vec!["animation", "audio", "input", "physics", "render"]
        );
        let failure = scheduler.execute(&graph(), |id| {
            if id == "physics" || id == "animation" {
                Err(format!("boom {id}"))
            } else {
                Ok(1)
            }
        });
        match failure {
            Err(ExecuteError::Task { id, .. }) => assert_eq!(id, "animation"),
            other => panic!("expected task failure, got {other:?}"),
        }
    }

    #[test]
    fn partitioning_strategies() {
        let ranges = WorkPartitioner::partition(10, 3, PartitionStrategy::Static, 256).unwrap();
        assert_eq!(
            ranges,
            vec![
                IndexRange {
                    start: 0,
                    end_exclusive: 4
                },
                IndexRange {
                    start: 4,
                    end_exclusive: 7
                },
                IndexRange {
                    start: 7,
                    end_exclusive: 10
                },
            ]
        );
        let guided = WorkPartitioner::partition(100, 2, PartitionStrategy::Guided, 256).unwrap();
        assert_eq!(guided.first().unwrap().size(), 25);
        assert_eq!(guided.last().unwrap().end_exclusive, 100);
        let fixed = WorkPartitioner::partition(10, 8, PartitionStrategy::Fixed, 3).unwrap();
        assert_eq!(fixed.len(), 4);
        assert_eq!(
            WorkPartitioner::partition(0, 4, PartitionStrategy::Static, 256).unwrap(),
            [] as [IndexRange; 0]
        );
        assert!(WorkPartitioner::partition(-1, 4, PartitionStrategy::Static, 256).is_err());
    }

    #[test]
    fn deterministic_parallel_map_reduce_prefix() {
        let items: Vec<i64> = (0..1000).collect();
        let doubled =
            DeterministicParallel::map(&items, 4, PartitionStrategy::Static, |_, v| v * 2).unwrap();
        assert_eq!(doubled[999], 1998);
        // Lane-count independent float sum with fixed chunking.
        let values: Vec<f64> = (0..10_000).map(|i| 1.0 / (f64::from(i) + 1.0)).collect();
        let one = DeterministicParallel::sum_doubles(&values, 1, 256).unwrap();
        let many = DeterministicParallel::sum_doubles(&values, 8, 256).unwrap();
        assert_eq!(one.to_bits(), many.to_bits());
        let prefix = DeterministicParallel::prefix_sums(&[1, 2, 3, 4, 5], 2, 2).unwrap();
        assert_eq!(prefix, vec![1, 3, 6, 10, 15]);
    }

    #[test]
    fn retry_policy_backoff_and_outcomes() {
        let policy = RetryPolicy::default();
        assert_eq!(policy.backoff_ticks(1), 0);
        assert_eq!(policy.backoff_ticks(2), 1);
        assert_eq!(policy.backoff_ticks(3), 2);
        assert_eq!(policy.total_backoff_ticks(), 3);
        let capped = RetryPolicy::new(6, 10, 3, 25).unwrap();
        assert_eq!(capped.backoff_ticks(5), 25);

        let mut waits = Vec::new();
        let mut attempts = 0;
        let outcome = run_with_retry(
            &policy,
            |ticks| waits.push(ticks),
            |attempt| {
                attempts = attempt;
                if attempt < 3 {
                    Err("nope")
                } else {
                    Ok(42)
                }
            },
        );
        assert_eq!(
            outcome,
            RetryOutcome::Success {
                value: 42,
                attempts: 3
            }
        );
        assert_eq!(waits, vec![1, 2]);
        assert_eq!(attempts, 3);
        let failure: RetryOutcome<i32, &str> = run_with_retry(&policy, |_| {}, |_| Err("always"));
        assert_eq!(
            failure,
            RetryOutcome::Failure {
                error: "always",
                attempts: 3
            }
        );
    }

    #[test]
    fn frame_budget_admission_aging_and_oversized() {
        let mut budget = FrameJobBudget::new(10, 10).unwrap();
        budget.enqueue("low", 5, 6, 0).unwrap();
        budget.enqueue("high", 0, 6, 0).unwrap();
        budget.enqueue("mid", 2, 4, 0).unwrap();
        let admission = budget.admit_frame(0);
        let admitted: Vec<&str> = admission.admitted.iter().map(|j| j.id.as_str()).collect();
        assert_eq!(admitted, vec!["high", "mid"]);
        assert_eq!(admission.spent_cost, 10);
        assert_eq!(budget.pending_count(), 1);
        // Aging: after 100 frames the low job's effective priority
        // dropped by 10, so it beats a fresh priority-0 job.
        budget.enqueue("fresh", 0, 6, 100).unwrap();
        let admission = budget.admit_frame(100);
        assert_eq!(admission.admitted[0].id, "low");
        // Oversized single job still admitted alone.
        let mut budget = FrameJobBudget::new(5, 10).unwrap();
        budget.enqueue("huge", 0, 500, 0).unwrap();
        budget.enqueue("small", 1, 1, 0).unwrap();
        let admission = budget.admit_frame(0);
        assert_eq!(admission.admitted.len(), 1);
        assert_eq!(admission.admitted[0].id, "huge");
        assert!(budget.cancel("small"));
        assert!(!budget.cancel("small"));
    }
}
