//! Shared equivalence vectors (native/equivalence/render.json).

use ma3d_codecs::json::Json;
use ma3d_physics::{Aabb, Vec3};
use ma3d_render_core::{DrawItem, DrawListBuilder, Frustum, LodSettings, Mat4, RenderQueue};

fn load() -> Json {
    let path = format!(
        "{}/../../equivalence/render.json",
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
fn draw_list_order_matches_contract() {
    let doc = load();
    let camera = doc.get("camera").unwrap();
    let view = Mat4::look_at(
        vec3(camera.get("eye").unwrap()),
        vec3(camera.get("target").unwrap()),
        Vec3::UP,
    );
    let proj = Mat4::perspective_vulkan(
        (camera.get("fovYDegrees").unwrap().as_f64().unwrap() as f32).to_radians(),
        camera.get("aspect").unwrap().as_f64().unwrap() as f32,
        camera.get("near").unwrap().as_f64().unwrap() as f32,
        camera.get("far").unwrap().as_f64().unwrap() as f32,
    );
    let frustum = Frustum::from_view_projection(&proj.mul(&view), true);
    let items: Vec<DrawItem> = doc
        .get("items")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|item| DrawItem {
            entity: item.get("entity").unwrap().as_i64().unwrap() as i32,
            mesh_id: item.get("meshId").unwrap().as_i64().unwrap() as i32,
            material_id: item.get("materialId").unwrap().as_i64().unwrap() as i32,
            queue: match item.get("queue").unwrap().as_str().unwrap() {
                "transparent" => RenderQueue::Transparent,
                _ => RenderQueue::Opaque,
            },
            bounds: Aabb::from_center_half_extents(
                vec3(item.get("center").unwrap()),
                vec3(item.get("halfExtents").unwrap()),
            )
            .unwrap(),
            distance_squared: 0.0,
            lod: 0,
            instance_group: 0,
        })
        .collect();
    let (drawn, stats) =
        DrawListBuilder::default().build(&items, &frustum, vec3(camera.get("eye").unwrap()));
    let expected = doc.get("expected").unwrap();
    let order: Vec<i64> = drawn.iter().map(|i| i64::from(i.entity)).collect();
    let expected_order: Vec<i64> = expected
        .get("drawOrder")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_i64().unwrap())
        .collect();
    assert_eq!(order, expected_order);
    assert_eq!(
        stats.submitted as i64,
        expected.get("submitted").unwrap().as_i64().unwrap()
    );
    assert_eq!(
        stats.frustum_culled as i64,
        expected.get("frustumCulled").unwrap().as_i64().unwrap()
    );
    assert_eq!(
        stats.drawn as i64,
        expected.get("drawn").unwrap().as_i64().unwrap()
    );
}

#[test]
fn lod_cases_match() {
    let doc = load();
    let spec = doc.get("lod").unwrap();
    let ratios = spec.get("ratios").unwrap().as_array().unwrap();
    let lod = LodSettings {
        ratios: [
            ratios[0].as_f64().unwrap() as f32,
            ratios[1].as_f64().unwrap() as f32,
            ratios[2].as_f64().unwrap() as f32,
        ],
        cull_ratio: spec.get("cullRatio").unwrap().as_f64().unwrap() as f32,
    };
    for case in spec.get("cases").unwrap().as_array().unwrap() {
        let actual = lod.select(
            case.get("distance").unwrap().as_f64().unwrap() as f32,
            case.get("radius").unwrap().as_f64().unwrap() as f32,
        );
        let expected = case.get("expected").unwrap().as_i64().map(|v| v as u8);
        assert_eq!(actual, expected);
    }
}
