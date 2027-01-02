//! Archetype ECS storage: the hot iteration core of Ma3d, migrated
//! from Kotlin `dev.ma3d.ecs.ArchetypeWorld` per ADR-0044.
//!
//! Entities sharing the same component-type set live in one archetype
//! with one contiguous byte column per type (structure-of-arrays), so
//! system iteration walks dense memory with no per-entity allocation,
//! no boxing and no GC pressure — the reason this system moves to Rust
//! first. Component values are fixed-size plain-old-data rows; the
//! Kotlin side registers each component type once (name + byte size)
//! and the typed [`Pod`] helpers recover `Copy` values from columns.
//!
//! Observable semantics mirror the Kotlin original exactly, because
//! replays and rollback depend on them:
//!
//! - entity indices are assigned monotonically and never reused;
//! - archetypes are visited in creation order, rows in insertion
//!   order, except that removal swap-removes the last row into the
//!   hole (so row order after destroys matches Kotlin bit for bit);
//! - `set`/`remove` move the entity to its new archetype and stamp
//!   *every* component row with the current tick, as Kotlin's
//!   re-insert does;
//! - change ticks record the world tick of the last write per row;
//! - a failed `create_entity` (duplicate component type) still burns
//!   the allocated entity index, exactly like Kotlin's
//!   `Entity(nextIndex++)` before validation.
//!
//! One deliberate representation difference: Kotlin sorts an
//! archetype's types by qualified class name; Rust sorts by
//! [`ComponentId`]. Registering component types in qualified-name
//! order (which the Kotlin binding does) makes the two orders
//! identical. The shared vectors in `native/equivalence/ecs.json`
//! pin this contract.

pub mod events;
pub mod hierarchy;
pub mod query_cache;

pub use events::{ByteEventBus, EventChannel, EventReader, SequencedEvent};
pub use hierarchy::{mat4_mul, mat4_transform_point, mat4_translation, Hierarchy, Transform};
pub use query_cache::{CachedQuery, QueryChunk};

use std::collections::BTreeMap;

/// Entity handle: a monotonic index, never reused within a world.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Entity(pub u32);

/// Registered component type id (registration order).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ComponentId(pub u32);

/// Typed failures; structural misuse is data, never a panic.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EcsError {
    /// Component type name registered twice.
    DuplicateComponentType(String),
    /// Component id was never registered.
    UnknownComponent(ComponentId),
    /// Component byte size does not match the registered size.
    SizeMismatch {
        component: ComponentId,
        expected: usize,
        actual: usize,
    },
    /// Same component type twice in one entity creation.
    DuplicateComponent(ComponentId),
    /// Operation on an entity that is not alive.
    DeadEntity(Entity),
    /// Snapshot bytes are corrupt or from an unsupported version.
    BadSnapshot(&'static str),
}

impl std::fmt::Display for EcsError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::DuplicateComponentType(name) => {
                write!(f, "component type already registered: {name}")
            }
            Self::UnknownComponent(id) => write!(f, "unknown component id {}", id.0),
            Self::SizeMismatch {
                component,
                expected,
                actual,
            } => write!(
                f,
                "component {} expects {expected} bytes, got {actual}",
                component.0
            ),
            Self::DuplicateComponent(id) => {
                write!(f, "duplicate component type {} for entity", id.0)
            }
            Self::DeadEntity(entity) => write!(f, "entity {} is not alive", entity.0),
            Self::BadSnapshot(why) => write!(f, "bad ECS snapshot: {why}"),
        }
    }
}

impl std::error::Error for EcsError {}

/// Result alias for ECS operations.
pub type EcsResult<T> = Result<T, EcsError>;

/// Plain-old-data component value that can live in a byte column.
///
/// # Safety
/// Implementors must be `Copy`, have no padding-dependent meaning, no
/// references, and every bit pattern of `size_of::<Self>()` bytes must
/// be a valid value (true for integers, floats and arrays/structs of
/// them with `#[repr(C)]`). The derive-free manual impls for primitive
/// types below are the intended use; game components register their
/// byte size from Kotlin and cross as bytes.
pub unsafe trait Pod: Copy {
    /// Byte size registered for this component type.
    const SIZE: usize = std::mem::size_of::<Self>();

    fn write_to(&self, out: &mut [u8]) {
        debug_assert_eq!(out.len(), Self::SIZE);
        // SAFETY: Pod guarantees the value is plain bytes; out has
        // exactly SIZE bytes (checked by callers against registration).
        unsafe {
            std::ptr::copy_nonoverlapping(
                std::ptr::from_ref(self).cast::<u8>(),
                out.as_mut_ptr(),
                Self::SIZE,
            );
        }
    }

    fn read_from(bytes: &[u8]) -> Self {
        debug_assert_eq!(bytes.len(), Self::SIZE);
        // SAFETY: Pod guarantees any bit pattern is valid; read_unaligned
        // because byte columns are only byte-aligned.
        unsafe { std::ptr::read_unaligned(bytes.as_ptr().cast::<Self>()) }
    }
}

macro_rules! impl_pod {
    ($($t:ty),* $(,)?) => {
        $(unsafe impl Pod for $t {})*
    };
}
impl_pod!(u8, i8, u16, i16, u32, i32, u64, i64, f32, f64, bool, [f32; 2], [f32; 3], [f32; 4]);

#[derive(Debug, Clone)]
struct ComponentInfo {
    name: String,
    size: usize,
}

#[derive(Debug, Clone)]
struct Column {
    data: Vec<u8>,
    changed_at: Vec<u64>,
}

#[derive(Debug, Clone)]
struct Archetype {
    types: Vec<ComponentId>,
    entities: Vec<Entity>,
    columns: Vec<Column>,
}

impl Archetype {
    fn new(types: Vec<ComponentId>, sizes: &[usize]) -> Self {
        let columns = types
            .iter()
            .map(|_| Column {
                data: Vec::new(),
                changed_at: Vec::new(),
            })
            .collect();
        let _ = sizes;
        Self {
            types,
            entities: Vec::new(),
            columns,
        }
    }

    fn column_index(&self, component: ComponentId) -> Option<usize> {
        self.types.iter().position(|&t| t == component)
    }
}

/// Query filter over archetypes: all of `all`, at least one of `any`
/// (when non-empty), none of `none`. Matches the Kotlin query DSL's
/// archetype-matching rule.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Query {
    pub all: Vec<ComponentId>,
    pub any: Vec<ComponentId>,
    pub none: Vec<ComponentId>,
}

impl Query {
    #[must_use]
    pub fn all(components: &[ComponentId]) -> Self {
        Self {
            all: components.to_vec(),
            any: Vec::new(),
            none: Vec::new(),
        }
    }

    #[must_use]
    pub fn matches(&self, types: &[ComponentId]) -> bool {
        self.all.iter().all(|c| types.contains(c))
            && (self.any.is_empty() || self.any.iter().any(|c| types.contains(c)))
            && self.none.iter().all(|c| !types.contains(c))
    }
}

/// The archetype world. Single-threaded by design: systems iterate
/// columns while the job scheduler (ma3d-jobs) parallelises *across*
/// disjoint queries, never inside one column walk.
#[derive(Debug, Clone)]
pub struct World {
    registry: Vec<ComponentInfo>,
    by_name: BTreeMap<String, ComponentId>,
    archetypes: Vec<Archetype>,
    /// entity index -> (archetype index, row); `None` when dead or
    /// never created. Grows monotonically with entity indices.
    location: Vec<Option<(usize, usize)>>,
    next_index: u32,
    tick: u64,
}

impl Default for World {
    fn default() -> Self {
        Self::new()
    }
}

impl World {
    #[must_use]
    pub fn new() -> Self {
        Self {
            registry: Vec::new(),
            by_name: BTreeMap::new(),
            archetypes: Vec::new(),
            location: Vec::new(),
            next_index: 0,
            tick: 0,
        }
    }

    /// Registers a component type. Register in qualified-name order to
    /// keep archetype type order identical to the Kotlin world.
    /// Zero-size tag components are allowed.
    pub fn register_component(&mut self, name: &str, size: usize) -> EcsResult<ComponentId> {
        if self.by_name.contains_key(name) {
            return Err(EcsError::DuplicateComponentType(name.to_string()));
        }
        let id = ComponentId(self.registry.len() as u32);
        self.registry.push(ComponentInfo {
            name: name.to_string(),
            size,
        });
        self.by_name.insert(name.to_string(), id);
        Ok(id)
    }

    #[must_use]
    pub fn component_id(&self, name: &str) -> Option<ComponentId> {
        self.by_name.get(name).copied()
    }

    #[must_use]
    pub fn component_name(&self, id: ComponentId) -> Option<&str> {
        self.registry
            .get(id.0 as usize)
            .map(|info| info.name.as_str())
    }

    #[must_use]
    pub fn component_size(&self, id: ComponentId) -> Option<usize> {
        self.registry.get(id.0 as usize).map(|info| info.size)
    }

    #[must_use]
    pub fn registered_components(&self) -> usize {
        self.registry.len()
    }

    #[must_use]
    pub fn tick(&self) -> u64 {
        self.tick
    }

    pub fn advance_tick(&mut self) {
        self.tick += 1;
    }

    #[must_use]
    pub fn entity_count(&self) -> usize {
        self.location.iter().filter(|slot| slot.is_some()).count()
    }

    /// Non-empty archetypes, as Kotlin `archetypeCount`.
    #[must_use]
    pub fn archetype_count(&self) -> usize {
        self.archetypes
            .iter()
            .filter(|a| !a.entities.is_empty())
            .count()
    }

    /// Creates an entity from `(component, bytes)` pairs. On error the
    /// allocated index is burned (Kotlin parity, see module docs).
    pub fn create_entity(&mut self, components: &[(ComponentId, &[u8])]) -> EcsResult<Entity> {
        let entity = Entity(self.next_index);
        self.next_index += 1;
        if self.location.len() <= entity.0 as usize {
            self.location.resize(entity.0 as usize + 1, None);
        }
        self.insert(entity, components)?;
        Ok(entity)
    }

    /// Destroys an entity; `false` when it was not alive.
    pub fn destroy_entity(&mut self, entity: Entity) -> bool {
        let Some(slot) = self.location.get_mut(entity.0 as usize) else {
            return false;
        };
        let Some((archetype, row)) = slot.take() else {
            return false;
        };
        self.remove_row(archetype, row);
        true
    }

    #[must_use]
    pub fn is_alive(&self, entity: Entity) -> bool {
        self.location
            .get(entity.0 as usize)
            .is_some_and(Option::is_some)
    }

    /// Component bytes for `entity`, or `None` when dead/absent.
    #[must_use]
    pub fn get(&self, entity: Entity, component: ComponentId) -> Option<&[u8]> {
        let (archetype, row) = self.location.get(entity.0 as usize).copied()??;
        let archetype = &self.archetypes[archetype];
        let column = archetype.column_index(component)?;
        let size = self.component_size(component)?;
        let data = &archetype.columns[column].data;
        Some(&data[row * size..(row + 1) * size])
    }

    /// Typed component read.
    #[must_use]
    pub fn get_typed<T: Pod>(&self, entity: Entity, component: ComponentId) -> Option<T> {
        let bytes = self.get(entity, component)?;
        if bytes.len() != T::SIZE {
            return None;
        }
        Some(T::read_from(bytes))
    }

    #[must_use]
    pub fn has(&self, entity: Entity, component: ComponentId) -> bool {
        let Some(Some((archetype, _))) = self.location.get(entity.0 as usize) else {
            return false;
        };
        self.archetypes[*archetype].types.contains(&component)
    }

    /// Component types of an entity in archetype order (empty if dead).
    #[must_use]
    pub fn components_of(&self, entity: Entity) -> Vec<ComponentId> {
        let Some(Some((archetype, _))) = self.location.get(entity.0 as usize) else {
            return Vec::new();
        };
        self.archetypes[*archetype].types.clone()
    }

    /// Replaces or adds a component, moving the entity between
    /// archetypes. Every component row is re-stamped with the current
    /// tick (Kotlin re-insert parity).
    pub fn set(&mut self, entity: Entity, component: ComponentId, bytes: &[u8]) -> EcsResult<()> {
        let current = self.owned_components(entity)?;
        let mut next: Vec<(ComponentId, Vec<u8>)> = current
            .into_iter()
            .filter(|(id, _)| *id != component)
            .collect();
        next.push((component, bytes.to_vec()));
        let (archetype, row) = self.location_of(entity)?;
        self.remove_row(archetype, row);
        let refs: Vec<(ComponentId, &[u8])> = next
            .iter()
            .map(|(id, data)| (*id, data.as_slice()))
            .collect();
        self.insert(entity, &refs)
    }

    /// Removes a component; `false` when the entity does not have it.
    pub fn remove(&mut self, entity: Entity, component: ComponentId) -> EcsResult<bool> {
        let current = self.owned_components(entity)?;
        if !current.iter().any(|(id, _)| *id == component) {
            return Ok(false);
        }
        let next: Vec<(ComponentId, Vec<u8>)> = current
            .into_iter()
            .filter(|(id, _)| *id != component)
            .collect();
        let (archetype, row) = self.location_of(entity)?;
        self.remove_row(archetype, row);
        let refs: Vec<(ComponentId, &[u8])> = next
            .iter()
            .map(|(id, data)| (*id, data.as_slice()))
            .collect();
        self.insert(entity, &refs)?;
        Ok(true)
    }

    /// Writes a component in place without moving archetypes, stamping
    /// only that row. This is the hot-path write systems use after
    /// iteration; structural changes go through [`Self::set`].
    /// Returns `false` when the entity lacks the component.
    pub fn write_in_place(
        &mut self,
        entity: Entity,
        component: ComponentId,
        bytes: &[u8],
    ) -> EcsResult<bool> {
        let size = self
            .component_size(component)
            .ok_or(EcsError::UnknownComponent(component))?;
        if bytes.len() != size {
            return Err(EcsError::SizeMismatch {
                component,
                expected: size,
                actual: bytes.len(),
            });
        }
        let Some(Some((archetype, row))) = self.location.get(entity.0 as usize).copied() else {
            return Ok(false);
        };
        let archetype = &mut self.archetypes[archetype];
        let Some(column) = archetype.column_index(component) else {
            return Ok(false);
        };
        archetype.columns[column].data[row * size..(row + 1) * size].copy_from_slice(bytes);
        archetype.columns[column].changed_at[row] = self.tick;
        Ok(true)
    }

    /// Tick at which `component` on `entity` was last written.
    /// Kotlin returns -1 for absent; Rust returns `None`.
    #[must_use]
    pub fn changed_at(&self, entity: Entity, component: ComponentId) -> Option<u64> {
        let (archetype, row) = self.location.get(entity.0 as usize).copied()??;
        let archetype = &self.archetypes[archetype];
        let column = archetype.column_index(component)?;
        Some(archetype.columns[column].changed_at[row])
    }

    /// Entities with `component` changed after `since_tick`, ascending
    /// by entity index (Kotlin `changedSince`).
    #[must_use]
    pub fn changed_since(&self, component: ComponentId, since_tick: u64) -> Vec<Entity> {
        let mut out = Vec::new();
        for archetype in &self.archetypes {
            let Some(column) = archetype.column_index(component) else {
                continue;
            };
            let ticks = &archetype.columns[column].changed_at;
            for (row, &entity) in archetype.entities.iter().enumerate() {
                if ticks[row] > since_tick {
                    out.push(entity);
                }
            }
        }
        out.sort_unstable();
        out
    }

    /// Visits entities having `component`, archetype by archetype,
    /// rows in storage order (Kotlin `forEach`).
    pub fn for_each<F: FnMut(Entity, &[u8])>(&self, component: ComponentId, mut visitor: F) {
        let Some(size) = self.component_size(component) else {
            return;
        };
        for archetype in &self.archetypes {
            let Some(column) = archetype.column_index(component) else {
                continue;
            };
            let data = &archetype.columns[column].data;
            for (row, &entity) in archetype.entities.iter().enumerate() {
                visitor(entity, &data[row * size..(row + 1) * size]);
            }
        }
    }

    /// Typed column walk; rows whose registered size differs from
    /// `T::SIZE` are skipped (registration bug, not data).
    pub fn for_each_typed<T: Pod, F: FnMut(Entity, T)>(
        &self,
        component: ComponentId,
        mut visitor: F,
    ) {
        self.for_each(component, |entity, bytes| {
            if bytes.len() == T::SIZE {
                visitor(entity, T::read_from(bytes));
            }
        });
    }

    /// Mutable typed column walk for systems that integrate in place
    /// (position += velocity * dt). Stamps every visited row with the
    /// current tick. Returns rows visited.
    pub fn for_each_typed_mut<T: Pod, F: FnMut(Entity, &mut T)>(
        &mut self,
        component: ComponentId,
        mut visitor: F,
    ) -> usize {
        let Some(size) = self.component_size(component) else {
            return 0;
        };
        if size != T::SIZE {
            return 0;
        }
        let tick = self.tick;
        let mut visited = 0usize;
        for archetype in &mut self.archetypes {
            let Some(column) = archetype.column_index(component) else {
                continue;
            };
            // Split borrows: entities are read while column data mutates.
            let entities = archetype.entities.clone();
            let column = &mut archetype.columns[column];
            for (row, &entity) in entities.iter().enumerate() {
                let mut value = T::read_from(&column.data[row * size..(row + 1) * size]);
                visitor(entity, &mut value);
                value.write_to(&mut column.data[row * size..(row + 1) * size]);
                column.changed_at[row] = tick;
                visited += 1;
            }
        }
        visited
    }

    /// Entities matching `query`, archetype creation order, rows in
    /// storage order (the deterministic iteration contract).
    #[must_use]
    pub fn query_entities(&self, query: &Query) -> Vec<Entity> {
        let mut out = Vec::new();
        for archetype in &self.archetypes {
            if query.matches(&archetype.types) {
                out.extend_from_slice(&archetype.entities);
            }
        }
        out
    }

    #[must_use]
    pub fn query_count(&self, query: &Query) -> usize {
        self.archetypes
            .iter()
            .filter(|a| query.matches(&a.types))
            .map(|a| a.entities.len())
            .sum()
    }

    /// Number of entities having `component` (Kotlin `count`).
    #[must_use]
    pub fn count(&self, component: ComponentId) -> usize {
        self.archetypes
            .iter()
            .filter(|a| a.types.contains(&component))
            .map(|a| a.entities.len())
            .sum()
    }

    /// All alive entities, ascending by index.
    #[must_use]
    pub fn entities(&self) -> Vec<Entity> {
        let mut out: Vec<Entity> = self
            .location
            .iter()
            .enumerate()
            .filter(|(_, slot)| slot.is_some())
            .map(|(index, _)| Entity(index as u32))
            .collect();
        out.sort_unstable();
        out
    }

    /// Next entity index that will be allocated (snapshot/replay state).
    #[must_use]
    pub fn next_entity_index(&self) -> u32 {
        self.next_index
    }

    /// Total archetypes ever created, including empty ones.
    /// Archetypes are append-only, so this is a monotonic
    /// generation counter for query caches.
    pub(crate) fn archetype_total(&self) -> usize {
        self.archetypes.len()
    }

    pub(crate) fn archetype_types(&self, index: usize) -> Option<&[ComponentId]> {
        self.archetypes.get(index).map(|a| a.types.as_slice())
    }

    pub(crate) fn archetype_entities(&self, index: usize) -> Option<&[Entity]> {
        self.archetypes.get(index).map(|a| a.entities.as_slice())
    }

    /// Column bytes + change ticks for one archetype/component.
    pub(crate) fn archetype_column(
        &self,
        index: usize,
        component: ComponentId,
    ) -> Option<(&[u8], &[u64])> {
        let archetype = self.archetypes.get(index)?;
        let column = archetype.column_index(component)?;
        let column = &archetype.columns[column];
        Some((&column.data, &column.changed_at))
    }

    /// Mutable column bytes + change ticks, with the entity list
    /// cloned out so callers can iterate rows while writing.
    pub(crate) fn archetype_column_mut(
        &mut self,
        index: usize,
        component: ComponentId,
    ) -> Option<(Vec<Entity>, &mut [u8], &mut [u64])> {
        let archetype = self.archetypes.get_mut(index)?;
        let column = archetype.column_index(component)?;
        let entities = archetype.entities.clone();
        let column = &mut archetype.columns[column];
        Some((entities, &mut column.data, &mut column.changed_at))
    }

    /// Deterministic binary snapshot of registry + archetypes + ticks.
    /// Format `M3DW` v1, all integers little-endian; see
    /// `native/equivalence/ecs.json` for the pinned layout.
    #[must_use]
    pub fn snapshot(&self) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(b"M3DW");
        out.push(1);
        out.extend_from_slice(&self.tick.to_le_bytes());
        out.extend_from_slice(&self.next_index.to_le_bytes());
        out.extend_from_slice(&(self.registry.len() as u32).to_le_bytes());
        for info in &self.registry {
            out.extend_from_slice(&(info.name.len() as u32).to_le_bytes());
            out.extend_from_slice(info.name.as_bytes());
            out.extend_from_slice(&(info.size as u32).to_le_bytes());
        }
        out.extend_from_slice(&(self.archetypes.len() as u32).to_le_bytes());
        for archetype in &self.archetypes {
            out.extend_from_slice(&(archetype.types.len() as u32).to_le_bytes());
            for id in &archetype.types {
                out.extend_from_slice(&id.0.to_le_bytes());
            }
            out.extend_from_slice(&(archetype.entities.len() as u32).to_le_bytes());
            for entity in &archetype.entities {
                out.extend_from_slice(&entity.0.to_le_bytes());
            }
            for column in &archetype.columns {
                out.extend_from_slice(&(column.data.len() as u32).to_le_bytes());
                out.extend_from_slice(&column.data);
                for tick in &column.changed_at {
                    out.extend_from_slice(&tick.to_le_bytes());
                }
            }
        }
        out
    }

    /// Restores a world from [`Self::snapshot`] bytes, validating every
    /// length before trusting it.
    pub fn from_snapshot(bytes: &[u8]) -> EcsResult<World> {
        let mut reader = SnapshotReader { bytes, pos: 0 };
        if reader.take(4)? != b"M3DW" {
            return Err(EcsError::BadSnapshot("bad magic"));
        }
        if reader.u8()? != 1 {
            return Err(EcsError::BadSnapshot("unsupported version"));
        }
        let tick = reader.u64()?;
        let next_index = reader.u32()?;
        let registry_len = reader.u32()? as usize;
        let mut world = World::new();
        world.tick = tick;
        world.next_index = next_index;
        for _ in 0..registry_len {
            let name_len = reader.u32()? as usize;
            let name = std::str::from_utf8(reader.take(name_len)?)
                .map_err(|_| EcsError::BadSnapshot("component name is not utf-8"))?
                .to_string();
            let size = reader.u32()? as usize;
            world.register_component(&name, size)?;
        }
        let archetype_len = reader.u32()? as usize;
        for _ in 0..archetype_len {
            let type_len = reader.u32()? as usize;
            let mut types = Vec::with_capacity(type_len);
            for _ in 0..type_len {
                let id = ComponentId(reader.u32()?);
                if world.component_size(id).is_none() {
                    return Err(EcsError::BadSnapshot("unknown component id"));
                }
                types.push(id);
            }
            let entity_len = reader.u32()? as usize;
            let mut entities = Vec::with_capacity(entity_len);
            for _ in 0..entity_len {
                entities.push(Entity(reader.u32()?));
            }
            let mut columns = Vec::with_capacity(type_len);
            for (index, &id) in types.iter().enumerate() {
                let data_len = reader.u32()? as usize;
                let expected = entity_len * world.component_size(id).unwrap_or(0);
                if data_len != expected {
                    return Err(EcsError::BadSnapshot("column size mismatch"));
                }
                let data = reader.take(data_len)?.to_vec();
                let mut changed_at = Vec::with_capacity(entity_len);
                for _ in 0..entity_len {
                    changed_at.push(reader.u64()?);
                }
                let _ = index;
                columns.push(Column { data, changed_at });
            }
            world.archetypes.push(Archetype {
                types,
                entities,
                columns,
            });
        }
        if reader.pos != bytes.len() {
            return Err(EcsError::BadSnapshot("trailing bytes"));
        }
        world.location = vec![None; next_index as usize];
        for (archetype_index, archetype) in world.archetypes.iter().enumerate() {
            for (row, &entity) in archetype.entities.iter().enumerate() {
                if entity.0 >= next_index {
                    return Err(EcsError::BadSnapshot("entity index beyond next_index"));
                }
                if world.location[entity.0 as usize].is_some() {
                    return Err(EcsError::BadSnapshot("entity in two archetypes"));
                }
                world.location[entity.0 as usize] = Some((archetype_index, row));
            }
        }
        Ok(world)
    }

    fn location_of(&self, entity: Entity) -> EcsResult<(usize, usize)> {
        self.location
            .get(entity.0 as usize)
            .copied()
            .flatten()
            .ok_or(EcsError::DeadEntity(entity))
    }

    fn owned_components(&self, entity: Entity) -> EcsResult<Vec<(ComponentId, Vec<u8>)>> {
        let (archetype, row) = self.location_of(entity)?;
        let archetype = &self.archetypes[archetype];
        let mut out = Vec::with_capacity(archetype.types.len());
        for (index, &id) in archetype.types.iter().enumerate() {
            let size = self.component_size(id).unwrap_or(0);
            let data = &archetype.columns[index].data;
            out.push((id, data[row * size..(row + 1) * size].to_vec()));
        }
        Ok(out)
    }

    fn insert(&mut self, entity: Entity, components: &[(ComponentId, &[u8])]) -> EcsResult<()> {
        let mut types: Vec<ComponentId> = components.iter().map(|(id, _)| *id).collect();
        types.sort_unstable();
        for window in types.windows(2) {
            if window[0] == window[1] {
                return Err(EcsError::DuplicateComponent(window[0]));
            }
        }
        for (id, bytes) in components {
            let expected = self
                .component_size(*id)
                .ok_or(EcsError::UnknownComponent(*id))?;
            if bytes.len() != expected {
                return Err(EcsError::SizeMismatch {
                    component: *id,
                    expected,
                    actual: bytes.len(),
                });
            }
        }
        let archetype_index =
            if let Some(index) = self.archetypes.iter().position(|a| a.types == types) {
                index
            } else {
                let sizes: Vec<usize> = types
                    .iter()
                    .map(|id| self.component_size(*id).unwrap_or(0))
                    .collect();
                self.archetypes.push(Archetype::new(types.clone(), &sizes));
                self.archetypes.len() - 1
            };
        let tick = self.tick;
        let archetype = &mut self.archetypes[archetype_index];
        let row = archetype.entities.len();
        archetype.entities.push(entity);
        for (id, bytes) in components {
            let column = archetype
                .column_index(*id)
                .expect("archetype built from these types");
            archetype.columns[column].data.extend_from_slice(bytes);
            archetype.columns[column].changed_at.push(tick);
        }
        if self.location.len() <= entity.0 as usize {
            self.location.resize(entity.0 as usize + 1, None);
        }
        self.location[entity.0 as usize] = Some((archetype_index, row));
        Ok(())
    }

    fn remove_row(&mut self, archetype_index: usize, row: usize) {
        let sizes: Vec<usize> = self.archetypes[archetype_index]
            .types
            .iter()
            .map(|id| self.component_size(*id).unwrap_or(0))
            .collect();
        let archetype = &mut self.archetypes[archetype_index];
        let last = archetype.entities.len() - 1;
        if row != last {
            let moved = archetype.entities[last];
            archetype.entities[row] = moved;
            for (index, &size) in sizes.iter().enumerate() {
                let column = &mut archetype.columns[index];
                if size > 0 {
                    let (head, tail) = column.data.split_at_mut(last * size);
                    head[row * size..(row + 1) * size].copy_from_slice(&tail[..size]);
                }
                column.changed_at[row] = column.changed_at[last];
            }
            self.location[moved.0 as usize] = Some((archetype_index, row));
        }
        archetype.entities.pop();
        for (index, &size) in sizes.iter().enumerate() {
            let column = &mut archetype.columns[index];
            column.data.truncate(last * size);
            column.changed_at.pop();
        }
    }
}

struct SnapshotReader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> SnapshotReader<'a> {
    fn take(&mut self, count: usize) -> EcsResult<&'a [u8]> {
        if self.pos + count > self.bytes.len() {
            return Err(EcsError::BadSnapshot("truncated"));
        }
        let out = &self.bytes[self.pos..self.pos + count];
        self.pos += count;
        Ok(out)
    }

    fn u8(&mut self) -> EcsResult<u8> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> EcsResult<u32> {
        let bytes = self.take(4)?;
        Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    fn u64(&mut self) -> EcsResult<u64> {
        let bytes = self.take(8)?;
        Ok(u64::from_le_bytes([
            bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7],
        ]))
    }
}

/// Deferred structural changes, applied in recorded order at a sync
/// point (end of frame / system boundary) so iteration never observes
/// a half-moved archetype. Mirrors Kotlin `StructuralBuffer` intent.
#[derive(Debug, Default, Clone)]
pub struct CommandBuffer {
    commands: Vec<Command>,
}

#[derive(Debug, Clone)]
enum Command {
    Spawn(Vec<(ComponentId, Vec<u8>)>),
    Destroy(Entity),
    Set(Entity, ComponentId, Vec<u8>),
    Remove(Entity, ComponentId),
}

impl CommandBuffer {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.commands.len()
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.commands.is_empty()
    }

    pub fn spawn(&mut self, components: &[(ComponentId, &[u8])]) {
        self.commands.push(Command::Spawn(
            components
                .iter()
                .map(|(id, bytes)| (*id, bytes.to_vec()))
                .collect(),
        ));
    }

    pub fn destroy(&mut self, entity: Entity) {
        self.commands.push(Command::Destroy(entity));
    }

    pub fn set(&mut self, entity: Entity, component: ComponentId, bytes: &[u8]) {
        self.commands
            .push(Command::Set(entity, component, bytes.to_vec()));
    }

    pub fn remove(&mut self, entity: Entity, component: ComponentId) {
        self.commands.push(Command::Remove(entity, component));
    }

    pub fn clear(&mut self) {
        self.commands.clear();
    }

    /// Applies every command in order; returns spawned entities in
    /// spawn order. Stops at the first error, leaving later commands
    /// unapplied (and the buffer cleared either way).
    pub fn apply(&mut self, world: &mut World) -> EcsResult<Vec<Entity>> {
        let commands = std::mem::take(&mut self.commands);
        let mut spawned = Vec::new();
        for command in commands {
            match command {
                Command::Spawn(components) => {
                    let refs: Vec<(ComponentId, &[u8])> = components
                        .iter()
                        .map(|(id, data)| (*id, data.as_slice()))
                        .collect();
                    spawned.push(world.create_entity(&refs)?);
                }
                Command::Destroy(entity) => {
                    world.destroy_entity(entity);
                }
                Command::Set(entity, component, bytes) => {
                    world.set(entity, component, &bytes)?;
                }
                Command::Remove(entity, component) => {
                    world.remove(entity, component)?;
                }
            }
        }
        Ok(spawned)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn world_with_types() -> (World, ComponentId, ComponentId, ComponentId) {
        let mut world = World::new();
        // Qualified-name order, as the Kotlin binding registers.
        let health = world
            .register_component("dev.ma3d.sample.Health", 4)
            .unwrap();
        let position = world
            .register_component("dev.ma3d.sample.Position", 12)
            .unwrap();
        let velocity = world
            .register_component("dev.ma3d.sample.Velocity", 12)
            .unwrap();
        (world, health, position, velocity)
    }

    fn pos(x: f32, y: f32, z: f32) -> [u8; 12] {
        let mut bytes = [0u8; 12];
        bytes[0..4].copy_from_slice(&x.to_le_bytes());
        bytes[4..8].copy_from_slice(&y.to_le_bytes());
        bytes[8..12].copy_from_slice(&z.to_le_bytes());
        bytes
    }

    #[test]
    fn create_get_destroy_swap_remove_order() {
        let (mut world, health, position, _) = world_with_types();
        let a = world
            .create_entity(&[
                (position, &pos(1.0, 0.0, 0.0)),
                (health, &10i32.to_le_bytes()),
            ])
            .unwrap();
        let b = world
            .create_entity(&[
                (position, &pos(2.0, 0.0, 0.0)),
                (health, &20i32.to_le_bytes()),
            ])
            .unwrap();
        let c = world
            .create_entity(&[
                (position, &pos(3.0, 0.0, 0.0)),
                (health, &30i32.to_le_bytes()),
            ])
            .unwrap();
        assert_eq!((a, b, c), (Entity(0), Entity(1), Entity(2)));
        assert_eq!(world.entity_count(), 3);
        assert_eq!(world.archetype_count(), 1);
        assert_eq!(world.get_typed::<i32>(b, health), Some(20));

        assert!(world.destroy_entity(a));
        assert!(!world.destroy_entity(a));
        assert!(!world.is_alive(a));
        // Swap-remove: c moved into a's row, so iteration is c, b.
        let mut order = Vec::new();
        world.for_each(position, |entity, _| order.push(entity));
        assert_eq!(order, vec![c, b]);
        assert_eq!(world.get_typed::<i32>(c, health), Some(30));
        assert_eq!(world.entities(), vec![b, c]);
    }

    #[test]
    fn set_and_remove_move_archetypes_and_restamp() {
        let (mut world, health, position, velocity) = world_with_types();
        let e = world
            .create_entity(&[(position, &pos(0.0, 0.0, 0.0))])
            .unwrap();
        assert_eq!(world.changed_at(e, position), Some(0));
        world.advance_tick();
        world.set(e, velocity, &pos(1.0, 2.0, 3.0)).unwrap();
        assert!(world.has(e, velocity));
        // Re-insert restamps every component (Kotlin parity).
        assert_eq!(world.changed_at(e, position), Some(1));
        assert_eq!(world.changed_at(e, velocity), Some(1));
        world.advance_tick();
        world.set(e, health, &5i32.to_le_bytes()).unwrap();
        assert_eq!(world.components_of(e), vec![health, position, velocity]);
        assert!(world.remove(e, health).unwrap());
        assert!(!world.remove(e, health).unwrap());
        assert_eq!(world.changed_since(position, 1), vec![e]);
        assert_eq!(world.changed_since(position, 2), Vec::<Entity>::new());
    }

    #[test]
    fn failed_create_burns_index_like_kotlin() {
        let (mut world, health, position, _) = world_with_types();
        let bad = world.create_entity(&[
            (position, &pos(0.0, 0.0, 0.0)),
            (position, &pos(1.0, 0.0, 0.0)),
        ]);
        assert_eq!(bad, Err(EcsError::DuplicateComponent(position)));
        let next = world
            .create_entity(&[(health, &1i32.to_le_bytes())])
            .unwrap();
        assert_eq!(next, Entity(1));
        assert_eq!(world.next_entity_index(), 2);
    }

    #[test]
    fn validation_errors_are_typed() {
        let (mut world, health, _, _) = world_with_types();
        assert!(matches!(
            world.register_component("dev.ma3d.sample.Health", 4),
            Err(EcsError::DuplicateComponentType(_))
        ));
        assert_eq!(
            world.create_entity(&[(ComponentId(99), &[])]),
            Err(EcsError::UnknownComponent(ComponentId(99)))
        );
        assert!(matches!(
            world.create_entity(&[(health, &[1, 2])]),
            Err(EcsError::SizeMismatch { .. })
        ));
        assert_eq!(
            world.set(Entity(42), health, &1i32.to_le_bytes()),
            Err(EcsError::DeadEntity(Entity(42)))
        );
    }

    #[test]
    fn query_all_any_none() {
        let (mut world, health, position, velocity) = world_with_types();
        let a = world
            .create_entity(&[
                (position, &pos(0.0, 0.0, 0.0)),
                (velocity, &pos(0.0, 0.0, 0.0)),
            ])
            .unwrap();
        let b = world
            .create_entity(&[
                (position, &pos(0.0, 0.0, 0.0)),
                (health, &1i32.to_le_bytes()),
            ])
            .unwrap();
        let c = world
            .create_entity(&[(position, &pos(0.0, 0.0, 0.0))])
            .unwrap();
        assert_eq!(
            world.query_entities(&Query::all(&[position])),
            vec![a, b, c]
        );
        let moving = Query {
            all: vec![position],
            any: vec![velocity, health],
            none: vec![],
        };
        assert_eq!(world.query_entities(&moving), vec![a, b]);
        let not_health = Query {
            all: vec![position],
            any: vec![],
            none: vec![health],
        };
        assert_eq!(world.query_entities(&not_health), vec![a, c]);
        assert_eq!(world.count(position), 3);
        assert_eq!(world.query_count(&moving), 2);
    }

    #[test]
    fn typed_mut_integration_and_write_in_place() {
        let (mut world, _, position, _) = world_with_types();
        for i in 0..100 {
            world
                .create_entity(&[(position, &pos(i as f32, 0.0, 0.0))])
                .unwrap();
        }
        world.advance_tick();
        let visited = world.for_each_typed_mut::<[f32; 3], _>(position, |_, p| {
            p[0] += 0.5;
        });
        assert_eq!(visited, 100);
        assert_eq!(
            world.get_typed::<[f32; 3]>(Entity(3), position),
            Some([3.5, 0.0, 0.0])
        );
        assert_eq!(world.changed_at(Entity(3), position), Some(1));
        assert!(world
            .write_in_place(Entity(3), position, &pos(9.0, 9.0, 9.0))
            .unwrap());
        assert_eq!(
            world.get_typed::<[f32; 3]>(Entity(3), position),
            Some([9.0, 9.0, 9.0])
        );
    }

    #[test]
    fn command_buffer_applies_in_order() {
        let (mut world, health, position, _) = world_with_types();
        let existing = world
            .create_entity(&[(position, &pos(0.0, 0.0, 0.0))])
            .unwrap();
        let mut buffer = CommandBuffer::new();
        buffer.spawn(&[(health, &7i32.to_le_bytes())]);
        buffer.set(existing, health, &3i32.to_le_bytes());
        buffer.spawn(&[(position, &pos(1.0, 1.0, 1.0))]);
        assert_eq!(buffer.len(), 3);
        let spawned = buffer.apply(&mut world).unwrap();
        assert_eq!(spawned, vec![Entity(1), Entity(2)]);
        assert!(buffer.is_empty());
        assert_eq!(world.get_typed::<i32>(existing, health), Some(3));
        buffer.destroy(spawned[0]);
        buffer.apply(&mut world).unwrap();
        assert!(!world.is_alive(spawned[0]));
    }

    #[test]
    fn snapshot_round_trip_and_validation() {
        let (mut world, health, position, velocity) = world_with_types();
        let a = world
            .create_entity(&[
                (position, &pos(1.0, 2.0, 3.0)),
                (health, &9i32.to_le_bytes()),
            ])
            .unwrap();
        world.advance_tick();
        let b = world
            .create_entity(&[(velocity, &pos(4.0, 5.0, 6.0))])
            .unwrap();
        world.destroy_entity(a);
        let bytes = world.snapshot();
        let restored = World::from_snapshot(&bytes).unwrap();
        assert_eq!(restored.tick(), 1);
        assert_eq!(restored.next_entity_index(), 2);
        assert_eq!(restored.entities(), vec![b]);
        assert_eq!(
            restored.get_typed::<[f32; 3]>(b, velocity),
            Some([4.0, 5.0, 6.0])
        );
        assert_eq!(restored.snapshot(), bytes);
        assert!(World::from_snapshot(&bytes[..bytes.len() - 1]).is_err());
        let mut corrupt = bytes.clone();
        corrupt[0] = b'X';
        assert!(World::from_snapshot(&corrupt).is_err());
    }

    #[test]
    fn zero_size_tag_components() {
        let mut world = World::new();
        let tag = world
            .register_component("dev.ma3d.sample.Player", 0)
            .unwrap();
        let e = world.create_entity(&[(tag, &[])]).unwrap();
        assert!(world.has(e, tag));
        assert_eq!(world.count(tag), 1);
        assert!(world.destroy_entity(e));
        assert_eq!(world.count(tag), 0);
    }

    #[test]
    fn large_world_iteration_is_dense_and_ordered() {
        let (mut world, health, position, velocity) = world_with_types();
        for i in 0..10_000i32 {
            world
                .create_entity(&[
                    (position, &pos(i as f32, 0.0, 0.0)),
                    (velocity, &pos(1.0, 0.0, 0.0)),
                    (health, &i.to_le_bytes()),
                ])
                .unwrap();
        }
        let mut sum = 0.0f32;
        world.for_each_typed::<[f32; 3], _>(position, |_, p| sum += p[0]);
        assert_eq!(sum, (0..10_000).map(|i| i as f32).sum::<f32>());
        assert_eq!(world.archetype_count(), 1);
    }
}
