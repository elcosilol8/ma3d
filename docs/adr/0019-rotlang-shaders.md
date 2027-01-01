# ADR-0019: Shaders written in Rotlang

Status: accepted (Emanuel, 2026-12-31)

## Decision

Shaders are written in **Rotlang (GPU dialect)**, compiling to GLSL
for OpenGL, SPIR-V for Vulkan, and WGSL for web later (ADR-0015).
Uniforms are typed and shared with the Rotlang game code — one
declaration, checked on both sides — errors surface in the LSP, and
the Studio material graph generates the same Rotlang shader code (no
second shader language hiding in the editor). A raw-GLSL escape hatch
exists for advanced cases, clearly marked.

This keeps the one-path rule (ADR-0008): gameplay, project file
(`ma3d.rot`), and shaders are all Rotlang.

## Consequences

- Existing foundations: GLSL 450 generation, Kotlin SPIR-V
  builder/parser/validator, shader graph in render-pbr, Vulkan
  pipelines from hand-assembled SPIR-V (wave 4). Next: Rotlang GPU
  dialect front-end (restricted subset: no dynamic allocation,
  stage functions, typed uniforms/samplers) -> existing backends.
- Material graph nodes emit Rotlang shader source, editable as text
  and round-trippable.
- CI validates generated GLSL/SPIR-V (spirv-val where available,
  lavapipe pipeline creation as today).
