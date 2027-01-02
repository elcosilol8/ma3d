# Dependencias

Toda dependencia externa está fijada en `gradle/libs.versions.toml`
(única fuente de versiones) o en `tools/bootstrap-toolchain.sh`
(toolchain). No se usa código GPL ni sin licencia. No se vendoriza
código de terceros.

> La documentación principal es en inglés
> (`docs/dependencies.md`); el español es traducción de primera
> clase, no un resumen.

## Toolchain (descargado a nivel usuario, verificado por checksum)

| Herramienta | Versión | Licencia | Fuente | SHA-256 |
|---|---|---|---|---|
| Eclipse Temurin JDK | 21.0.13.1+2 LTS | GPL-2.0 con Classpath Exception (OpenJDK) | github.com/adoptium/temurin21-binaries | `bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222` |
| Gradle | 8.14.3 | Apache-2.0 | services.gradle.org | `bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531` |

El JDK es herramienta de build/runtime, no se enlaza al código de
Ma3d.

## Dependencias de build y test (Maven Central / Gradle Plugin Portal)

| Dependencia | Versión | Licencia | Para qué |
|---|---|---|---|
| Kotlin Gradle plugin (`org.jetbrains.kotlin.jvm`) | 2.0.21 | Apache-2.0 | Compila todos los módulos; versión fijada en el catálogo. |
| Kotlin standard library | 2.0.21 | Apache-2.0 | Runtime de cada módulo. |
| kotlin-test | 2.0.21 | Apache-2.0 | Aserciones de test, una sola biblioteca. |
| JUnit Jupiter | 5.13.4 | EPL-2.0 | Runner de tests JVM (JUnit Platform). |
| JUnit Platform Launcher | 1.13.4 | EPL-2.0 | Launcher requerido por Gradle. |
| Gradle Kotlin DSL plugin | 5.2.0 (con Gradle 8.14.3) | Apache-2.0 | Autoría del convention plugin en `build-logic`. |

Las transitivas de lo anterior (kotlin compiler embeddable, JUnit
Platform engine/commons, OpenTest4J, ApiGuardian) las resuelve
Gradle desde los mismos repositorios oficiales en las versiones que
declaran los artefactos fijados. En la VM de Fase 0 se
pre-descargaron a `../local-maven` con `tools/prefetch-deps.py`, que
verifica el checksum SHA-256/SHA-1 publicado de cada archivo.

## Adoptadas desde Fase 0 (cada una con su ADR)

Los módulos core del motor siguen dependiendo solo de la stdlib de
Kotlin. Los módulos de plataforma/presentación pueden sumar
dependencias de producción con un ADR y una entrada en el catálogo
antes (regla de Emanuel: si usamos una librería, queda escrita en
`gradle/libs.versions.toml`).

| Dependencia | Versión | Licencia | Para qué |
|---|---|---|---|
| LWJGL (core/GLFW/OpenGL/Vulkan) | 3.3.6 | BSD-3-Clause | `gpu-lwjgl`: el juego renderiza GPU directo, nunca Skia (ADR-0007) |
| Compose Multiplatform (desktop) | 1.7.3 | Apache-2.0 | `editor-gui`: solo UI de Studio; la UI de juego es el DSL Rotlang |
| Skiko AWT runtimes | 0.8.18 | Apache-2.0 | Backend de render de Compose desktop, classifiers por OS |
| AndroidX Games Activity | 3.0.5 | Apache-2.0 | `android-app`: host Jetpack GameActivity (ADR-0009) |
| AndroidX AppCompat | 1.7.0 | Apache-2.0 | Clase base de GameActivity, explícita porque su POM no declara ninguna |
| Android Gradle Plugin | 8.5.2 | Apache-2.0 | Builds Android; se aplica solo con targets Android activados |
| ktlint | 1.5.0 | MIT | Binario de puerta de calidad (`tools/quality.sh`), versión en catálogo |
| detekt | 1.23.8 | Apache-2.0 | Binario de calidad + artefactos Gradle preparados |

El núcleo nativo Rust (`native/`, ADR-0044) es solo std: ningún
crate, toolchain stable, así la cadena de suministro del núcleo
caliente es rustc mismo. Las herramientas externas que no son
dependencias de build (bloodmotion para video de preview,
impeccable para assets de diseño, mise preparado para Emanuel)
quedan registradas en la cabecera del catálogo por reproducibilidad.

Todavía deliberadamente no adoptadas: corrutinas y serialización en
el core del motor (la concurrencia estructurada es nivel Rotlang:
corrutinas + jobs ECS), JOML (matemática propia, determinista) y
cualquier SDK de telemetría o analítica (ADR-0027: cero telemetría,
el camino de código no existe).

Kotlin está fijado a 2.0.21, la versión embebida en Gradle 8.14.3:
el plugin 2.2.10 falla la generación de accesores de
precompiled-script-plugin en Gradle 8.14.3
(`StartParameterInternal.getIsolatedProjects` ausente). Revisar
cuando se actualice Gradle; registrar el par junto.
