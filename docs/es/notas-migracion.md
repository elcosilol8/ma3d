# Notas de migración

> La documentación principal es en inglés
> (`docs/migration-notes.md`); el español es traducción de primera
> clase, no un resumen.

## Fase 0 -> Fases 1-7 (2026-12-30)

- Ningún contrato público de Fase 0 se rompió: math, ECS `World`,
  escena, envío de render, assets, API host Rotlang, comandos del
  editor y testkit mantienen sus firmas. La capacidad nueva llegó
  como módulos nuevos (`render-pbr`, `physics`, `rotlang-vm`,
  `platform-jvm`, `audio`, `net`, `content`, `gameplay`,
  `animation`, `cli`, `bench`, `i18n`, `a11y`, `telemetry`,
  `rotlang-stdlib`, `platform-android`) y APIs aditivas
  (`ArchetypeWorld`, jobs deterministas, sesión/codec/prefabs del
  editor).
- `Lexer.kt` originalmente contenía dos bytes NUL crudos en
  literales char; ahora se escriben como el escape unicode
  equivalente. Sin cambio de comportamiento.
- Archivos de escena: formato `ma3d-scene 1` (nombre, jerarquía,
  transform local, referencia a entidad). Las versiones futuras
  deben seguir leyendo v1; el codec rechaza versiones futuras
  desconocidas explícitamente.
- Los scripts Rotlang escritos contra el subconjunto Fase 1 siguen
  corriendo; el checker es más estricto que un lenguaje dinámico por
  diseño (nombres no declarados, asignación inmutable, aridad y
  tipos de retorno son errores de compilación).

## Áreas conocidas de riesgo de ruptura

- La conversión KMP/Android (ADR-0004) moverá código de plataforma
  tras expect/actual o interfaces; los módulos de lógica se
  escribieron estilo-common para que sea mecánico, pero no se hizo
  ni verificó todavía en ese momento.
- Un backend GPU futuro se sentará tras el contrato de draw list
  existente; el renderer PBR por software es referencia, no el
  camino de envío.

## Oleada 5: módulo telemetry eliminado (ADR-0027)

- El módulo `telemetry` (eventos con consentimiento de las fases
  tempranas) se borra, junto a su entrada en
  `settings.gradle.kts` y su descripción Maven. Cero telemetría
  significa que el camino de código no existe: nada en Studio, el
  toolchain o el runtime envía analítica, y no hay opt-in que
  activar. Los diagnósticos locales quedan locales (`ma3d doctor`,
  diagnósticos estructurados de check, el `--log-file` del LSP,
  reportes de export) y se comparten solo cuando el usuario elige
  compartirlos.
- Superficies nuevas del toolchain: `ma3d export` (AOT Rotlang ->
  Rust -> librería nativa), `ma3d lsp` (servidor de lenguaje Rotlang
  por stdio) y el plugin Gradle `dev.ma3d` para proyectos de juego.
  Ver `docs/adr/0042-toolchain-plugin-lsp-export.md`.

## Oleadas 6-8: núcleo nativo, regla de entrada, versiones de guardado

- **Núcleo nativo (ADR-0044, oleada 7)**: el núcleo duro migra a
  Rust por carriles detrás de las mismas interfaces Kotlin, con
  tests de equivalencia antes de que cambie cualquier default.
  Ningún contrato público Kotlin se rompió; `:native-core` carga la
  librería Rust vía ABI C + JNI y cae a la referencia Kotlin pura
  cuando la librería nativa falta. Rotlang sigue siendo el único
  camino de autoría; las host functions llaman al núcleo Rust por
  lotes, nunca por entidad.
- **Regla de entrada (2027-01-01)**: un juego entra por
  `scene game` con `main` en `ma3d.rot` apuntando al archivo
  principal; no necesita `fun main()`, que queda para programas
  sueltos, herramientas, tests y AOT. `ma3d verify` impone la regla
  y `ma3d export-plan` reporta el tipo de entrada. Templates y
  juegos insignia ya la siguen; los scripts legacy `fn main()`
  siguen corriendo.
- **Versiones de guardado insignia (oleada 8)**: Emberfall guardado
  v6 (juramentos, forja, contratos, grietas, eco, vínculo), Puzzle
  Endless guardado v5 (meta de diez mundos), Shardhold guardado v2
  (contratos, campeones, préstamo), claves meta Rotfall sumadas sin
  bump de versión. Todo guardado viejo migra por presencia de
  claves con defaults; ningún guardado se rechaza por viejo.
- **Toolchain (oleada 8)**: `completions`, `stats`, `graph`,
  `verify`, `export-plan` y `templates` se suman al CLI, generados
  desde / chequeados contra la misma tabla de comandos que
  `ma3d help`. Códigos de salida y forma `--json` sin cambios.
- **Docs**: inglés principal, español de primera clase. La oleada 8
  sumó las referencias de toolchain e insignias en ambos idiomas y
  espejos en español de marca, manual del editor, dependencias,
  distribución, límites honestos, modelo de amenazas y estas notas.
