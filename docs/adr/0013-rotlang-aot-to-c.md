# ADR-0013: Rotlang AOT backend to C (staged)

Date: 2026-12-31. Status: accepted direction (Emanuel's question).

Rotlang can compile directly to C for native speed: a transpiler
Rotlang -> C99/C11 -> native library (.so/.dll/.dylib) per platform
via the toolchain/CI.

Coexistence model:

- Development: bytecode VM with hot reload (fast iteration).
- Standard export: Rotlang bytecode + runtime.
- Optional AOT export: native library compiled from generated C.

Design concerns to handle explicitly: GC/ownership, strings, closures,
exceptions, interop with the Kotlin runtime via JNI/FFI, and
determinism. Implemented in stages with a CI-verified prototype,
without breaking the existing VM path.

## Correction (Emanuel, 2026-12-31): AOT target is Rust, not C

The AOT backend targets **Rust** instead of C, for memory safety
against GC/ownership problems: Rotlang -> Rust -> native library
(.so/.dll/.dylib) per platform, with a small Rust runtime (strings,
closures, exceptions as Result/controlled panic, memory via Rc/Arc or
a dedicated GC by design), interop with the Kotlin runtime via
JNI/FFI, and evaluated Rust/KMP Gradle plugins. It coexists with the
bytecode VM + hot reload in development and the standard bytecode
export. The C variant is superseded before implementation.

## Wave 4 prototype

`dev.ma3d.rotlang.aot` in rotlang-vm: `RotlangAot.generate` emits a
self-contained Rust crate (std-only runtime, `Value` mirroring the VM,
Rc payloads, `Result` exceptions, C ABI shim with catch_unwind) for a
documented subset; unsupported constructs produce diagnostics, never
silent miscompiles. Generation tests green locally; compiling/running
the generated Rust needs rustc in CI (none in the dev VM) — pending
verification, execution tests skip honestly without rustc.
