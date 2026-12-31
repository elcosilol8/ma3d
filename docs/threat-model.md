# Threat model (draft, Phase 0)

Status: draft seeded in Phase 0. It must be revisited before any feature that
loads untrusted content ships (Rotlang scripts/mods, imported assets,
networking, marketplace).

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

## Current Phase 0 surface and mitigations

- **No untrusted code execution exists yet.** The Rotlang host API only
  registers trusted Kotlin functions; calls are arity/type checked and host
  exceptions become structured errors. When the VM arrives (Phase 1 slice,
  hardened Phase 4), scripts get no filesystem/network/reflection access by
  default and resource limits (instructions, memory, time) are mandatory.
- **Importers treat bytes as hostile.** The Phase 0 text importer validates
  UTF-8 and returns errors as data. Future binary importers need fuzz
  coverage and strict length/offset validation before any allocation.
- **Asset paths cannot escape.** `AssetId.normalizePath` rejects `..`
  segments; catalog keys are derived ids, not raw paths.
- **Supply chain.** JDK/Gradle downloads are pinned by version and SHA-256
  from official sources. Dependency versions live in one catalog. Prefetched
  artifacts are checksum-verified against the publisher's hashes. No install
  scripts from the internet are executed; no untrusted mirrors are used.
- **Secrets.** No credentials in the repo. Proxy credentials used by the
  build VM stay in the environment and are never written to disk by Ma3d
  tooling.
- **Determinism as integrity.** State hashes let a client/server or replay
  detect divergence; they are FNV-1a fingerprints, explicitly not
  cryptographic authentication.

## Open items before later phases

1. Rotlang sandbox design + hostile-script test suite (Phase 4 gate).
2. Importer fuzzing and archive-extraction rules (Phase 5).
3. Network protocol authentication and replication validation (Phase 2+).
4. Signed releases, SBOM and dependency-verification metadata (Phase 6/7).
5. Telemetry: off by default, consent flow, inspectable crash bundles.
