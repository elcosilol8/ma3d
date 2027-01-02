# Pipeline AOT de Rotlang: `.rot` → Rust → librería nativa → Kotlin

El export AOT es el camino de máximo rendimiento para un juego
terminado. En desarrollo, Rotlang corre como bytecode en la VM con
hot reload; el export estándar lleva bytecode optimizado; el export
AOT compila el Rotlang del juego a Rust y después a una librería
nativa que el motor carga en runtime. Este es el camino completo.

## 1. `.rot` → Rust

`ma3d export --aot` corre el backend AOT y escribe `generated.rs`
(runtime Rotlang chico + programa transpilado + shim C ABI + shim
JNI, un solo archivo, solo depende de `std`), `Cargo.toml` con
`crate-type = ["cdylib", "staticlib", "rlib"]`, el header C
`ma3d_rot_aot.h` y un `EXPORT.md` con los comandos exactos. Lo que
está fuera del subconjunto AOT (por ejemplo corrutinas `suspend`) se
rechaza al exportar con un diagnóstico, nunca se compila mal en
silencio.

## 2. Rust → `.so` / `.dll` / `.dylib`

```sh
rustc --edition=2021 -O --crate-type cdylib generated.rs -o libma3d_rot_aot.so
# o con Cargo, para cross-compilar en CI:
cargo build --release --target aarch64-linux-android
```

El artefacto es `lib<crate>.so` (Linux/Android), `<crate>.dll`
(Windows) o `lib<crate>.dylib` (macOS).

## 3. La frontera: C ABI + shim JNI

El Rust generado exporta `ma3d_rot_abi_version`, `ma3d_rot_init`,
`ma3d_rot_call_main(buffer, capacity)` y
`ma3d_rot_last_error(buffer, capacity)`. Códigos de estado: 0 ok,
1 error de script (texto vía `ma3d_rot_last_error`), 2 no hay
`main()`. Los errores cruzan como valores tipados, nunca como
panics de Rust ni excepciones de Kotlin.

Al lado del C ABI va un shim JNI crudo — sin crate `jni`, sin JNA,
sin Panama — que solo usa `NewStringUTF` de la tabla JNIEnv (índice
167, ABI JNI estable) y exporta bindings para el loader desktop
(`dev.ma3d.rotlang.aot.AotNativeLibrary`) y para Android
(`dev.ma3d.platformandroid.AotNativeLibrary`).

## 4. Kotlin lo carga

En desktop, `AotNativeLibrary.load(path)` verifica el archivo, hace
`System.load`, chequea la versión de ABI y devuelve un resultado
tipado; después `init()` corre el inicializador y `callMain()`
llama al `main()` de Rotlang y devuelve el resultado renderizado o
el error tipado. En Android, el `.so` por ABI viaja en el APK en
`jniLibs/<abi>/` y `loadLibrary` lo vincula por el JNI de ART, con
el mismo protocolo de estados.

## 5. Reglas de runtime

Un solo hilo (globales `thread_local!` en el Rust generado), una
librería de juego por proceso, re-init permitido (sobrescribe
globales) y resultados renderizados igual que en la VM, para que
VM y AOT se comparen byte a byte. El test
`AotNativeLibraryTest` compila un `.rot` a cdylib con `rustc`, lo
carga desde Kotlin, llama `init`/`callMain` y verifica el resultado
contra la VM; en CI corre de verdad en Linux, Windows y macOS.

## 6. Host functions en AOT (el puente)

Las host functions no se compilan a Rust: son código del motor
(input, ECS, audio, red, UI: la API host de 237 funciones), así que
el código nativo llama de vuelta a Kotlin. Al exportar, la
toolchain declara la tabla host (`AotOptions.hostFunctions`),
codegen la ordena por nombre, asigna ids estables y compila cada
llamada a `rot_host_call(id, args)`. Al cargar, Kotlin registra un
solo callback para toda la tabla
(`AotNativeLibrary.registerHost(registry)` en desktop; en Android
el loader gemelo con `AotHostBridge.dispatch`), que por debajo es
`ma3d_rot_register_host(callback, user_data)` en el C ABI. En cada
llamada los argumentos cruzan como JSON tipado con etiquetas
(`{"t":"Int","v":42}`, Float como string decimal para que NaN e
infinitos sobrevivan, List/Map recursivos; los valores Function no
cruzan y son error tipado), Kotlin ejecuta la implementación real
del `HostRegistry` con los mismos chequeos que la VM y responde
`{"ok":...}` o `{"error":...}`; un error host se vuelve error
Rotlang lanzado en nativo, igual que en la VM. Sin callback
registrado, llamar una host function es error tipado con el nombre,
nunca un crash. El test `AotNativeLibraryTest` compila un `.rot`
con hosts mock de input/ECS/audio a cdylib, registra el registry
desde Kotlin y verifica resultado y secuencia exacta de llamadas
contra la VM.

## Planificar un export: `ma3d export-plan`

Antes de pagar rustc, CI puede afirmar el plan completo:

```sh
ma3d export-plan [directorio] [--target host|linux|windows|macos]
```

No escribe nada y no compila nada. Reporta el archivo de entrada y
su tipo (`scene game` para juegos, `fun main` para herramientas y
binarios sueltos), el nombre del crate, el triple de Rust, el
nombre de la librería nativa para ese target, el censo de scripts
y un censo de host calls (qué funciones host llama realmente el
juego, la misma tabla que el export incrusta como
`ROT_HOST_NAMES`). Un proyecto sin entrada declarada falla el plan
con código de salida 1, así un export roto se atrapa en la etapa
barata de CI, no en la etapa rustc. El export real sigue siendo
`ma3d export`, y `ma3d export --verify <dir>` re-hashea un export
terminado contra su reporte.
