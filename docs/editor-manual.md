# Ma3d editor manual

The editor is a headless session/command model (`editor` module) hosted by a
desktop window (`platform-jvm`). Everything in this manual is available from
the model API and covered by command-layer E2E tests; the window is a view
over the same session.

## Scenes

- Open a project or scene, or create a new scene. The hierarchy is a
  pre-order list with depth, name path and index path per node.
- Selection supports single, additive, toggle and multi-select with a
  primary selection. The inspector edits name and transform with validation
  (non-blank names, finite transforms, non-zero quaternions).
- Move, rename, add, delete, duplicate and reparent are undoable commands.
  Deleting restores the sibling index on undo. Reparenting rejects cycles.
- The synthetic root can be selected and inspected but not renamed, moved,
  deleted or reparented.

## Play mode

- Play snapshots the scene (hierarchy, transforms, entity references).
  Editing during Play is undoable until Stop. Stop restores the snapshot
  exactly. Opening or loading a scene during Play is rejected.
- The undo history does not cross the Play boundary; Play and Stop clear it,
  because restore creates fresh node instances.

## Save and load

- Scenes save to the versioned `ma3d-scene 1` text format: deterministic
  pre-order, exact float round-trip, quoted names with escapes, entity
  references as `index:generation`.
- Corrupt files fail with a 1-based line number and leave the session
  untouched. Future format versions are rejected on line 1.
- The format stores name, hierarchy, local transform and entity reference.
  Components, materials and script links are not in v1 yet.

## Scripts and prefabs

- Script documents track dirty state and a monotonic change counter with
  Edited/Saved/Loaded listeners; that counter drives Rotlang hot reload in
  the session. Closing a dirty script is guarded.
- Prefabs capture a subtree clone and instantiate it as an undoable command
  with deterministic unique names (`Turret`, `Turret (2)`, ...). Instances
  are independent and do not alias the source ECS entity.
