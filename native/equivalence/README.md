# Equivalence vectors: Kotlin <-> Rust

One JSON file per migrated system. Each file names the Kotlin
source of truth, the Rust crate, and the comparison rule (exact
bytes, bit-exact floats, or a documented tolerance where libm
transcendentals may differ by ulps).

| File | System | Comparison |
|---|---|---|
| `codecs.json` | Checksums, M3DZ, int sequences, RLE, SHA-256 | exact |
| `ecs.json` | Archetype world scenario | exact |
| `physics.json` | Broadphase pairs + fixed-step world | exact pairs; f32 state bit-exact |
| `jobs.json` | Schedule plans, partitions, retry, frame budget | exact |
| `audio.json` | Biquad coefficients/impulse, ADSR levels | tol 1e-12 / 1e-6 |
| `net.json` | Reed-Solomon parity, packet codec, RTT, ack | exact; doubles tol 1e-9 |
| `render.json` | Draw-list order/stats, LOD selection | exact |
| `rotation.json` | Quaternions, inertia, OBB SAT (wave 9; no Kotlin counterpart yet) | tol 1e-5 vs independent Python math |

## Provenance

Expected values are computed by `generate_vectors.py`, an
independent Python transcription of the Kotlin semantics — not by
running the Rust code. That keeps the vectors an honest contract:
if Rust and Kotlin disagree, at least one of them disagrees with
the transcription of the documented semantics, and the failure
points at the divergence instead of blessing it.

Regenerate after a deliberate semantics change (and review the
diff like a golden file):

```sh
python3 native/equivalence/generate_vectors.py
```

## Who runs them

- Rust: `cargo test` in `native/` — every crate has
  `tests/equivalence.rs` loading its file.
- Kotlin (coordinator wiring): a test per system reading the same
  JSON from the repo root, asserting the Kotlin implementation
  produces the expected values. Until that lands, the vectors pin
  Rust to the transcribed Kotlin semantics; afterwards they pin
  both sides to each other in CI on every platform.
