# Núcleo nativo de Ma3d (Rust)

Decisión (Emanuel, 2027-01-01, ADR-0044): la parte difícil y
caliente del motor se escribe directa en Rust; Kotlin orquesta
encima; Rotlang sigue siendo el único camino para crear juegos.

## Qué vive dónde

- **Rust (`native/`)**: ECS por arquetipos, física 2D/3D, sistema
  de jobs, núcleo de render (draw list, culling, clustered),
  audio DSP, red de bajo nivel, codecs/compresión. Nueve crates,
  solo std, cero dependencias externas.
- **Kotlin**: Ma3d Studio, toolchain, plugin de Gradle, LSP de
  Rotlang, editor, host API y la carga del núcleo vía JNI
  (módulo `:native-core`, bindings en `native/kotlin-bindings/`).
- **Rotlang**: toda la lógica del juego. Las host functions llegan
  al núcleo Rust por el mismo puente que ya usa el export AOT.

## Reglas de migración

1. Un carril por vez, detrás de la **misma interfaz Kotlin**.
2. **Equivalencia primero**: los vectores compartidos de
   `native/equivalence/` deben coincidir bit a bit (o dentro de la
   tolerancia float declarada) entre la referencia Kotlin y la
   implementación Rust antes de cambiar cualquier default.
3. La implementación Kotlin queda como fallback: si la librería
   nativa no carga, el motor corre Kotlin puro y registra la razón
   tipada. Nunca crashea por un `.so` ausente.
4. Los errores cruzan la frontera como estado tipado + texto,
   nunca panics ni excepciones Kotlin.
5. Benchmarks honestos: best-of-N en la máquina que los corrió,
   con checksum, etiquetados VM compartida/CI cuando aplica.

## Build

```sh
cargo test --workspace --manifest-path native/Cargo.toml
cargo build --release -p ma3d-native --manifest-path native/Cargo.toml
# Android (CI): cargo ndk -t arm64-v8a -o native/jniLibs build --release
```

CI corre fmt/clippy/tests en Ubuntu, Windows y macOS, buildea las
ABI de Android y carga la librería desde los bindings Kotlin como
test JNI de ida y vuelta.
