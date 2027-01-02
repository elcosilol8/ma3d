# Oleada 9 — la Corte de ceniza

La oleada 9 es la oleada de la corte: una capa política — la Corte
de ceniza, sus edictos, favor, duelos, asedios y coronas — llega a
todos los insignias a la vez, en Rotlang, con el toolchain, el
testkit y el bench sumando las puertas de calidad que la mantienen
honesta. La identidad sigue siendo D2: blanco sobre negro,
tipografía mate, un acento. Espejo en inglés: [Wave 9](../wave9.md).

## Emberfall — Acto IV, la Corte de ceniza

El Acto III fue la promesa; el Acto IV es quien la cobra. Cuando
las cuatro reliquias sujetan y un eco del Señor de las brasas
cayó, la Corte puede llegar (`openAct4`, o quinta pestaña del
inventario, tecla `1`). Todo vive en `emberfall.rot`; Kotlin solo
reporta globales.

- **Seis edictos** — Diezmo, Vigilia, Cacería, Misericordia,
  Silencio, Alba. Como los juramentos, cada uno es un favor de la
  mano de un precio: la Cacería sube el daño del grupo y hace que
  los enemigos peguen más; el Diezmo paga más oro y cobra cada
  alba; el Silencio alimenta el maná y apaga el cuerpo a cuerpo.
  El primer edicto es gratis; re-emitir cuesta favor.
- **Favor y rango** — Amigo de la ceniza, Voz de la corte,
  Caballero de brasa, Campeón de la corte, Regente de dos llamas.
  Muertes, contratos, duelos y asedios dan favor; diezmos cortos
  y duelos perdidos lo gastan.
- **Duelos de campeones** — llamá un campeón (pestaña corte `7`),
  ganale al reloj, cobrá. Ser Velo de Ceniza, Dama Carbón, el
  Guardián Pálido y el Heraldo de brasas rotan; la recompensa
  escala con victorias y rango.
- **El asedio** — cada tercera noche de la Corte, una cuota
  determinista con temporizador. Rompelo por oro, fragmentos y
  favor.
- **Reliquias mayores** — forjá las cuatro reliquias menores en
  poderes con nombre (armadura, daño, pociones, crítico) con
  fragmentos y oro.
- **Desafío** — pestaña corte `9` termina los edictos y la
  paciencia de la Corte. También es una respuesta; el diario lo
  dice.
- **Diario 43–54** y **guardado v7**. Los guardados viejos cargan
  con la Corte todavía viajando; la puerta del Acto IV sobrevive
  la migración.

El inventario ganó una quinta pestaña (V, luego TAB): la Corte.
Edictos con `1`–`6`, duelos con `7`, reliquias mayores con `8`,
desafío con `9`.

## Insignia 2D — trece mundos, cincuenta y dos niveles

La campaña crece de cuarenta niveles en diez mundos a **cincuenta
y dos niveles en trece mundos**:

| Mundo | Nombre | Tema |
|---|---|---|
| 11 | Corte de ceniza | D2 blanco sobre negro |
| 12 | Cielo de Rotfall | brasa de arena sobre ceniza |
| 13 | Corona de Shardhold | D2 blanco sobre negro |

Las mismas reglas de siempre: llave antes que puerta, interruptor
antes que puente, estrellas como desvíos, y cada nivel completable
por el autopiloto determinista — un nivel que no puede terminar no
se publica. Las puertas de estrellas siguen subiendo (68 → 90) y
siguen alcanzables.

La **capa de desafíos** (`PuzzleChallenges`) puntúa lo que la
campaña siempre implicó: medallas por nivel (bronce → platino),
rutas de estrellas, maestría por mundo y nota de campaña
(S/A/B/C/D). Es puntuación determinista pura sobre resultados: el
mismo resultado siempre gana la misma medalla, así replays y CI
acuerdan.

Puzzle Endless agrupa salas en los mismos trece mundos. Las
nuevas firmas: **estandartes de la Corte** (mundo 11, favor y
escudo), **minas del cielo** (mundo 12, esquivá para desactivar)
y **fragmentos de corona** (mundo 13, el desvío más rico del
descenso). Pasado el mundo 13 el descenso repite con nivel de
profundidad. Guardado v6; los v5 migran sin estandartes alzados.

## Rotfall — la Corte sobre la arena

Desde la oleada 4 (la ventana de replay registrada no se toca):

- **Estandartes de la Corte** caen en la arena; aguantá el anillo
  por favor, núcleos y una carga de escudo.
- **Minas del cielo** derivan desde la oleada 6; esquivá a través
  para desactivar por puntaje y favor, tocala lento y explota.
- **Tres edictos** en teclas `7`/`8`/`9` — Cacería, Diezmo,
  Silencio — emitidos por favor, cada uno con su precio.

Guardado v2 con el meta de la corte; los v1 cargan Corte en camino.

## Shardhold — la Corona sobre la fortaleza

- **Tres edictos** (`K` rota la oferta): Cacería (daño de torres,
  enemigos más rápidos), Diezmo (interés arriba, la Corte lo
  cobra), Vigilia (alcance arriba, disparo más lento).
- **Oleadas de asedio** cada quinta oleada desde la 10: cuota de
  muertes determinista, oro y favor extra por aguantar limpio.
- **Fragmentos de corona** caen de campeones; `O` los forja en un
  nivel de corona permanente (daño y alcance, hasta +5).

Guardado v3; los v2 cargan con la Corte todavía viajando.

## Toolchain — la capa de calidad

Seis comandos nuevos, offline y deterministas, todos con `--json`:

| Comando | Qué hace |
|---|---|
| `ma3d lint [dir] [--strict]` | Lint L9xx: largo de línea (140), espacios finales, tabs, largo de función, declaraciones duplicadas, marcadores |
| `ma3d deps [dir] [--format …]` | Grafo de dependencias entre scripts (texto/dot/mermaid); ciclos fallan |
| `ma3d i18n [dir] [--strict]` | Censo `tr(en, es)`, pares sin traducir, cobertura % |
| `ma3d a11y [dir] [--strict]` | Piso de texto 12px; hooks de destellos/texto/contraste |
| `ma3d add-scene <nombre> [dir]` | Crea `scripts/<nombre>.rot` en D2; no sobrescribe |
| `ma3d release [dir] [--strict]` | verify + lint + i18n + a11y + lockfile, un veredicto |

`ma3d release` es el comando que CI corre antes de un build de
tienda. Completado y ayuda cubren los comandos nuevos desde la
misma tabla, así no pueden desincronizarse.

## Testkit — fuzzing con estructura

- **ByteMutator** con estrategias nombradas y ponderadas (bit
  flip, byte set/add, truncar, extender, splice, diccionario,
  enteros interesantes) y diccionario Rotlang/guardados.
- **CorpusMinimizer** (ddmin): achica una entrada que falla a su
  núcleo esencial, determinista.
- **SeedCorpus**: formato de corpus hex con checksum; la
  corrupción falla fuerte en vez de fuzzear basura.
- **DifferentialTester**: dos implementaciones sobre entradas
  generadas, primera divergencia con su semilla (Kotlin vs núcleo
  Rust, VM vs AOT).
- **ReplayDivergenceFinder**: el primer tick donde dos secuencias
  de hash desacuerdan — donde empieza una investigación de desync.
- **FlakinessProbe**: N corridas, cantidad de hashes distintos.
  Determinista significa exactamente uno.
- **BudgetedFuzzer**: guiado por cobertura, presupuesto por
  iteraciones (nunca reloj), crashes con su entrada exacta.

## Bench — benchmarks como evidencia

- **ScalingAnalysis**: ajuste log-log del exponente — ¿es O(n) u
  O(n²)? — con clasificación y predicción de costo, barrido por
  el bench determinista así cada tamaño también chequea hash.
- **Percentiles**: p50/p90/p99/máx y jitter; puertas de cola para
  presupuestos de frame.
- **FramePacing**: hitches, frames sobre presupuesto, fps medio,
  1% low y puntaje de pacing.
- **BaselineFile**: formato de baselines con checksum; las
  ediciones a mano se detectan.
- **RegressionSuite**: veredictos de corrida completa contra
  baselines, baselines faltantes reportados (nunca aprobados en
  silencio), tabla markdown para comentarios de CI.
- **WorkloadCatalog**: las cargas de referencia nombradas como una
  suite determinista con hashes dorados.

## Guardados y migración

| Juego | Guardado | Guardados viejos |
|---|---|---|
| Emberfall | v7 | Corte viajando; la puerta sobrevive |
| Puzzle Endless | v6 | sin estandartes/coronas |
| Rotfall | v2 | Corte en camino |
| Shardhold | v3 | Corte viajando |

La migración es por presencia de claves, como siempre: las claves
nuevas tienen defaults, los guardados viejos cargan como un grupo
nuevo pero progresado.

## Límites honestos de esta oleada

- La Corte es una capa política, no un mapa nuevo: la geometría de
  la mazmorra de Emberfall no cambia, y el Acto IV no mueve el eje
  de escala `act`.
- Los campeones de duelo reusan el cuerpo del Guardián; un rig de
  campeón propio es trabajo futuro.
- `ma3d lint` es estructural, no semántico: no chequea tipos (eso
  es `ma3d check`) y su regla de largo de función es un
  presupuesto, no una ley.
- La cobertura del fuzzer con presupuesto la aporta quien llama;
  el motor todavía no instrumenta cobertura de bytecode Rotlang
  para él.
