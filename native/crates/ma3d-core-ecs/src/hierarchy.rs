//! Scene hierarchy: parent/child relations over ECS entities with
//! local transforms and cached world matrices.
//!
//! The archetype [`super::World`] stores components; hierarchy is a
//! relation between entities, so it lives beside the world keyed by
//! entity index (indices are monotonic and never reused, which makes
//! flat `Vec` storage by index exact). Propagation walks roots in
//! ascending id order and children in insertion order — deterministic
//! like everything else that feeds replays.
//!
//! Transforms are translation + quaternion rotation + scale (TRS),
//! composed parent-first: `world = parent_world * local`. Matrices
//! are column-major `[f32; 16]`, the layout GPU upload and the
//! render core already use.

use super::{EcsError, EcsResult, Entity};

/// Local TRS transform. Rotation is a unit quaternion `(x, y, z, w)`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Transform {
    pub translation: [f32; 3],
    pub rotation: [f32; 4],
    pub scale: [f32; 3],
}

impl Default for Transform {
    fn default() -> Self {
        Self::IDENTITY
    }
}

impl Transform {
    pub const IDENTITY: Transform = Transform {
        translation: [0.0, 0.0, 0.0],
        rotation: [0.0, 0.0, 0.0, 1.0],
        scale: [1.0, 1.0, 1.0],
    };

    pub fn from_translation(translation: [f32; 3]) -> EcsResult<Self> {
        let transform = Self {
            translation,
            ..Self::IDENTITY
        };
        transform.validate()?;
        Ok(transform)
    }

    pub fn validate(&self) -> EcsResult<()> {
        let finite = self.translation.iter().all(|v| v.is_finite())
            && self.rotation.iter().all(|v| v.is_finite())
            && self.scale.iter().all(|v| v.is_finite());
        if !finite {
            return Err(EcsError::BadSnapshot("transform must be finite"));
        }
        let norm_sq: f32 = self.rotation.iter().map(|v| v * v).sum();
        if norm_sq <= 1e-12 {
            return Err(EcsError::BadSnapshot(
                "rotation quaternion must be non-zero",
            ));
        }
        Ok(())
    }

    /// Rotation with the quaternion normalised (callers may pass
    /// slightly unnormalised quaternions from animation blending).
    #[must_use]
    pub fn normalized_rotation(&self) -> [f32; 4] {
        let norm = self
            .rotation
            .iter()
            .map(|v| v * v)
            .sum::<f32>()
            .sqrt()
            .max(1e-12);
        [
            self.rotation[0] / norm,
            self.rotation[1] / norm,
            self.rotation[2] / norm,
            self.rotation[3] / norm,
        ]
    }

    /// Column-major 4x4 matrix for this local transform.
    #[must_use]
    pub fn to_matrix(&self) -> [f32; 16] {
        let [x, y, z, w] = self.normalized_rotation();
        let (xx, yy, zz) = (x * x, y * y, z * z);
        let (xy, xz, yz) = (x * y, x * z, y * z);
        let (wx, wy, wz) = (w * x, w * y, w * z);
        let [sx, sy, sz] = self.scale;
        [
            (1.0 - 2.0 * (yy + zz)) * sx,
            2.0 * (xy + wz) * sx,
            2.0 * (xz - wy) * sx,
            0.0,
            2.0 * (xy - wz) * sy,
            (1.0 - 2.0 * (xx + zz)) * sy,
            2.0 * (yz + wx) * sy,
            0.0,
            2.0 * (xz + wy) * sz,
            2.0 * (yz - wx) * sz,
            (1.0 - 2.0 * (xx + yy)) * sz,
            0.0,
            self.translation[0],
            self.translation[1],
            self.translation[2],
            1.0,
        ]
    }

    /// Quaternion from axis (need not be unit) and angle in radians.
    #[must_use]
    pub fn rotation_axis_angle(axis: [f32; 3], radians: f32) -> [f32; 4] {
        let length = (axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2])
            .sqrt()
            .max(1e-12);
        let half = radians * 0.5;
        let s = half.sin() / length;
        [axis[0] * s, axis[1] * s, axis[2] * s, half.cos()]
    }
}

/// Column-major matrix product `a * b` (apply `b` first, then `a`).
#[must_use]
pub fn mat4_mul(a: &[f32; 16], b: &[f32; 16]) -> [f32; 16] {
    let mut out = [0.0f32; 16];
    for col in 0..4 {
        for row in 0..4 {
            let mut sum = 0.0f32;
            for k in 0..4 {
                sum += a[k * 4 + row] * b[col * 4 + k];
            }
            out[col * 4 + row] = sum;
        }
    }
    out
}

/// Transforms a point (w = 1) by a column-major matrix.
#[must_use]
pub fn mat4_transform_point(m: &[f32; 16], p: [f32; 3]) -> [f32; 3] {
    [
        m[0] * p[0] + m[4] * p[1] + m[8] * p[2] + m[12],
        m[1] * p[0] + m[5] * p[1] + m[9] * p[2] + m[13],
        m[2] * p[0] + m[6] * p[1] + m[10] * p[2] + m[14],
    ]
}

/// World translation column of a matrix.
#[must_use]
pub fn mat4_translation(m: &[f32; 16]) -> [f32; 3] {
    [m[12], m[13], m[14]]
}

#[derive(Debug, Clone)]
struct Node {
    parent: Option<Entity>,
    children: Vec<Entity>,
    local: Transform,
    world: [f32; 16],
    world_dirty: bool,
    present: bool,
}

impl Default for Node {
    fn default() -> Self {
        Self {
            parent: None,
            children: Vec::new(),
            local: Transform::IDENTITY,
            world: Transform::IDENTITY.to_matrix(),
            world_dirty: true,
            present: false,
        }
    }
}

/// Parent/child hierarchy over entity indices with world-matrix
/// propagation. Entities must be added with [`Hierarchy::insert`]
/// before parenting; the ECS world remains the authority on which
/// entities are alive — call [`Hierarchy::remove_subtree`] (or
/// [`Hierarchy::detach`]) when destroying entities.
#[derive(Debug, Default, Clone)]
pub struct Hierarchy {
    nodes: Vec<Node>,
    present_count: usize,
}

impl Hierarchy {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.present_count
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.present_count == 0
    }

    #[must_use]
    pub fn contains(&self, entity: Entity) -> bool {
        self.nodes
            .get(entity.0 as usize)
            .is_some_and(|node| node.present)
    }

    fn node_mut(&mut self, entity: Entity) -> EcsResult<&mut Node> {
        match self.nodes.get_mut(entity.0 as usize) {
            Some(node) if node.present => Ok(node),
            _ => Err(EcsError::DeadEntity(entity)),
        }
    }

    fn ensure_slot(&mut self, entity: Entity) {
        if self.nodes.len() <= entity.0 as usize {
            self.nodes.resize_with(entity.0 as usize + 1, Node::default);
        }
    }

    /// Adds an entity as a root with the given local transform.
    /// Re-inserting a present entity updates its local transform.
    pub fn insert(&mut self, entity: Entity, local: Transform) -> EcsResult<()> {
        local.validate()?;
        self.ensure_slot(entity);
        let node = &mut self.nodes[entity.0 as usize];
        if !node.present {
            node.present = true;
            self.present_count += 1;
        }
        node.local = local;
        node.world_dirty = true;
        Ok(())
    }

    /// Parents `child` under `parent` (both must be inserted).
    /// Reparenting detaches from the previous parent. Cycles are
    /// rejected: `parent` may not be `child` or its descendant.
    pub fn set_parent(&mut self, child: Entity, parent: Entity) -> EcsResult<()> {
        if !self.contains(child) {
            return Err(EcsError::DeadEntity(child));
        }
        if !self.contains(parent) {
            return Err(EcsError::DeadEntity(parent));
        }
        // Cycle check: walk ancestors of parent.
        let mut cursor = Some(parent);
        while let Some(entity) = cursor {
            if entity == child {
                return Err(EcsError::BadSnapshot("hierarchy cycle"));
            }
            cursor = self.nodes[entity.0 as usize].parent;
        }
        self.detach_from_parent(child);
        self.nodes[child.0 as usize].parent = Some(parent);
        self.nodes[child.0 as usize].world_dirty = true;
        self.nodes[parent.0 as usize].children.push(child);
        Ok(())
    }

    fn detach_from_parent(&mut self, child: Entity) {
        if let Some(parent) = self.nodes[child.0 as usize].parent.take() {
            self.nodes[parent.0 as usize]
                .children
                .retain(|&entity| entity != child);
        }
    }

    /// Makes `entity` a root (keeps its local transform; world
    /// transform will change on next propagation).
    pub fn detach(&mut self, entity: Entity) -> EcsResult<()> {
        if !self.contains(entity) {
            return Err(EcsError::DeadEntity(entity));
        }
        self.detach_from_parent(entity);
        self.nodes[entity.0 as usize].world_dirty = true;
        Ok(())
    }

    /// Removes `entity` and its whole subtree from the hierarchy.
    /// Returns removed entities in deterministic pre-order.
    pub fn remove_subtree(&mut self, entity: Entity) -> Vec<Entity> {
        if !self.contains(entity) {
            return Vec::new();
        }
        let mut removed = Vec::new();
        let mut stack = vec![entity];
        while let Some(current) = stack.pop() {
            removed.push(current);
            let children = std::mem::take(&mut self.nodes[current.0 as usize].children);
            // Push reversed so pre-order follows insertion order.
            for child in children.into_iter().rev() {
                stack.push(child);
            }
        }
        self.detach_from_parent(entity);
        for &gone in &removed {
            let node = &mut self.nodes[gone.0 as usize];
            node.present = false;
            node.parent = None;
            node.children.clear();
            self.present_count -= 1;
        }
        removed
    }

    #[must_use]
    pub fn parent(&self, entity: Entity) -> Option<Entity> {
        self.nodes
            .get(entity.0 as usize)
            .filter(|node| node.present)
            .and_then(|node| node.parent)
    }

    #[must_use]
    pub fn children(&self, entity: Entity) -> &[Entity] {
        match self.nodes.get(entity.0 as usize) {
            Some(node) if node.present => &node.children,
            _ => &[],
        }
    }

    /// Roots in ascending entity order.
    #[must_use]
    pub fn roots(&self) -> Vec<Entity> {
        self.nodes
            .iter()
            .enumerate()
            .filter(|(_, node)| node.present && node.parent.is_none())
            .map(|(index, _)| Entity(index as u32))
            .collect()
    }

    /// Ancestors from immediate parent up to the root.
    #[must_use]
    pub fn ancestors(&self, entity: Entity) -> Vec<Entity> {
        let mut out = Vec::new();
        let mut cursor = self.parent(entity);
        while let Some(current) = cursor {
            out.push(current);
            cursor = self.parent(current);
        }
        out
    }

    /// Depth in the tree (root = 0), `None` when absent.
    #[must_use]
    pub fn depth(&self, entity: Entity) -> Option<usize> {
        if !self.contains(entity) {
            return None;
        }
        Some(self.ancestors(entity).len())
    }

    /// True when `entity` is `ancestor` or below it.
    #[must_use]
    pub fn is_descendant_of(&self, entity: Entity, ancestor: Entity) -> bool {
        let mut cursor = Some(entity);
        while let Some(current) = cursor {
            if current == ancestor {
                return self.contains(current);
            }
            cursor = self.parent(current);
        }
        false
    }

    pub fn set_local(&mut self, entity: Entity, local: Transform) -> EcsResult<()> {
        local.validate()?;
        let node = self.node_mut(entity)?;
        node.local = local;
        node.world_dirty = true;
        Ok(())
    }

    #[must_use]
    pub fn local(&self, entity: Entity) -> Option<Transform> {
        self.nodes
            .get(entity.0 as usize)
            .filter(|node| node.present)
            .map(|node| node.local)
    }

    /// Recomputes world matrices for dirty subtrees. Returns how
    /// many nodes were recomputed (0 when nothing changed — the
    /// common case for static scene parts).
    pub fn propagate(&mut self) -> usize {
        let mut recomputed = 0usize;
        // Iterative DFS from roots, ascending order.
        let roots = self.roots();
        let mut stack: Vec<(Entity, [f32; 16], bool)> = roots
            .into_iter()
            .rev()
            .map(|root| (root, Transform::IDENTITY.to_matrix(), false))
            .collect();
        while let Some((entity, parent_world, parent_recomputed)) = stack.pop() {
            let node = &mut self.nodes[entity.0 as usize];
            let recompute = parent_recomputed || node.world_dirty;
            if recompute {
                node.world = mat4_mul(&parent_world, &node.local.to_matrix());
                node.world_dirty = false;
                recomputed += 1;
            }
            let world = node.world;
            let children = node.children.clone();
            for child in children.into_iter().rev() {
                stack.push((child, world, recompute));
            }
        }
        recomputed
    }

    /// World matrix after ensuring propagation is current.
    pub fn world_matrix(&mut self, entity: Entity) -> Option<[f32; 16]> {
        if !self.contains(entity) {
            return None;
        }
        self.propagate();
        Some(self.nodes[entity.0 as usize].world)
    }

    /// Cached world matrix without propagating (may be stale when
    /// locals changed since the last [`Hierarchy::propagate`]).
    #[must_use]
    pub fn cached_world_matrix(&self, entity: Entity) -> Option<[f32; 16]> {
        self.nodes
            .get(entity.0 as usize)
            .filter(|node| node.present)
            .map(|node| node.world)
    }

    pub fn world_translation(&mut self, entity: Entity) -> Option<[f32; 3]> {
        self.world_matrix(entity).map(|m| mat4_translation(&m))
    }

    /// Subtree entities in deterministic pre-order (entity first).
    #[must_use]
    pub fn subtree(&self, entity: Entity) -> Vec<Entity> {
        if !self.contains(entity) {
            return Vec::new();
        }
        let mut out = Vec::new();
        let mut stack = vec![entity];
        while let Some(current) = stack.pop() {
            out.push(current);
            for child in self.children(current).iter().rev() {
                stack.push(*child);
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hierarchy() -> Hierarchy {
        let mut h = Hierarchy::new();
        for id in 0..5 {
            h.insert(Entity(id), Transform::IDENTITY).unwrap();
        }
        h
    }

    #[test]
    fn propagation_composes_translations() {
        let mut h = hierarchy();
        h.set_local(
            Entity(0),
            Transform::from_translation([10.0, 0.0, 0.0]).unwrap(),
        )
        .unwrap();
        h.set_parent(Entity(1), Entity(0)).unwrap();
        h.set_local(
            Entity(1),
            Transform::from_translation([0.0, 5.0, 0.0]).unwrap(),
        )
        .unwrap();
        h.set_parent(Entity(2), Entity(1)).unwrap();
        h.set_local(
            Entity(2),
            Transform::from_translation([0.0, 0.0, 2.0]).unwrap(),
        )
        .unwrap();
        assert_eq!(h.world_translation(Entity(2)), Some([10.0, 5.0, 2.0]));
        assert_eq!(h.depth(Entity(2)), Some(2));
        assert_eq!(h.ancestors(Entity(2)), vec![Entity(1), Entity(0)]);
        assert!(h.is_descendant_of(Entity(2), Entity(0)));
        assert!(!h.is_descendant_of(Entity(0), Entity(2)));
        // Nothing dirty: second propagation recomputes zero nodes.
        assert_eq!(h.propagate(), 0);
        // Moving the root dirties exactly its subtree (3 nodes).
        h.set_local(
            Entity(0),
            Transform::from_translation([11.0, 0.0, 0.0]).unwrap(),
        )
        .unwrap();
        assert_eq!(h.propagate(), 3);
        assert_eq!(h.world_translation(Entity(2)), Some([11.0, 5.0, 2.0]));
    }

    #[test]
    fn rotation_and_scale_compose() {
        let mut h = hierarchy();
        // Parent rotates +90 degrees around Z: child offset +X in
        // local space lands on +Y in world space.
        let mut parent = Transform::IDENTITY;
        parent.rotation =
            Transform::rotation_axis_angle([0.0, 0.0, 1.0], std::f32::consts::FRAC_PI_2);
        h.set_local(Entity(0), parent).unwrap();
        h.set_parent(Entity(1), Entity(0)).unwrap();
        h.set_local(
            Entity(1),
            Transform::from_translation([2.0, 0.0, 0.0]).unwrap(),
        )
        .unwrap();
        let world = h.world_translation(Entity(1)).unwrap();
        assert!(world[0].abs() < 1e-5, "x={}", world[0]);
        assert!((world[1] - 2.0).abs() < 1e-5, "y={}", world[1]);
        // Scale doubles child offsets.
        let mut scaled = Transform::IDENTITY;
        scaled.scale = [2.0, 2.0, 2.0];
        h.set_local(Entity(0), scaled).unwrap();
        assert_eq!(h.world_translation(Entity(1)), Some([4.0, 0.0, 0.0]));
    }

    #[test]
    fn cycles_reparent_and_removal() {
        let mut h = hierarchy();
        h.set_parent(Entity(1), Entity(0)).unwrap();
        h.set_parent(Entity(2), Entity(1)).unwrap();
        assert!(h.set_parent(Entity(0), Entity(2)).is_err());
        assert!(h.set_parent(Entity(0), Entity(0)).is_err());
        assert!(h.set_parent(Entity(9), Entity(0)).is_err());
        // Reparent 2 under 3: 1 loses the child.
        h.set_parent(Entity(2), Entity(3)).unwrap();
        assert!(h.children(Entity(1)).is_empty(), "expected empty");
        assert_eq!(h.children(Entity(3)), &[Entity(2)]);
        assert_eq!(h.parent(Entity(2)), Some(Entity(3)));
        // Remove subtree 0 (contains 1).
        let removed = h.remove_subtree(Entity(0));
        assert_eq!(removed, vec![Entity(0), Entity(1)]);
        assert!(!h.contains(Entity(1)));
        assert_eq!(h.len(), 3);
        assert_eq!(h.roots(), vec![Entity(3), Entity(4)]);
        assert_eq!(h.subtree(Entity(3)), vec![Entity(3), Entity(2)]);
        h.detach(Entity(2)).unwrap();
        assert_eq!(h.parent(Entity(2)), None);
    }

    #[test]
    fn transform_validation_and_matrix_helpers() {
        let mut bad = Transform::IDENTITY;
        bad.rotation = [0.0; 4];
        assert!(bad.validate().is_err());
        bad.rotation = [0.0, 0.0, 0.0, f32::NAN];
        assert!(bad.validate().is_err());
        let m = Transform::from_translation([1.0, 2.0, 3.0])
            .unwrap()
            .to_matrix();
        assert_eq!(mat4_transform_point(&m, [10.0, 0.0, 0.0]), [11.0, 2.0, 3.0]);
        let doubled = mat4_mul(&m, &m);
        assert_eq!(mat4_translation(&doubled), [2.0, 4.0, 6.0]);
    }
}
