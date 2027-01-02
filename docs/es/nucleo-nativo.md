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

## Por qué Rust, por qué Kotlin queda

El reparto sigue al trabajo, no a la moda. El núcleo caliente es
código numérico denso, sensible a caché y determinista — iteración
de arquetipos, broadphase/narrowphase, robo de jobs, DSP, codecs —
donde Rust da velocidad nativa con seguridad de memoria y sin
pausas de GC, y donde el export AOT ya compila Rotlang a Rust, así
un solo lenguaje nativo sirve para ambos. Kotlin se queda con todo
lo que gana del ecosistema JVM y la iteración rápida: Studio (UI
Compose), el toolchain, el plugin Gradle, el LSP y la superficie de
API host que llama el código de juego. El desarrollador nunca elige
entre ellos: la lógica de juego es Rotlang, punto — no hay segundo
camino de extensiones, ni API de plugins C++, ni gameplay en Kotlin.

## El contrato de frontera

- **Por lotes, nunca por entidad.** Los cruces JNI ocurren por frame
  o por lote de jobs (un paso de física entero, una draw list
  entera, un bloque de audio entero). Un cruce por entidad se comería
  la ganancia en marshaling.
- **Una tabla de callbacks.** Las host functions son ids en una tabla
  estable (`ROT_HOST_NAMES`), compartida por la VM, la librería AOT
  y el núcleo nativo; funciones host nuevas son ids nuevos, no
  exports nuevos.
- **Solo errores tipados.** Cruzan códigos de estado más texto de
  último error; un panic Rust es un bug, atrapado en la frontera y
  reportado como falla tipada, nunca desenrollado dentro de la JVM.
- **El determinismo es la vara de equivalencia.** Simulación de
  pasos fijos, streams RNG con semilla y orden de iteración
  determinista deben producir hashes de estado idénticos en la
  referencia Kotlin y el núcleo Rust; los vectores compartidos de
  `native/equivalence/` son el contrato, corridos en CI en cada OS.
- **El fallback es una función.** Una librería nativa ausente o
  incompatible degrada a Kotlin puro con razón tipada registrada
  (`ma3d doctor` reporta qué núcleo está activo). Publicar nunca
  depende de que el `.so` cargue.

## Orden de carriles y estado actual

Los carriles migran en orden de dependencia — ECS + jobs primero
(todo lo demás se apoya en ellos), física 2D determinista después,
renderer último (tiene la mayor superficie de plataforma). La oleada
7 entregó el workspace Cargo (9 crates, solo std), la ABI C + shim
JNI crudo, bindings Kotlin y vectores de equivalencia; las
implementaciones Kotlin siguen siendo default y referencia hasta que
las puertas de equivalencia y benchmark de cada carril pasen. Los
límites declarados (velocidad de física densa, Android en
dispositivo real, comportamiento en GPU real) viven en
`docs/es/limites-honestos.md`.
