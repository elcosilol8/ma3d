# Rotlang AOT pipeline: `.rot` → Rust → native library → Kotlin

The AOT export is the maximum-performance path for a finished game.
Development runs Rotlang as bytecode on the VM with hot reload; the
standard export ships optimized bytecode; the AOT export compiles the
game's Rotlang to Rust and then to a native library the engine loads
at runtime. This document is the whole path, with nothing implicit.

## 1. `.rot` → Rust

`ma3d export --aot` (toolchain CLI) runs the Rotlang AOT backend over
the game sources and writes, next to the export bundle:

- `generated.rs` — one self-contained Rust file: the small Rotlang
  runtime (values, rendering, collections, regex engine), the
  transpiled program, a C ABI shim and a JNI shim (below).
- `Cargo.toml` — `crate-type = ["cdylib", "staticlib", "rlib"]`, so
  the same file builds as a dynamic library, a static library or a
  Rust crate. No external crates: the generated code depends only on
  `std`, which keeps cross-compilation and licensing trivial.
- `ma3d_rot_aot.h` — the C header for the ABI.
- `EXPORT.md` — the exact commands for the target platform.

Programs outside the AOT subset (for example `suspend` coroutines,
which need the VM scheduler) are rejected at export time with a
diagnostic naming the construct, never silently miscompiled.

## 2. Rust → `.so` / `.dll` / `.dylib`

Either tool works; both produce the same exports:

```sh
# Direct, one file, no Cargo project needed:
rustc --edition=2021 -O --crate-type cdylib generated.rs -o libma3d_rot_aot.so

# Or via Cargo (what CI matrices use for cross targets):
cargo build --release                              # host platform
cargo build --release --target aarch64-linux-android   # Android arm64
cargo build --release --target x86_64-pc-windows-msvc   # Windows
cargo build --release --target aarch64-apple-darwin     # macOS arm64
```

The artifact is `lib<crate>.so` (Linux/Android), `<crate>.dll`
(Windows) or `lib<crate>.dylib` (macOS). A standalone executable is
also possible (`rustc -O generated.rs -o game`) for tools and tests,
but a game ships the library form so the engine runtime stays in
control of the process.

## 3. The boundary: C ABI + JNI shim

The generated Rust exports a small, stable C ABI:

| Function | Meaning |
|---|---|
| `ma3d_rot_abi_version()` | ABI version (currently 1) |
| `ma3d_rot_init()` | Run the Rotlang initializer; 0 ok, 1 script error |
| `ma3d_rot_call_main(buffer, capacity)` | Call Rotlang `main()`, write its rendered result (UTF-8, NUL-terminated) into `buffer`; 0 ok, 1 script error, 2 no `main()` |
| `ma3d_rot_last_error(buffer, capacity)` | Copy the last script error text; returns bytes needed |

Status codes are the typed-error contract: script failures cross the
boundary as values (status + error text), never as Rust panics
(panics are caught at the shim) and never as Kotlin exceptions.

Next to the C ABI, the generated file carries a raw-JNI shim — no
`jni` crate, no JNA, no Panama preview API. It only uses
`NewStringUTF` from the JNIEnv function table (index 167, stable JNI
ABI) and exports two binding sets:

- `Java_dev_ma3d_rotlang_aot_AotNativeLibrary_*` for desktop JVM.
- `Java_dev_ma3d_platformandroid_AotNativeLibrary_*` for Android/ART.

## 4. Kotlin loads it

Desktop (engine runtime, Studio play mode, tests):

```kotlin
val library = when (val result = AotNativeLibrary.load("libma3d_rot_aot.so")) {
    is AotLoadResult.Ok -> result.library
    is AotLoadResult.Failed -> error(result.reason) // typed, no exception from the loader
}
library.init()                       // ma3d_rot_init
when (val main = library.callMain()) {   // ma3d_rot_call_main via JNI
    is AotCallResult.Ok -> println(main.rendered)
    is AotCallResult.Failed -> println("script error ${main.status}: ${main.error}")
}
```

`AotNativeLibrary.load` verifies the file exists, `System.load`s it
and checks `ma3d_rot_abi_version()` against the loader's expected
version before returning. `loadLibrary(name)` does the same through
`java.library.path` for bundled exports.

Android: the `.so` per ABI ships in the APK under `jniLibs/<abi>/`
(built with the Android Rust target above, typically via cargo-ndk
in CI), and `dev.ma3d.platformandroid.AotNativeLibrary.loadLibrary`
binds it through ART's JNI with the same status protocol. The
GameActivity host calls `init()` once and `callMainEncoded()` (or the
game's entry points as the host API grows) from the game thread.

## 5. Runtime rules

- **Single-threaded**: generated globals are `thread_local!`. Call
  from one thread (the game thread); other threads see their own
  globals.
- **Re-init**: `ma3d_rot_init` may run again; globals are overwritten
  (used by tests and by restart flows).
- **One game library per process**: JNI binding is per class, so a
  process loads one AOT game library — which is how exports ship.
- **Rendering**: results cross as rendered text, the same rendering
  the VM prints, so VM and AOT outputs compare byte for byte in the
  conformance tests.
- **Verification**: `AotNativeLibraryTest` compiles a `.rot` program
  to a cdylib with the system `rustc`, loads it from Kotlin, calls
  `init`/`callMain` and checks the result against the VM, including
  the script-error and re-init paths. CI build jobs install Rust and
  run it for real on Linux, Windows and macOS.

## Why Rust, why this shape

Rust gives memory safety without a GC in the hot path (Emanuel's
decision over C), `cdylib` gives one artifact shape for every
platform, and the raw-JNI shim avoids a crate dependency while
covering both desktop JVM and Android with the same generated
source. If richer marshaling is ever needed (host calls from AOT
code back into the engine), it grows on this same boundary: more
exports, same loader, same typed-status contract.

## 6. Host functions in AOT (the bridge)

Host functions are not compiled into Rust — they are engine code
(input, ECS, audio, net, UI: the 237-function host API), so native
game code calls back into Kotlin:

1. **Export time**: the toolchain declares the host table
   (`AotOptions.hostFunctions`, normally every signature in the
   engine registry). Codegen sorts it by name, assigns stable ids,
   and compiles each Rotlang host call to `rot_host_call(id, args)`
   in the generated Rust. The table is baked into the library as
   `ROT_HOST_NAMES` and reported in `AotOutput.hostFunctions`.
2. **Load time**: Kotlin registers one callback for the whole table
   — `AotNativeLibrary.registerHost(registry)` on desktop, the
   Android twin's `registerHost(dispatch)` wired to
   `AotHostBridge.dispatch`. Underneath, the JNI shim registers a
   trampoline via `ma3d_rot_register_host(callback, user_data)`,
   the C ABI entry point non-JVM hosts use directly. Register
   before `init()` when the initializer calls host functions.
3. **Call time**: native code marshals arguments as typed tagged
   JSON (`{"t":"Int","v":42}`, Float as decimal string so NaN and
   infinities survive, List/Map recursive; Function values cannot
   cross and are a typed error), invokes the callback, and Kotlin
   decodes, runs the real `HostRegistry` implementation with the
   same arity/type checks as the VM, and replies
   `{"ok":tagged}` or `{"error":message}`. A host error becomes a
   thrown Rotlang error in native code — the same observable
   behavior as under the VM. Calling a host function with no
   callback registered is likewise a typed thrown error naming the
   function, never a crash.

One callback for the whole table keeps the ABI stable as the host
API grows: new host functions are new ids, not new exports. The
callback runs synchronously on the calling (game) thread; hosts
must not call back into the same AOT library from inside a host
function. Verification: `AotNativeLibraryTest` compiles a `.rot`
program using mock input/ECS/audio hosts to a cdylib, registers
the mock registry from Kotlin, and checks the native result and
the exact host call sequence against the VM; `AotHostBridgeTest`
covers the marshaling and dispatch errors.

## Planning an export: `ma3d export-plan`

Before paying for rustc, CI can assert the whole plan:

```sh
ma3d export-plan [project-dir] [--target host|linux|windows|macos]
```

It writes nothing and compiles nothing. It reports the entry file
and entry kind (`scene game` for games, `fun main` for tools and
standalone binaries), the crate name, the Rust target triple, the
native library file name for that target, script census and a
host-call census (which host functions the game actually calls,
the same table the export bakes in as `ROT_HOST_NAMES`). A project
with no declared entry fails the plan with exit code 1, so a broken
export is caught in the cheap CI stage, not the rustc stage. The
real export remains `ma3d export`, and `ma3d export --verify <dir>`
re-hashes a finished export against its report.
