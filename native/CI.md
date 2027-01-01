# Proposed CI for the native core (for the coordinator)

This lane does not touch `.github/workflows`; the jobs below are
ready to paste into the existing workflow (or a new
`native.yml`) at integration. They mirror the Kotlin matrix
philosophy: real toolchains, real platforms, no mocked steps.

## Job 1: `native-test` (multi-OS)

```yaml
native-test:
  name: Native core (${{ matrix.os }})
  runs-on: ${{ matrix.os }}
  strategy:
    fail-fast: false
    matrix:
      os: [ubuntu-latest, windows-latest, macos-latest]
  steps:
    - uses: actions/checkout@v4
    - uses: dtolnay/rust-toolchain@stable
      with:
        components: clippy, rustfmt
    - uses: Swatinem/rust-cache@v2
      with:
        workspaces: native
    - name: Format check
      run: cargo fmt --check --manifest-path native/Cargo.toml
    - name: Clippy (warnings are errors)
      run: cargo clippy --workspace --all-targets --manifest-path native/Cargo.toml -- -D warnings
    - name: Unit + equivalence tests
      run: cargo test --workspace --manifest-path native/Cargo.toml
    - name: Release build of the FFI library
      run: cargo build --release -p ma3d-native --manifest-path native/Cargo.toml
```

Notes: equivalence tests read `native/equivalence/*.json` via
`CARGO_MANIFEST_DIR`, so they run identically on every OS — that is
the cross-platform determinism gate (float bit-exactness included).

## Job 2: `native-android` (aarch64 + x86_64)

```yaml
native-android:
  name: Native core Android (${{ matrix.target }})
  runs-on: ubuntu-latest
  strategy:
    fail-fast: false
    matrix:
      include:
        - target: aarch64-linux-android
          abi: arm64-v8a
        - target: x86_64-linux-android
          abi: x86_64
  steps:
    - uses: actions/checkout@v4
    - uses: dtolnay/rust-toolchain@stable
      with:
        targets: ${{ matrix.target }}
    - uses: Swatinem/rust-cache@v2
      with:
        workspaces: native
    - name: Install cargo-ndk
      run: cargo install cargo-ndk --locked
    - name: Build for Android (16 KB page size ready)
      env:
        # Required for Android 15+ 16 KB page-size devices.
        RUSTFLAGS: "-C link-arg=-Wl,-z,max-page-size=16384"
      run: >
        cargo ndk -t ${{ matrix.abi }} -o native/jniLibs
        build --release -p ma3d-native --manifest-path native/Cargo.toml
    - uses: actions/upload-artifact@v4
      with:
        name: ma3d-native-android-${{ matrix.abi }}
        path: native/jniLibs
```

The Android app module then consumes `jniLibs/<abi>/libma3d_native.so`
(the coordinator wires the artifact path or a Gradle task that runs
cargo-ndk; plain CI + artifact is the no-plugin option, consistent
with the AOT evaluation in `AotFfi.kt`).

## Job 3: `native-jni-smoke` (Kotlin binding against the real .so)

Runs after the Kotlin module is wired (see
`kotlin-bindings/README.md`): build the cdylib on Ubuntu, run the
binding test that loads it via `NativeCore.load`, exercises
checksums/codecs/broadphase/biquad/physics/ECS handles and asserts
equivalence values. This is the job that catches JNI symbol
mangling or table-index mistakes; it must run on at least Linux
(desktop JVM) and, when an emulator job exists, Android x86_64.

## Job 4: `native-bench` (informational, not a gate)

```yaml
native-bench:
  name: Native core benchmarks (informational)
  runs-on: ubuntu-latest
  steps:
    - uses: actions/checkout@v4
    - uses: dtolnay/rust-toolchain@stable
    - uses: Swatinem/rust-cache@v2
      with:
        workspaces: native
    - run: cargo run --release -p ma3d-bench --manifest-path native/Cargo.toml
```

Shared-runner timings are noisy: publish them as artifacts for
trend eyeballing, never as pass/fail thresholds. Real perf gates
belong on dedicated hardware with the Kotlin implementations
benchmarked side by side.

## Caching and toolchain pinning

- `Swatinem/rust-cache` keyed on `native/Cargo.lock` (committed;
  zero dependencies today, so the lockfile is tiny and stable).
- Pin the toolchain channel in one place (`dtolnay/rust-toolchain`
  `toolchain:` input) once the coordinator chooses the version;
  `rust-version = 1.75` in the workspace is the floor.
- No `target-cpu=native` anywhere in CI or release profiles:
  shipped binaries must run across the whole matrix and float
  results must not depend on the build machine.
