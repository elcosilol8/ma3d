//! Shared Kotlin<->Rust equivalence vectors (native/equivalence/physics.json).

use ma3d_codecs::json::Json;
use ma3d_physics::world::BodyParams;
use ma3d_physics::{
    Aabb, Broadphase, BroadphaseEntry, BruteForceBroadphase, PhysicsWorld, Plane, SweepAndPrune,
    UniformGrid, Vec3,
};

fn load() -> Json {
    let path = format!(
        "{}/../../equivalence/physics.json",
        env!("CARGO_MANIFEST_DIR")
    );
    Json::parse(&std::fs::read_to_string(path).unwrap()).unwrap()
}

fn vec3(value: &Json) -> Vec3 {
    let items = value.as_array().unwrap();
    Vec3::new(
        items[0].as_f64().unwrap() as f32,
        items[1].as_f64().unwrap() as f32,
        items[2].as_f64().unwrap() as f32,
    )
}

#[test]
fn broadphase_vectors_match() {
    let doc = load();
    let broadphase = doc.get("broadphase").unwrap();
    let entries: Vec<BroadphaseEntry> = broadphase
        .get("entries")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|entry| {
            BroadphaseEntry::new(
                entry.get("id").unwrap().as_i64().unwrap() as i32,
                Aabb::new(
                    vec3(entry.get("min").unwrap()),
                    vec3(entry.get("max").unwrap()),
                )
                .unwrap(),
            )
            .unwrap()
        })
        .collect();
    let expected: Vec<(i32, i32)> = broadphase
        .get("expectedPairs")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|pair| {
            let pair = pair.as_array().unwrap();
            (
                pair[0].as_i64().unwrap() as i32,
                pair[1].as_i64().unwrap() as i32,
            )
        })
        .collect();
    for pairs in [
        BruteForceBroadphase.pairs(&entries).unwrap(),
        SweepAndPrune::default().pairs(&entries).unwrap(),
        UniformGrid::new(1.0).unwrap().pairs(&entries).unwrap(),
    ] {
        let actual: Vec<(i32, i32)> = pairs.iter().map(|p| (p.first, p.second)).collect();
        assert_eq!(actual, expected);
    }
    let query = broadphase.get("query").unwrap();
    let query_aabb = Aabb::new(
        vec3(query.get("min").unwrap()),
        vec3(query.get("max").unwrap()),
    )
    .unwrap();
    let expected_ids: Vec<i32> = query
        .get("expectedIds")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_i64().unwrap() as i32)
        .collect();
    assert_eq!(
        BruteForceBroadphase
            .query(&entries, &query_aabb, -1)
            .unwrap(),
        expected_ids
    );
}

#[test]
fn world_step_state_is_bit_exact() {
    let doc = load();
    let spec = doc.get("world").unwrap();
    let mut world = PhysicsWorld::new(
        vec3(spec.get("gravity").unwrap()),
        spec.get("fixedTimeStep").unwrap().as_f64().unwrap() as f32,
    )
    .unwrap();
    world
        .add_static_plane(Plane::ground(0.0), 1.0, 1.0)
        .unwrap();
    for sphere in spec.get("spheres").unwrap().as_array().unwrap() {
        let params = BodyParams {
            mass: sphere.get("mass").unwrap().as_f64().unwrap() as f32,
            velocity: vec3(sphere.get("velocity").unwrap()),
            restitution: sphere.get("restitution").unwrap().as_f64().unwrap() as f32,
            friction: sphere.get("friction").unwrap().as_f64().unwrap() as f32,
            ..BodyParams::default()
        };
        world
            .add_sphere(
                vec3(sphere.get("position").unwrap()),
                sphere.get("radius").unwrap().as_f64().unwrap() as f32,
                params,
            )
            .unwrap();
    }
    let steps = spec.get("steps").unwrap().as_i64().unwrap();
    for _ in 0..steps {
        world.step();
    }
    let expected = spec.get("expected").unwrap();
    assert_eq!(
        world.step_count(),
        expected.get("stepCount").unwrap().as_i64().unwrap()
    );
    for body in expected.get("bodies").unwrap().as_array().unwrap() {
        let id = body.get("id").unwrap().as_i64().unwrap() as i32;
        let actual = world.body(id).unwrap();
        let position_bits: Vec<i64> = body
            .get("positionBits")
            .unwrap()
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_i64().unwrap())
            .collect();
        assert_eq!(
            vec![
                i64::from(actual.position.x.to_bits() as i32),
                i64::from(actual.position.y.to_bits() as i32),
                i64::from(actual.position.z.to_bits() as i32),
            ],
            position_bits,
            "body {id} position bits"
        );
        let velocity_bits: Vec<i64> = body
            .get("velocityBits")
            .unwrap()
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_i64().unwrap())
            .collect();
        assert_eq!(
            vec![
                i64::from(actual.velocity.x.to_bits() as i32),
                i64::from(actual.velocity.y.to_bits() as i32),
                i64::from(actual.velocity.z.to_bits() as i32),
            ],
            velocity_bits,
            "body {id} velocity bits"
        );
    }
    assert_eq!(
        world.state_hash().to_string(),
        expected.get("stateHashUnsigned").unwrap().as_str().unwrap()
    );
}
