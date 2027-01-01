//! Shared Kotlin<->Rust equivalence scenario (native/equivalence/ecs.json).

use ma3d_codecs::json::Json;
use ma3d_core_ecs::{ComponentId, Entity, World};

fn load() -> Json {
    let path = format!("{}/../../equivalence/ecs.json", env!("CARGO_MANIFEST_DIR"));
    Json::parse(&std::fs::read_to_string(path).unwrap()).unwrap()
}

fn pos(x: f32, y: f32, z: f32) -> [u8; 12] {
    let mut bytes = [0u8; 12];
    bytes[0..4].copy_from_slice(&x.to_le_bytes());
    bytes[4..8].copy_from_slice(&y.to_le_bytes());
    bytes[8..12].copy_from_slice(&z.to_le_bytes());
    bytes
}

#[test]
fn ecs_scenario_matches_kotlin_archetype_world() {
    let doc = load();
    let expected = doc
        .get("scenario")
        .unwrap()
        .get("expected")
        .unwrap()
        .clone();
    let mut world = World::new();
    let mut ids = Vec::new();
    for component in doc.get("components").unwrap().as_array().unwrap() {
        let id = world
            .register_component(
                component.get("name").unwrap().as_str().unwrap(),
                component.get("size").unwrap().as_u64().unwrap() as usize,
            )
            .unwrap();
        ids.push(id);
    }
    let (health, position, velocity) = (ids[0], ids[1], ids[2]);

    for i in 0..3 {
        let entity = world
            .create_entity(&[
                (position, &pos((i + 1) as f32, 0.0, 0.0)),
                (health, &(((i + 1) * 10) as i32).to_le_bytes()),
            ])
            .unwrap();
        assert_eq!(entity, Entity(i));
    }
    let e3 = world
        .create_entity(&[(position, &pos(4.0, 0.0, 0.0))])
        .unwrap();
    assert_eq!(e3, Entity(3));
    world.advance_tick();
    world.set(e3, velocity, &pos(0.0, 1.0, 0.0)).unwrap();
    assert!(world.destroy_entity(Entity(0)));
    // Failed create burns index 4 (Kotlin parity).
    assert!(world
        .create_entity(&[
            (position, &pos(0.0, 0.0, 0.0)),
            (position, &pos(1.0, 0.0, 0.0))
        ])
        .is_err());
    let e5 = world
        .create_entity(&[(health, &50i32.to_le_bytes())])
        .unwrap();
    assert_eq!(e5, Entity(5));

    let ints = |key: &str| -> Vec<i64> {
        expected
            .get(key)
            .unwrap()
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_i64().unwrap())
            .collect()
    };
    let alive: Vec<i64> = world.entities().iter().map(|e| i64::from(e.0)).collect();
    assert_eq!(alive, ints("aliveEntities"));
    assert_eq!(
        i64::from(world.next_entity_index()),
        expected.get("nextEntityIndex").unwrap().as_i64().unwrap()
    );
    assert_eq!(
        world.entity_count() as i64,
        expected.get("entityCount").unwrap().as_i64().unwrap()
    );
    assert_eq!(
        world.archetype_count() as i64,
        expected.get("archetypeCount").unwrap().as_i64().unwrap()
    );
    let mut order = Vec::new();
    world.for_each(position, |entity, _| order.push(i64::from(entity.0)));
    assert_eq!(order, ints("forEachPositionOrder"));
    assert_eq!(
        world.count(position) as i64,
        expected.get("countPosition").unwrap().as_i64().unwrap()
    );
    assert_eq!(
        world.count(health) as i64,
        expected.get("countHealth").unwrap().as_i64().unwrap()
    );
    for (entity, value) in [(1u32, 20i32), (2, 30), (5, 50)] {
        assert_eq!(world.get_typed::<i32>(Entity(entity), health), Some(value));
    }
    assert_eq!(world.changed_at(Entity(1), position), Some(0));
    assert_eq!(world.changed_at(Entity(2), position), Some(0));
    assert_eq!(world.changed_at(Entity(3), position), Some(1));
    assert_eq!(world.changed_at(Entity(3), velocity), Some(1));
    let changed: Vec<i64> = world
        .changed_since(position, 0)
        .iter()
        .map(|e| i64::from(e.0))
        .collect();
    assert_eq!(changed, ints("changedSincePositionAfter0"));
    let components: Vec<i64> = world
        .components_of(Entity(3))
        .iter()
        .map(|c: &ComponentId| i64::from(c.0))
        .collect();
    assert_eq!(components, ints("componentsOf3"));
}
