# Primeros pasos con Ma3d

Ma3d es un motor de juegos tipo Unreal-lite en Kotlin, determinista desde
el diseño, con su propio lenguaje: **Rotlang**. Toda la lógica de un juego
se escribe en Rotlang; Kotlin es el motor y el toolchain. Esta guía
compila el motor, corre los samples y crea un primer proyecto.

> La documentación principal es en inglés (`docs/`); el español es
> traducción de primera clase de las guías principales.

## Requisitos

- JDK 21. Si falta, los scripts bajan un Temurin JDK 21 y Gradle 8.14.3
  fijados a nivel usuario en `../toolchains`, verificando SHA-256
  oficiales. Nada se instala a nivel sistema.
- No hace falta GPU: el renderer de referencia es PBR por software,
  determinista. El backend GPU real usa LWJGL (OpenGL/Vulkan) y se
  verifica en CI con lavapipe/llvmpipe.
- Android usa AndroidX Jetpack GameActivity y se verifica en emulador
  de CI; el dispositivo real todavía no está verificado (ver
  `docs/honest-limits.md`).

## Compilar y testear

```bash
./tools/build.sh        # chequeo de estilo + assemble de todos los módulos
./tools/test.sh         # tests unitarios, de contrato, golden y conformance
./tools/ci-local.sh     # etapas de CI locales + determinismo + conteo
python3 tools/count-lines.py
./tools/quality.sh      # ktlint + detekt
```

## Correr los samples

```bash
./tools/run-sample.sh --seed 42 --ticks 600   # hello-engine, imprime stateHash
```

Los juegos insignia viven en `samples/`: Emberfall (RPG cooperativo,
Acto III la Profundidad Jurada) y Shardhold/Rotfall en
`samples/arena-game`, y la insignia 2D (cuarenta niveles de campaña
en diez mundos más Puzzle Endless) en `samples/puzzle-game`, con
replay/ghost y guardado versionado. Ver `docs/es/insignias.md`.

## Crear un proyecto

```bash
./gradlew :cli:run --args="new my-game"
./gradlew :cli:run --args="check my-game"
./gradlew :cli:run --args="cook my-game"
```

Un proyecto es un directorio con `ma3d.rot` (DSL declarativo validado
por esquema: nombre, entrada, targets, ventana, render, física, assets,
dependencias), `ma3d.lock` generado, fuentes Rotlang y assets en
formatos abiertos (glTF/PNG/OGG/WAV/TTF) que el toolchain cocina a
formato propio por plataforma. Un juego entra por `scene game`
(`main` en `ma3d.rot` apunta al archivo principal); `fun main()` es
opcional, para herramientas, tests y AOT. La referencia completa de
comandos es `docs/es/toolchain.md`; `ma3d verify` es la puerta de CI
y `ma3d completions <shell>` instala completions de shell. El núcleo
duro es Rust con Kotlin orquestando (ADR-0044, `docs/es/nucleo-nativo.md`)
y la identidad visual es D2: blanco mate extruido sobre negro.

## Dónde vive cada cosa

- Motor: `math`, `ecs`, `core`, `render`, `render-pbr`, `gpu-lwjgl`,
  `physics`, `assets`, `content`, `gameplay`, `audio`, `net`,
  `animation`, `kmp-core`, `platform-jvm`, `platform-android`,
  `android-app`.
- Rotlang: `rotlang` (host API), `rotlang-vm` (lexer/parser/checker/VM,
  AOT a Rust), `rotlang-stdlib`.
- Studio: `editor` (modelo de sesión/comandos), `editor-gui` (Compose,
  solo UI del editor; el viewport del juego es GPU directo).
- Transversal: `bench`, `cli`, `i18n`, `a11y`, `testkit`, `build-logic`
  (plugin Gradle `dev.ma3d`). Sin telemetría, sin excepción (ADR-0027).
- Decisiones: `docs/adr/`. Límites honestos: `docs/honest-limits.md`.

## Licencia

Apache-2.0 para todo: motor, Rotlang, Studio y toolchain, sin regalías
para juegos comerciales. La marca Ma3d es de Emanuel.
