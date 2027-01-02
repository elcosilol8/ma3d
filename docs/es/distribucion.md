# Distribución: runtime Maven, toolchain/Studio, export de juego

Registro de decisión: `docs/adr/0012-distribution-maven-runtime.md`.
Convention plugin: `dev.ma3d.build.maven-publish` en `build-logic/`
(preparado, todavía no aplicado a ningún módulo).

> **Estado: no publicar todavía.** Emanuel decidió el 2026-12-31 que
> Ma3d **no** se publica en Maven — ni Maven Central ni GitHub
> Packages — hasta que compre el dominio `ma3d.dev` y pueda reclamar
> el namespace `dev.ma3d`. Esta infraestructura está preparada y
> verificada **solo localmente** (`publishToMavenLocal`, staging/bundle
> local); no se ejecutó ninguna publicación remota. Hasta entonces,
> las dependencias de módulos Ma3d se añaden manual/local
> (dependencias de proyecto en este repo, o artefactos de un Maven
> local). Los repositorios remotos ni siquiera se registran salvo que
> se active `ma3d.publishing.remoteEnabled=true` explícitamente, lo
> que ocurre solo cuando el dominio/namespace exista.
>
> La documentación principal es en inglés (`docs/distribution.md`);
> el español es traducción de primera clase, no un resumen.

Ma3d sale en tres formas distintas, y no hay que confundirlas:

| Forma | Qué es | Canal |
|---|---|---|
| **Runtime** | Las librerías del motor sobre las que corre un juego (Kotlin/JVM hoy) | Artefactos Maven, `dev.ma3d:*` |
| **Toolchain + Studio** | El CLI `ma3d` (`cli/`) y el editor (`editor/`, `editor-gui/`) que corre un desarrollador | App/distribución empaquetada (`installDist`, `distZip`), **no** artefactos Maven runtime |
| **Export de juego** | Un juego exportado | Runtime + bytecode Rotlang + assets cocinados + nativos de plataforma (abajo) |

## Qué módulos son runtime

Publicables en Maven (aplicar la convención a estos, en este orden
de dependencia): `math`, `ecs`, `assets`, `rotlang`, `i18n`, `a11y`,
`platform-android`, `core`, `physics`, `audio`, `animation`,
`gameplay`, `render`, `content`, `net`, `rotlang-vm`,
`rotlang-stdlib`, `render-pbr`, `platform-jvm`, `gpu-lwjgl`.

No publicados como runtime: `cli` (toolchain), `editor` y
`editor-gui` (Studio), `bench`, `testkit`, todo bajo `samples/` y
`android-app` (una app, no una librería).

Dos casos especiales:

- `kmp-core` no usa `dev.ma3d.build.jvm-library`; cuando se activen
  sus targets extra, el plugin Kotlin Multiplatform crea sus propias
  publicaciones. La convención JVM de abajo no lo cubre; la
  publicación KMP es seguimiento cuando js/wasm/nativo estén
  probados en CI.
- `gpu-lwjgl` depende de nativos LWJGL como jars classifier
  `runtimeOnly` elegidos por OS/arq en build. Esos classifiers no
  viajan en su POM, así un consumidor (o el export de juego) debe
  añadir los nativos de la plataforma destino explícitamente.
  Publicarlo así está bien; documentar la selección nativa para
  consumidores es parte del trabajo de export.

## Coordenadas y POM

- Coordenadas: `dev.ma3d:<módulo>:<versión>`, p. ej. `dev.ma3d:core`.
  La versión es la del módulo (`0.1.0-phase0` hoy, de la convención
  jvm-library) salvo override con `-Pma3d.version=...` o
  `MA3D_VERSION`. Un release real necesita una versión real primero;
  las versiones `-SNAPSHOT` van al repositorio snapshot, nunca a un
  release Central.
- El POM lleva nombre (`Ma3d <módulo>`), descripción (la del módulo
  si está, si no el default por módulo de la convención), URL del
  proyecto, organización, una entrada developer genérica `ma3d` y
  SCM apuntando a `github.com/elcosilol8/ma3d`.
- Se adjuntan sources jar y javadoc jar (`withSourcesJar()` /
  `withJavadocJar()`). Los módulos son solo Kotlin hoy, así el
  javadoc jar está casi vacío; la documentación real de API necesita
  Dokka, que es una dependencia de plugin nueva que el integrador
  debe fijar en el catálogo primero. No se cuela por esta convención.
- Solo se usan plugins core de Gradle (`maven-publish`, `signing`,
  `java-library`). Aplicar la convención no resuelve nada nuevo y
  mantiene el build offline local funcionando; publicar ocurre solo
  cuando se corre una tarea `publish*` explícitamente.

### Decisiones abiertas antes de cualquier release público

Son de Emanuel; la convención deliberadamente no las inventa, y
`verifyCentralPublishReady` falla hasta que existan:

1. **Licencia.** Decidida: Apache-2.0 para todo (motor, Rotlang,
   Studio, toolchain), así el POM la lleva por defecto (override con
   `-Pma3d.publishing.licenseName/-Url` o `MA3D_LICENSE_NAME/-URL`).
   `LICENSE` y `NOTICE` están en la raíz del repo.
2. **Email de desarrollador.** Central exige un email developer en
   el POM. Ninguno se inventa acá; se provee vía
   `MA3D_DEVELOPER_EMAIL` (o `-Pma3d.publishing.developerEmail`) al
   publicar.
3. **Dominio/namespace (el bloqueante actual).** Emanuel comprará
   el dominio `ma3d.dev` y reclamará el namespace `dev.ma3d`
   (Central verifica propiedad vía registro TXT DNS) antes de
   cualquier publicación; hasta entonces nada se publica a ningún
   lado y las dependencias quedan manual/local.

## Aplicar la convención a un módulo runtime

```kotlin
plugins {
    id("dev.ma3d.build.jvm-library")
    id("dev.ma3d.build.maven-publish")
}
```

El orden importa: `jvm-library` pone grupo/versión primero, después
la convención de publicación los lee. Opcionalmente poner
`description` en el módulo para override de la descripción POM por
defecto. Esa es toda la integración; ninguna configuración de
repositorio o credenciales vive en módulos.

Tareas útiles por módulo:

```bash
./gradlew :math:verifyPublishingConfig   # config efectiva, sin valores secretos
./gradlew :math:publishToMavenLocal      # ~/.m2 local, sin firma sin clave
./gradlew :math:centralBundle            # layout staging + zip bundle Central
./gradlew :math:verifyCentralPublishReady
```

## Repositorios y credenciales

Los repositorios remotos se registran **solo cuando la publicación
remota se activa explícitamente**
(`-Pma3d.publishing.remoteEnabled=true` o
`MA3D_PUBLISHING_REMOTE_ENABLED=true` — no antes de que exista el
dominio/namespace `ma3d.dev`, según la nota de estado) **y** sus
credenciales están en el entorno, así los builds normales ni crean
las tareas remotas de publicación y no pueden publicar por
accidente. Los secretos vienen de secretos CI / flujo seguro de
credenciales a variables de entorno; nunca del repo, nunca del
chat, nunca como argumentos de línea de comandos.

| Repositorio | Cuándo se registra | Credenciales (entorno) |
|---|---|---|
| `centralStaging` (archivo, `build/staging-deploy`) | Siempre | ninguna; layout Maven local para el bundle Central |
| `gitHubPackages` (`maven.pkg.github.com/elcosilol8/ma3d`) | opt-in remoto **y** `GITHUB_TOKEN` presente | `GITHUB_TOKEN` (o `MA3D_GITHUB_TOKEN`); usuario `GITHUB_ACTOR` / `MA3D_GITHUB_USERNAME` |
| `mavenCentralSnapshots` (`central.sonatype.com/repository/maven-snapshots/`) | opt-in remoto **y** credenciales Sonatype presentes | `SONATYPE_USERNAME` + `SONATYPE_PASSWORD` (o `MA3D_SONATYPE_*`) |
| `centralRemote` (URL staging explícita) | opt-in remoto, credenciales Sonatype **y** `MA3D_CENTRAL_STAGING_URL` puesta | mismo par Sonatype |

La firma GPG es igual de condicional: con `SIGNING_KEY` (clave
ASCII-armored en memoria) + `SIGNING_PASSWORD` en el entorno
(opcional `SIGNING_KEY_ID`; también funcionan las grafías
`MA3D_SIGNING_*` y las propiedades Gradle `signingInMemoryKey*`
inyectadas vía `ORG_GRADLE_PROJECT_*`), cada publicación se firma.
Sin clave, las publicaciones locales y staging van sin firma y no
corre ninguna tarea de firma.

### GitHub Packages (preparado, no en uso)

GitHub Packages era el canal anterior en ADR-0012, pero la decisión
posterior de Emanuel lo reemplaza: tampoco publicación GitHub
Packages hasta que exista el dominio/namespace `ma3d.dev`. El
repositorio queda preparado tras el opt-in remoto; cuando esa
decisión cambie, un token con `write:packages` (en CI, el
`GITHUB_TOKEN` del workflow) habilita:

```bash
MA3D_PUBLISHING_REMOTE_ENABLED=true GITHUB_TOKEN=<redacted> \
  ./gradlew :math:publishMavenJavaPublicationToGitHubPackagesRepository
```

Nota: las versiones GitHub Packages son inmutables y en la práctica
no es un repositorio SNAPSHOT: publicar versiones reales ahí, y
esperar que los consumidores necesiten token incluso para leer.

### Flujo Maven Central

Los releases Central ya no van por el deploy staging OSSRH legacy;
se suben como bundle firmado al Central Portal. Flujo preparado:

1. Emanuel compra el dominio `ma3d.dev`, reclama el namespace
   `dev.ma3d`, provee credenciales Sonatype por el flujo seguro y
   se cierra la decisión abierta restante (email developer). Solo
   entonces se pone `ma3d.publishing.remoteEnabled=true`. La clave
   pública de la clave de firma se publica a un keyserver.
2. CI (nunca una laptop con secretos en el repo) inyecta
   `SONATYPE_USERNAME`, `SONATYPE_PASSWORD`, `SIGNING_KEY`,
   `SIGNING_PASSWORD`, `MA3D_LICENSE_NAME/-URL` y
   `MA3D_DEVELOPER_EMAIL` como secretos/entorno.
3. `./gradlew <módulo>:verifyCentralPublishReady` puerta el
   release: falla listando lo que falte, incluida una versión
   `-SNAPSHOT`.
4. `./gradlew <módulo>:centralBundle` publica a
   `build/staging-deploy` (firmado, con sources/javadoc jars y
   metadata de módulo Gradle) y lo zippea como
   `build/distributions/ma3d-<módulo>-<versión>-central-bundle.zip`
   sin `maven-metadata.xml`.
5. El bundle se sube a la API Publisher del Central Portal
   (`central.sonatype.com/api/v1/publisher/upload`, bearer derivado
   de las credenciales Sonatype), se valida y se libera desde el
   Portal. Agregar todos los módulos runtime en un solo bundle y el
   paso de subida pertenecen al job CI de publicación (build raíz /
   workflow), trabajo del integrador fuera de `build-logic/`.
6. Las versiones `-SNAPSHOT` en cambio publican directo:
   `./gradlew :math:publishMavenJavaPublicationToMavenCentralSnapshotsRepository`
   con `-Pma3d.version=<siguiente>-SNAPSHOT`.

Si alguna vez se manda un endpoint staging legacy, poner
`MA3D_CENTRAL_STAGING_URL` y aparece el repositorio
`centralRemote`, puerta de `verifyCentralPublishReady`.

## Contenido del export de juego

Un juego exportado empaqueta exactamente (ADR-0012):

- los artefactos **runtime** de arriba (de Maven o del build local),
- el **bytecode Rotlang** del juego (compilado, no fuentes),
- **assets cocinados** (la salida determinista del cook, p. ej. el
  manifiesto cook del CLI y payloads cocinados),
- **nativos de plataforma** para el OS/arq destino (p. ej. jars
  classifier LWJGL de `gpu-lwjgl`, librerías `.so` Android después).

Nunca contiene el toolchain (`cli`), Studio (`editor`,
`editor-gui`), fuentes del motor ni módulos test/bench/sample. El
paso de export mismo (armar ese layout por plataforma) es trabajo
del toolchain; este documento fija el contrato que debe cumplir.
