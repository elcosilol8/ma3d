# Threat model

Status: living document, seeded in Phase 0 and updated as surfaces
ship. It must be revisited before any feature that loads untrusted
content ships (imported assets, networking, marketplace). There are
no official mods (ADR-0021) and no telemetry (ADR-0027), which removes
two whole classes of actor by design. Spanish documentation is
first-class: see `docs/es/modelo-amenazas.md`.

## Assets to protect

- The player's machine and files (a game must never become a code-execution
  or file-access vector beyond its own sandbox).
- Save games and user content (integrity; no silent corruption).
- Developer credentials and signing keys (never in the repo; release
  pipeline fails closed without them).
- Build integrity (pinned toolchain, checksummed downloads, dependency
  verification; a compromised dependency must be detectable).

## Actors

- Malicious or buggy Rotlang scripts (mods, UGC, marketplace content).
- Malicious asset files (crafted meshes/textures/archives fed to importers).
- Malicious network peers (replication, once networking exists).
- Supply-chain attackers (compromised dependency, mirror or toolchain).
- The honest-but-mistaken developer (accidental secret commit, unsafe API).

## Current surface and mitigations

- **Rotlang scripts are sandboxed.** The VM runs scripts with
  instruction/depth/stack budgets; the language has no filesystem,
  network, clock or reflection access. Host functions are the only
  bridge, arity/type checked at compile time and at call time, and
  errors cross as typed results — nothing throws across the API,
  including the AOT/native boundary (status values, never panics).
  `ma3d verify` additionally lints gameplay scripts for wall-clock
  and unseeded-randomness reads, protecting replay integrity.
- **Importers treat bytes as hostile.** Binary importers (glTF, PNG,
  OGG/Vorbis, EXR, KTX2/ETC2, Zstd) validate lengths/offsets before
  allocation and fail with typed errors instead of emitting partial
  data; several are fuzz-covered in CI. Interop gaps are declared in
  `docs/honest-limits.md`, not hidden.
- **Packages are signed.** The open registry protocol signs packages
  (Ed25519) and the toolchain verifies before install
  (`ma3d registry verify`); resolution is offline and deterministic,
  and `ma3d.lock` pins what a project resolved.
- **Asset paths cannot escape.** `AssetId.normalizePath` rejects `..`
  segments; catalog keys are derived ids, not raw paths.
- **Supply chain.** JDK/Gradle downloads are pinned by version and SHA-256
  from official sources. Dependency versions live in one catalog
  (`gradle/libs.versions.toml`); the Rust core is std-only (no crates).
  Prefetched artifacts are checksum-verified against the publisher's
  hashes. No install scripts from the internet are executed; no
  untrusted mirrors are used.
- **Secrets.** No credentials in the repo. Publishing credentials come
  from CI secrets / the secure credential flow into environment
  variables only; remote repositories are not even registered unless
  publishing is explicitly opted into (see `docs/distribution.md`).
- **Determinism as integrity.** State hashes let a client/server or replay
  detect divergence; they are FNV-1a fingerprints, explicitly not
  cryptographic authentication. Rollback netcode validates inputs, not
  identity.
- **Zero telemetry.** No analytics code path exists to abuse: nothing
  in Studio, the toolchain or the runtime phones home, and diagnostics
  are local files the user may choose to share.

## Open items

1. Hostile-script fuzzing depth (sandbox budgets exist; coverage grows).
2. Archive-extraction rules for user-supplied bundles beyond the
   deterministic export format.
3. Network protocol authentication for dedicated servers / P2P
   (replication validation exists; identity does not).
4. Signed releases, SBOM and dependency-verification metadata before
   the first public release (blocked on the domain, by decision).
5. Constant-time audit of the Ed25519 implementation.
