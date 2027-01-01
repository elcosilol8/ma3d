//! Shared Kotlin<->Rust equivalence vectors (native/equivalence/jobs.json).

use ma3d_codecs::json::Json;
use ma3d_jobs::{
    DeterministicJobScheduler, FrameJobBudget, PartitionStrategy, RetryPolicy, TaskSpec,
    WorkPartitioner,
};

fn load() -> Json {
    let path = format!("{}/../../equivalence/jobs.json", env!("CARGO_MANIFEST_DIR"));
    Json::parse(&std::fs::read_to_string(path).unwrap()).unwrap()
}

#[test]
fn schedule_plans_match_kotlin() {
    let doc = load();
    let tasks: Vec<TaskSpec> = doc
        .get("tasks")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|task| TaskSpec {
            id: task.get("id").unwrap().as_str().unwrap().to_string(),
            dependencies: task
                .get("dependencies")
                .unwrap()
                .as_array()
                .unwrap()
                .iter()
                .map(|d| d.as_str().unwrap().to_string())
                .collect(),
            priority: task.get("priority").unwrap().as_i64().unwrap() as i32,
            estimated_cost: task.get("estimatedCost").unwrap().as_i64().unwrap() as i32,
        })
        .collect();
    for plan_spec in doc.get("plans").unwrap().as_array().unwrap() {
        let lanes = plan_spec.get("laneCount").unwrap().as_i64().unwrap() as i32;
        let scheduler = DeterministicJobScheduler::new(lanes).unwrap();
        let plan = scheduler.plan(&tasks).unwrap();
        assert_eq!(
            plan.makespan_cost(),
            plan_spec.get("makespan").unwrap().as_i64().unwrap()
        );
        assert_eq!(
            scheduler.critical_path_cost(&tasks).unwrap(),
            plan_spec.get("criticalPathCost").unwrap().as_i64().unwrap()
        );
        for expected in plan_spec.get("scheduled").unwrap().as_array().unwrap() {
            let id = expected.get("id").unwrap().as_str().unwrap();
            let actual = plan.task(id).unwrap();
            assert_eq!(
                i64::from(actual.wave),
                expected.get("wave").unwrap().as_i64().unwrap(),
                "{id} wave, lanes {lanes}"
            );
            assert_eq!(
                i64::from(actual.lane),
                expected.get("lane").unwrap().as_i64().unwrap(),
                "{id} lane, lanes {lanes}"
            );
            assert_eq!(
                actual.start_cost,
                expected.get("startCost").unwrap().as_i64().unwrap(),
                "{id} start, lanes {lanes}"
            );
        }
    }
}

#[test]
fn partitions_retry_and_frame_budget_match() {
    let doc = load();
    for case in doc.get("partitions").unwrap().as_array().unwrap() {
        let strategy = match case.get("strategy").unwrap().as_str().unwrap() {
            "static" => PartitionStrategy::Static,
            "guided" => PartitionStrategy::Guided,
            _ => PartitionStrategy::Fixed,
        };
        let ranges = WorkPartitioner::partition(
            case.get("itemCount").unwrap().as_i64().unwrap() as i32,
            case.get("laneCount").unwrap().as_i64().unwrap() as i32,
            strategy,
            case.get("fixedChunkSize").unwrap().as_i64().unwrap() as i32,
        )
        .unwrap();
        let actual: Vec<(i64, i64)> = ranges
            .iter()
            .map(|r| (i64::from(r.start), i64::from(r.end_exclusive)))
            .collect();
        let expected: Vec<(i64, i64)> = case
            .get("expected")
            .unwrap()
            .as_array()
            .unwrap()
            .iter()
            .map(|pair| {
                let pair = pair.as_array().unwrap();
                (pair[0].as_i64().unwrap(), pair[1].as_i64().unwrap())
            })
            .collect();
        assert_eq!(actual, expected);
    }

    let retry = doc.get("retry").unwrap();
    let policy = RetryPolicy::new(
        retry.get("maxAttempts").unwrap().as_i64().unwrap() as i32,
        retry.get("initialBackoffTicks").unwrap().as_i64().unwrap(),
        retry.get("backoffMultiplier").unwrap().as_i64().unwrap(),
        retry.get("maxBackoffTicks").unwrap().as_i64().unwrap(),
    )
    .unwrap();
    let backoff: Vec<i64> = (1..=policy.max_attempts)
        .map(|attempt| policy.backoff_ticks(attempt))
        .collect();
    let expected: Vec<i64> = retry
        .get("expectedBackoff")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_i64().unwrap())
        .collect();
    assert_eq!(backoff, expected);

    let budget_spec = doc.get("frameBudget").unwrap();
    let mut budget = FrameJobBudget::new(
        budget_spec
            .get("budgetCostPerFrame")
            .unwrap()
            .as_i64()
            .unwrap() as i32,
        budget_spec
            .get("agingFramesPerPriorityStep")
            .unwrap()
            .as_i64()
            .unwrap() as i32,
    )
    .unwrap();
    for job in budget_spec.get("enqueue").unwrap().as_array().unwrap() {
        budget
            .enqueue(
                job.get("id").unwrap().as_str().unwrap(),
                job.get("priority").unwrap().as_i64().unwrap() as i32,
                job.get("estimatedCost").unwrap().as_i64().unwrap() as i32,
                job.get("frame").unwrap().as_i64().unwrap(),
            )
            .unwrap();
    }
    let admission = budget.admit_frame(0);
    let admitted: Vec<&str> = admission.admitted.iter().map(|j| j.id.as_str()).collect();
    assert_eq!(admitted, vec!["high", "mid"]);
    assert_eq!(admission.spent_cost, 10);
}
