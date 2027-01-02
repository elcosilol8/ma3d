# Ma3d honest limits

This page states plainly what Ma3d does not do yet. It is updated every wave
and is part of every release report. A declared limit is acceptable; a hidden
one is not. Last updated: wave 8, flagships/toolchain/docs lane (the
700k envelope counts Kotlin+Rust real lines reported separately and is
not a ceiling — Emanuel, 2027-01-01. No padding is added to approach
it; wave totals are reported at wave close, not guessed here).
Spanish documentation is first-class: see `docs/es/limites-honestos.md`.

## Platforms

- Desktop JVM (Windows/Linux/macOS) and Android are first-class and verified
  in CI: build+test on three OSes, Android GameActivity app in an emulator
  with instrumented tests and screenshot, GPU captures on lavapipe/llvmpipe,
  editor captures on three OSes, KMP js/wasmJs/linuxX64 tests.
- Android **real-device** behavior (gyro, gamepad, haptics, thermals) is
  unverified: only the CI emulator has run it.
- KMP Android target is wired behind `-Pma3d.kmp.androidTargets=true` and
  exercised by the CI android job; it is not part of the default offline
  build (AGP is only resolved when the gate is on).
- Web comes later, iOS last, consoles never (Emanuel's decision, ADR-0041).
  VR/AR is architecture-ready for OpenXR later, not implemented.

## Rendering

- Vulkan presenter with swapchain, clustered lights in the fragment shader,
  shadow cascades, frame graph execution and ID picking run on lavapipe in
  CI. That is a software Vulkan driver: real-GPU performance and driver
  quirks are unverified.
- Wave 7 wired clustered light assignment by compute, TAA, froxel
  volumetrics, projected decals, virtual-texturing feedback/resolve and
  Hi-Z SSR as GPU passes in the Vulkan presenter, plus GPU profiler
  timestamps and persistent particle billboards. First real execution is
  CI lavapipe; each pass degrades with a declared reason on driver
  rejection. Known simplifications: TAA velocity is camera-only (no
  object motion), SSR normals are reconstructed (no G-buffer), decals
  blend forward over lit color, VT has no material streaming wired yet,
  clustered GPU assignment is a shading-correct superset of the CPU one.
  OpenGL gained shadow cascades; the GL path still caps point lights.
- The particle compute pipeline's lavapipe rejection (VK -13) was root-caused
  (nested SPIR-V Block) and fixed in wave 6; CI is the proof, not local runs.

## Language, stdlib and editor

- Rotlang is a full lexer/parser/checker/bytecode-VM with Kotlin-style syntax
  and its own identity, structured `suspend` coroutines with a deterministic
  scheduler, typed results (no exceptions), hot reload, LSP over stdio, and a
  Rotlang-to-Rust AOT backend. Wave 7: AOT lowers `suspend` coroutines to
  state machines with a Rust scheduler conformance-tested against the VM,
  links modules (`generateLinked`), supports named arguments everywhere
  and passes function values across the host bridge by handle. Remaining:
  break/continue across a match *expression* inside suspend is a
  diagnostic, handles/scheduler are single-threaded, and a lambda that
  only calls a captured suspend closure without spawner context gets the
  typed stub error.
- The host API covers ECS/scenes, input, physics, render/HUD/UI, audio,
  animation, AI primitives, networking, save, assets, math, time, events,
  coroutines and headless simulation testing. Real network transport from
  script still goes through a shell hook (deterministic simulated transport
  in tests).
- Ma3d Studio (Compose, editor UI only) has docking, hierarchy, inspector,
  visual scripting nodes that generate Rotlang round-trip, history,
  profiler and capture-verified panels. Wave 7: the profiler records real
  measured frames (empty until something renders — never seeded), the deep
  inspector is bound to the selected entity with undoable component edits,
  the Assets panel runs on the AssetStudio session, palettes navigate by
  keyboard, and the D2 white-on-black identity is the default theme.
  Legacy panel code remains unused in the dock; demo component seeding is
  by node name. No AI in Studio (ADR-0023), no official mods (ADR-0021),
  zero telemetry without exception (ADR-0027).

## Games

- Two flagships: Emberfall (3D, Rotlang edition with co-op rollback) and the
  2D campaign (40 levels / 10 worlds since wave 8). Wave 7 deleted
  Emberfall's legacy Kotlin edition after porting its unique systems:
  Rotlang share was ~83% (Kotlin is host shell only) and wave 8's Act III
  (oaths, forge, contracts, rifts, echo ladder) is all Rotlang, raising
  it further; the exact share is recomputed at wave close. Shardhold
  (tower defense, three maps) and Rotfall (arena) carry the same
  contract system. New-world levels reuse proven geometries and are
  autopilot-tested with the campaign; balance beyond early waves is
  unverified. Dialog/quest localization EN/ES is partial outside the
  surfaces each wave touches; wave-8 systems ship EN/ES together.

## Distribution

- Apache-2.0 for everything, no royalties. Maven publishing is prepared but
  **not published** until Emanuel buys the domain for `dev.ma3d:*`
  coordinates; dependencies are added manually/locally until then.
- The open package registry protocol (signed packages, resolver, lockfile)
  exists as models and CLI; there is no hosted registry yet. Wave 7 added a
  fast Ed25519 (radix-2^26, RFC 8032 vectors, batch verify) — still not
  audited constant-time. Content gaps, declared: Vorbis residue decode is
  not interop-verified against libvorbis files (fails typed instead of
  emitting PCM), Zstd FSE sequences from reference frames are not
  interop-verified (own encoder output passes `zstd -t`), ETC2/EXR PIZ
  lack byte-level reference interop, BasisLZ is not implemented.

## Determinism and scale

- Fixed-timestep simulation, seeded RNG, deterministic iteration, replay and
  rollback are tested on JVM and in CI. Cross-device float determinism on
  real Android hardware and real GPUs is unverified.
- Performance numbers come from shared CI runners and a shared VM, labeled
  as such wherever they appear.

## Native core (Rust, ADR-0044)

- Emanuel's 2027-01-01 decision: the hard core (ECS, physics, jobs,
  renderer, audio DSP, low-level net, codecs) migrates to Rust lane by
  lane behind the same Kotlin interfaces, with equivalence tests against
  the Kotlin reference before any default flips; Kotlin orchestrates
  (Studio, toolchain, Gradle plugin, LSP, editor, JNI loading); Rotlang
  stays the only authoring path. Wave 7 shipped the Cargo workspace
  (9 crates, std-only, ~12.5k Rust lines, 104 cargo tests, clippy/fmt
  clean), C ABI + raw JNI shim, Kotlin bindings (`:native-core`) and
  shared equivalence vectors. The Kotlin implementations remain the
  default and the reference; the GPU renderer itself is still
  Kotlin/LWJGL behind the draw-list contract, Android native targets
  build in CI (not on a real device), and dense-scene physics in Rust
  is measurably slow (~111 ms/step for 2k overlapping spheres on the
  shared VM) — the first optimization candidate, semantics unchanged.
