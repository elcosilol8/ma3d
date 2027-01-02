# Documentación de Ma3d

El inglés es el idioma principal de la documentación; el español es
de primera clase — cada guía de abajo existe en ambos, como
traducción completa, no resumen. Empezá por primeros pasos, después
la referencia del toolchain; leé los límites honestos antes de creer
cualquier cosa.

## Guías

| Español | English | Qué cubre |
|---|---|---|
| [Primeros pasos](primeros-pasos.md) | [Getting started](../getting-started.md) | Buildear, correr las insignias, crear un proyecto |
| [Toolchain](toolchain.md) | [Toolchain reference](../toolchain.md) | Cada comando `ma3d`, puerta verify, completions |
| [Insignias](insignias.md) | [Flagship games](../flagships.md) | Emberfall, insignia 2D, Shardhold, Rotfall |
| [Guía Rotlang](guia-rotlang.md) | [Rotlang guide](../rotlang-guide.md) | Lenguaje, cobertura stdlib, puntos de entrada |
| [Manual del editor](manual-editor.md) | [Editor manual](../editor-manual.md) | Modelo de sesión Studio, escenas, modo play |
| [Núcleo nativo](nucleo-nativo.md) | [Native core](../native-core.md) | Núcleo Rust / orquestación Kotlin (ADR-0044) |
| [Pipeline AOT](pipeline-aot.md) | [AOT pipeline](../aot-pipeline.md) | Rotlang → Rust → librería nativa |
| [Distribución](distribucion.md) | [Distribution](../distribution.md) | Runtime Maven, toolchain, export de juego |
| [Dependencias](dependencias.md) | [Dependencies](../dependencies.md) | Cada dependencia externa y su licencia |
| [Marca](marca.md) | [Brand](../brand.md) | Identidad D2: blanco sobre negro, tipografía extruida |
| [Modelo de amenazas](modelo-amenazas.md) | [Threat model](../threat-model.md) | Sandbox, importadores, paquetes firmados |
| [Límites honestos](limites-honestos.md) | [Honest limits](../honest-limits.md) | Qué no hace Ma3d todavía, por oleada |
| [Notas de migración](notas-migracion.md) | [Migration notes](../migration-notes.md) | Cambios de contrato entre fases y oleadas |

## Decisiones

Los registros de decisión de arquitectura viven en
[`../adr/`](../adr/), numerados en el orden en que Emanuel los
decidió. Los que sostienen todo:

- ADR-0008 — Gameplay Rotlang primero: un solo camino de autoría.
- ADR-0009 — Visión de producto: Studio + Toolchain, competir con Godot.
- ADR-0011 — Archivo de proyecto declarativo `ma3d.rot` + `ma3d.lock`.
- ADR-0014/0015/0016 — 2D y 3D de primera clase, orden de
  plataformas, ECS bajo escenas amigables.
- ADR-0021/0023/0027 — Sin mods oficiales, sin IA en Studio, cero
  telemetría sin excepción.
- ADR-0029/0030/0033 — Resultados tipados, corrutinas estructuradas
  + jobs deterministas, determinismo y replays.
- ADR-0042 — Toolchain, plugin Gradle, LSP, export AOT.
- ADR-0043 — Identidad visual D2.
- ADR-0044 — Núcleo nativo Rust, orquestación Kotlin.

## Reglas que siguen los docs

- Los números son reales y verificados (líneas, tests, puertas),
  reportados por lenguaje, nunca rellenados hacia el sobre de 700k
  — que es un primer presupuesto, no un techo.
- Un límite declarado es aceptable; uno oculto no. Los límites viven
  en límites honestos, actualizados cada oleada.
- Los espejos en español se actualizan en la misma oleada que el
  original en inglés. Si encontrás uno viejo, es un bug.
- La licencia es Apache-2.0 para motor, Rotlang, Studio y
  toolchain; el nombre y la marca Ma3d son de Emanuel.
