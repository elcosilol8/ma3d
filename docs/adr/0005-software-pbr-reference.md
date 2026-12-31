# ADR-0005: Software PBR renderer as the verified reference

Status: accepted (2026-12-30, Phases 1-3).

The VM has no GPU, so no Vulkan/OpenGL backend can be verified here.
Decision: ship a real CPU Cook-Torrance PBR raycast renderer
(`render-pbr`) as the verified reference — GGX, Smith/Schlick-GGX,
Fresnel-Schlick, hard directional shadows, fog, tonemapping, post chain,
particles, debug views, 60-scene golden suite. Hemispheric ambient is an
IBL approximation and is labeled as such. A GPU backend remains future
work behind the Phase 0 draw-list contract; nothing in reports may claim
GPU verification.
