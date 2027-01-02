# Referencia del Ma3d Toolchain

El Ma3d Toolchain es la línea de comandos que Ma3d Studio maneja.
Toda operación que Studio ofrece para un proyecto está disponible
sin interfaz acá, con el mismo comportamiento, para que terminales
y CI nunca sean un camino de segunda. Esta es la referencia;
`ma3d help <comando>` imprime la misma información desde el binario,
y los completions de shell se generan de esa misma tabla
(`ma3d completions <shell>`), así los tres nunca se desincronizan.

> La documentación principal es en inglés (`docs/toolchain.md`); el
> español es traducción de primera clase, no un resumen.

## El modelo de proyecto en un párrafo

Un proyecto es un directorio con `ma3d.rot` — un DSL declarativo en
Rotlang, validado por esquema, con nombre, punto de entrada,
targets, ventana, render, física, assets y dependencias — más
`ma3d.lock`, el lockfile generado que fija versiones de
dependencias (nunca se edita a mano; `ma3d lock` lo regenera). La
lógica del juego vive en scripts `.rot` bajo `scripts/`; los assets
viven en formatos abiertos (glTF/PNG/OGG/WAV/TTF) bajo `assets/` y
el toolchain los cocina al formato runtime de Ma3d. Un juego no
necesita `main()`: entra por la declaración `scene game`, con la
clave `main` de `ma3d.rot` apuntando al archivo principal.
`fun main()` queda para programas sueltos, herramientas, tests y
la entrada del export AOT. `ma3d verify` chequea exactamente esa
regla de entrada.

## Comandos de todos los días

| Comando | Qué hace |
| --- | --- |
| `ma3d new <nombre> [--template empty\|2d\|3d] [--force]` | Crea un proyecto completo y chequeable |
| `ma3d templates [id]` | Lista templates, o muestra los archivos de uno |
| `ma3d check [dir] [--strict]` | Valida layout/descriptor/manifiesto y compila cada script |
| `ma3d run [dir] [--frames N] [--dt S]` | Corre la entrada, opcionalmente pasos fijos sin ventana |
| `ma3d run archivo.rot [fn]` | Corre un script Rotlang suelto |
| `ma3d cook [dir] [--clean]` | `cooked/manifest.txt` + `cooked/package.ma3dpak` deterministas |
| `ma3d build [dir] [--output <dir>] [--strict]` | Check + cook + paquete distribuible + reporte |
| `ma3d clean [dir]` | Borra salidas `cooked/` y `build/` |
| `ma3d info [dir]` | Nombre, entrada y conteos de scripts/assets/tests |
| `ma3d lock [dir]` | Genera `ma3d.lock` fijando dependencias de `ma3d.rot` |
| `ma3d migrate [dir]` | Migra/genera `ma3d.rot` al esquema actual |

Sin argumento de directorio, el proyecto se descubre subiendo desde
el directorio actual, como `git`. Un argumento `.rot` en
`run`/`check` apunta a ese script suelto en vez del proyecto.

Cooks y builds son deterministas: los inventarios ordenan por ruta
relativa al proyecto, no se incrustan timestamps, y el mismo árbol
produce manifiesto y paquete byte a byte idénticos, con el mismo
hash, en todo sistema operativo. Los paquetes se releen y verifican
por hash antes de reportar éxito.

## Salud, censo y la puerta de CI

| Comando | Qué hace |
| --- | --- |
| `ma3d doctor [dir]` | Salud del entorno: JDK, proyecto, Android SDK, disco, rustc |
| `ma3d audit [dir]` | Auditoría profunda: lock, entrada/scripts/tests, inventario de assets |
| `ma3d stats [dir]` | Censo: líneas, escenas, funciones, declaraciones, assets, TODOs |
| `ma3d graph [dir] [--format text\|dot\|mermaid]` | Grafo de escenas: declaradas, aristas, inalcanzables y destinos colgantes |
| `ma3d verify [dir] [--strict]` | La puerta de CI en un comando (abajo) |
| `ma3d inspect <asset>` | Vista del cocinero sobre un asset (Ogg/EXR/KTX2/paquete firmado) |
| `ma3d bundle verify <bundle.zip>` | Verificación de bundles de export determinista |

`ma3d verify` es el comando que CI debería correr. En una pasada
chequea:

1. Validez de layout y descriptor (los diagnósticos de `check`).
2. La regla de entrada: `scene game` declarada, o `fun main()` para
   herramientas/tests. Ninguna de las dos es error.
3. Presencia de `ma3d.lock` (advertencia; `--strict` la hace fallar).
4. Lint de determinismo: los scripts de gameplay no leen reloj de
   pared (`currentTimeMillis`, `nanoTime`) ni aleatoriedad sin
   semilla (`random()`, `Math.random`, `Random(...)`). Los streams
   con semilla (`rngRange(..., "ai")`) y el reloj de pasos fijos son
   el contrato que hace posibles replays y rollback netcode.
5. Grafo de escenas sano: todo destino de
   `sceneGo`/`scenePush`/`sceneEnter` es una escena declarada.
6. Existen tests Rotlang bajo `tests/` (testing de primera clase).

`ma3d graph --format dot` emite Graphviz y `--format mermaid`
emite un flowchart Mermaid (destinos colgantes en rojo punteado),
para que Studio, CI y docs dibujen el grafo sin un segundo parser.

## Export y AOT

| Comando | Qué hace |
| --- | --- |
| `ma3d export-plan [dir] [--target host\|linux\|windows\|macos]` | Dry run: crate, triple de Rust, nombre de librería, tipo de entrada, censo de host calls |
| `ma3d export [dir\|archivo.rot] [--target ...] [--emit-only]` | Rotlang → Rust → librería nativa (`.so`/`.dll`/`.dylib`) + header C + reporte |
| `ma3d export --verify <dir>` | Re-hashea un export contra su reporte |

En desarrollo Rotlang corre como bytecode en la VM con hot reload;
el export estándar viaja como bytecode optimizado; el export AOT es
la vía de máximo rendimiento: Rotlang compila a Rust, rustc compila
eso a librería nativa, y el runtime Kotlin la carga por la ABI C +
shim JNI. Los errores cruzan como valores de estado tipados, nunca
panics ni excepciones. `export-plan` afirma todo ese plan en CI
antes de pagar rustc: no escribe nada y falla si no hay entrada
declarada (`scene game` / `fun main`). El camino completo está en
`docs/aot-pipeline.md` (y `docs/es/pipeline-aot.md`), y el reparto
núcleo Rust / orquestación Kotlin en `docs/native-core.md`
(`docs/es/nucleo-nativo.md`).

Si falta rustc es el diagnóstico `E602` con guía de instalación; el
crate se genera igual. Los targets cruzados necesitan
`rustup target add <triple>` antes. El toolchain nunca empaqueta ni
descarga un compilador.

## Paquetes y registro

| Comando | Qué hace |
| --- | --- |
| `ma3d registry search <consulta> --index <archivo>` | Busca en un índice de registro |
| `ma3d registry resolve <nombre[@req]>... --index <archivo> [--lock <archivo>] [--write]` | Resuelve y opcionalmente fija en el lockfile |
| `ma3d registry info <nombre> --index <archivo>` | Versiones y dependencias de un paquete |
| `ma3d registry verify <firmado.ma3dpak> [--key <hex>]` | Verifica un paquete firmado (Ed25519) |

El registro es offline primero y basado en archivos: el registro
abierto se sirve como archivos estáticos, la resolución es
determinista y nada de esto publica a ningún lado. El runtime del
motor se publicará en Maven como `dev.ma3d:*` cuando Emanuel compre
el dominio; hasta entonces las dependencias se añaden en local.
Todavía no hay tienda paga: registro abierto primero, tienda
después.

## Herramientas Rotlang y LSP

`ma3d rot <cmd>` agrupa las herramientas del lenguaje; varias
también funcionan en el nivel superior:

- `run` / `check` — ejecutar o compilar un script.
- `fmt` — el formateador (idempotente, emite sintaxis primaria).
- `test` — tests Rotlang, de primera clase en el lenguaje.
- `docs` / `examples` — docs de API generadas y biblioteca de ejemplos.
- `repl`, `disasm`, `transpile` — herramientas interactivas y de inspección.
- `lsp` — el servidor de lenguaje Rotlang por stdio: sync
  incremental, diagnósticos, completado, hover, definición,
  referencias, renombrado, formato, símbolos, tokens semánticos,
  inlay hints. Los logs van a stderr o `--log-file`, nunca stdout.
  Cualquier editor puede manejarlo; Studio e IDEs JetBrains son los
  clientes de referencia.

## Completions de shell

```sh
ma3d completions bash > ~/.local/share/bash-completion/completions/ma3d
ma3d completions zsh  > "${fpath[1]}/_ma3d"
ma3d completions fish > ~/.config/fish/completions/ma3d.fish
ma3d completions powershell >> $PROFILE
ma3d completions elvish > ~/.config/elvish/lib/ma3d.elv
```

Los completions se generan de la misma tabla de comandos que
`ma3d help`, con el resumen de cada comando, así son correctos por
construcción para la versión del toolchain que los generó.

## Contratos

- **Códigos de salida** estables: `0` ok, `1` problema encontrado,
  `2` error de uso. CI puede ramificar sobre ellos.
- **`--json`** en cualquier posición cambia a salida legible por
  máquina: exactamente un objeto JSON en una línea de stdout, con
  `command`, `ok`, `exitCode` y campos por comando. Los diagnósticos
  llevan códigos estables (`E1xx` layout, `E2xx` descriptor, `E3xx`
  scripts, `E4xx` paquete, `Wxxx` advertencias). Studio y CI parsean
  esto; los humanos reciben prosa.
- **Cero telemetría** (ADR-0027): ningún comando llama a casa,
  nunca. Los diagnósticos son archivos locales que el usuario puede
  elegir compartir.
- **Determinismo**: mismo árbol, mismos bytes, mismo hash — cooks,
  builds, resolución de registro, semillas de fuzzing y la puerta
  verify.
- **Apache-2.0** para motor, Rotlang, Studio y toolchain, sin
  regalías para juegos comerciales. El nombre y la marca Ma3d
  (identidad D2: minimalista blanco sobre negro, tipografía 3D
  extruida) son de Emanuel; ver `docs/brand.md`.

## Empaquetado

```sh
./gradlew :cli:installDist   # build/install/ma3d/bin/ma3d (+ .bat)
./gradlew :cli:distZip       # zip de distribución ma3d-toolchain
./gradlew :cli:distTar       # tar de distribución ma3d-toolchain
```

La distribución es el lanzador `ma3d` más los jars de runtime y el
README del CLI. Necesita un JDK 21 en la máquina destino
(`ma3d doctor` lo verifica) y nada más.

## Solución de problemas

- **`ma3d doctor` primero.** Reporta JDK, layout del proyecto,
  Android SDK, disco y rustc con los mismos códigos de diagnóstico
  que ve CI; la mayoría de las diferencias "en mi máquina funciona"
  se ven ahí.
- **Código de salida 1 vs 2.** `1` significa que el
  proyecto/toolchain encontró un problema (leé el código: `E1xx`
  layout, `E2xx` descriptor, `E3xx` scripts, `E4xx` paquete, `E602`
  falta rustc); `2` significa que la línea de comandos está mal —
  `ma3d help <comando>` imprime el uso exacto, y los comandos
  desconocidos sugieren el más parecido.
- **Verify falla por determinismo.** Un script de gameplay leyó
  reloj de pared o aleatoriedad sin semilla. Reemplazalo por el
  reloj de pasos fijos (`dt`, contadores de tick) y streams RNG con
  semilla (`rngRange(..., "ai")`); replays y rollback dependen de
  eso.
- **Verify falla por entrada.** Declarar `scene game` en el archivo
  principal (`main` en `ma3d.rot`) para un juego, o `fun main()`
  para herramienta/test. `ma3d export-plan` muestra qué entrada ve
  un export.
- **Graph muestra escenas colgantes.** Un destino
  `sceneGo`/`scenePush` no tiene declaración `scene`;
  `--format mermaid` los dibuja en rojo punteado. Las escenas
  inalcanzables son advertencias en texto, no fallas.
- **Export dice E602.** Falta rustc o el target cruzado no está
  instalado; el crate se genera igual. Instalá Rust vía rustup y
  `rustup target add <triple>` para targets cruzados. El toolchain
  nunca descarga un compilador por vos.
- **Deriva del lockfile.** `ma3d.lock` es generado; si `ma3d audit`
  lo reporta viejo, corré `ma3d lock` y commiteá el resultado.
  Nunca lo edites a mano.
- **Nada llama a casa.** Si un comando parece colgado en red, no es
  Ma3d: no hay telemetría, ni chequeo de actualizaciones, ni llamada
  a registro hospedado en el toolchain. Revisá contención local de
  disco/lock (otro proceso Gradle/toolchain).

## Comandos de calidad de la oleada 9

`ma3d lint` (L9xx), `ma3d deps` (grafo de scripts, ciclos fallan),
`ma3d i18n` (cobertura tr(en, es)), `ma3d a11y` (piso 12px, hooks
de ajustes), `ma3d add-scene <nombre>` (plantilla D2, sin
sobrescribir) y `ma3d release` (verify + lint + i18n + a11y +
lockfile en un veredicto — la puerta de CI antes de un build de
tienda). Todos offline, deterministas y limpios con `--json`. Ver
[Oleada 9](oleada9.md).
