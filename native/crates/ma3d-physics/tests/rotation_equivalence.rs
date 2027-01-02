//! Rotation/OBB equivalence vectors (native/equivalence/rotation.json).
//!
//! Rotation has no Kotlin counterpart yet, so the expected values
//! come from an independent Python implementation of the
//! documented math (Hamilton quaternions, 15-axis SAT, solid-body
//! inertia) in `generate_vectors.py` — not from running this
//! crate. Comparison is tolerance-based: the reference is f64,
//! the implementation f32.

use ma3d_codecs::json::Json;
use ma3d_physics::{sat_obb_obb, Inertia, Obb, Quat, Vec3};

fn load() -> Json {
    let path = format!(
        "{}/../../equivalence/rotation.json",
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

fn quat(value: &Json) -> Quat {
    let items = value.as_array().unwrap();
    Quat::new(
        items[0].as_f64().unwrap() as f32,
        items[1].as_f64().unwrap() as f32,
        items[2].as_f64().unwrap() as f32,
        items[3].as_f64().unwrap() as f32,
    )
}

fn assert_vec_close(actual: Vec3, expected: Vec3, what: &str) {
    let delta = (actual - expected).length();
    assert!(
        delta < 1e-5,
        "{what}: actual {actual:?} expected {expected:?} delta {delta}"
    );
}

fn assert_quat_close(actual: Quat, expected: Quat, what: &str) {
    // q and -q are the same rotation; compare rotated basis.
    for axis in [Vec3::UNIT_X, Vec3::UNIT_Y, Vec3::UNIT_Z] {
        assert_vec_close(actual.rotate(axis), expected.rotate(axis), what);
    }
}

#[test]
fn axis_angle_vectors_match() {
    let doc = load();
    for case in doc.get("axisAngle").unwrap().as_array().unwrap() {
        let axis = vec3(case.get("axis").unwrap());
        let angle = case.get("angle").unwrap().as_f64().unwrap() as f32;
        let vector = vec3(case.get("vector").unwrap());
        let q = Quat::from_axis_angle(axis, angle);
        assert_quat_close(q, quat(case.get("quat").unwrap()), "axis-angle quat");
        assert_vec_close(
            q.rotate(vector),
            vec3(case.get("rotated").unwrap()),
            "axis-angle rotated",
        );
    }
}

#[test]
fn euler_vectors_match() {
    let doc = load();
    for case in doc.get("eulerYxz").unwrap().as_array().unwrap() {
        let q = Quat::from_euler_yxz(
            case.get("yaw").unwrap().as_f64().unwrap() as f32,
            case.get("pitch").unwrap().as_f64().unwrap() as f32,
            case.get("roll").unwrap().as_f64().unwrap() as f32,
        );
        assert_quat_close(q, quat(case.get("quat").unwrap()), "euler quat");
        assert_vec_close(
            q.rotate(Vec3::UNIT_X),
            vec3(case.get("rotatedX").unwrap()),
            "euler rotatedX",
        );
        assert_vec_close(
            q.rotate(Vec3::UNIT_Y),
            vec3(case.get("rotatedY").unwrap()),
            "euler rotatedY",
        );
    }
}

#[test]
fn slerp_vectors_match() {
    let doc = load();
    for case in doc.get("slerp").unwrap().as_array().unwrap() {
        let a = quat(case.get("a").unwrap());
        let b = quat(case.get("b").unwrap());
        let t = case.get("t").unwrap().as_f64().unwrap() as f32;
        let q = a.slerp(b, t);
        assert_quat_close(q, quat(case.get("quat").unwrap()), "slerp quat");
        assert_vec_close(
            q.rotate(Vec3::UNIT_X),
            vec3(case.get("rotatedX").unwrap()),
            "slerp rotatedX",
        );
    }
}

#[test]
fn inertia_vectors_match() {
    let doc = load();
    for case in doc.get("inertia").unwrap().as_array().unwrap() {
        let kind = case.get("kind").unwrap().as_str().unwrap();
        let mass = case.get("mass").unwrap().as_f64().unwrap() as f32;
        let inertia = match kind {
            "box" => Inertia::solid_box(mass, vec3(case.get("halfExtents").unwrap())).unwrap(),
            "sphere" => {
                Inertia::solid_sphere(mass, case.get("radius").unwrap().as_f64().unwrap() as f32)
                    .unwrap()
            }
            "cylinderY" => Inertia::solid_cylinder_y(
                mass,
                case.get("radius").unwrap().as_f64().unwrap() as f32,
                case.get("height").unwrap().as_f64().unwrap() as f32,
            )
            .unwrap(),
            "capsuleY" => Inertia::capsule_y(
                mass,
                case.get("radius").unwrap().as_f64().unwrap() as f32,
                case.get("height").unwrap().as_f64().unwrap() as f32,
            )
            .unwrap(),
            other => panic!("unknown inertia kind {other}"),
        };
        assert_vec_close(
            inertia.principal,
            vec3(case.get("principal").unwrap()),
            "inertia principal",
        );
    }
}

#[test]
fn sat_obb_vectors_match() {
    let doc = load();
    for case in doc.get("satObb").unwrap().as_array().unwrap() {
        let parse_obb = |value: &Json| {
            Obb::new(
                vec3(value.get("center").unwrap()),
                vec3(value.get("halfExtents").unwrap()),
                quat(value.get("quat").unwrap()),
            )
            .unwrap()
        };
        let a = parse_obb(case.get("a").unwrap());
        let b = parse_obb(case.get("b").unwrap());
        let expected = case.get("expected").unwrap();
        match (sat_obb_obb(&a, &b), matches!(expected, Json::Object(_))) {
            (None, false) => {}
            (Some(hit), true) => {
                let expected_normal = vec3(expected.get("normal").unwrap());
                let expected_depth = expected.get("depth").unwrap().as_f64().unwrap() as f32;
                assert_vec_close(hit.normal, expected_normal, "sat normal");
                assert!(
                    (hit.depth - expected_depth).abs() < 1e-5,
                    "sat depth {} vs {expected_depth}",
                    hit.depth
                );
            }
            (actual, _) => panic!(
                "sat mismatch: actual {actual:?}, expected {}",
                if matches!(expected, Json::Object(_)) {
                    "hit"
                } else {
                    "separated"
                }
            ),
        }
    }
}
