# Límites honestos de Ma3d

Esta página dice claramente qué no hace Ma3d todavía. Se actualiza
cada oleada y es parte de cada reporte de release. Un límite
declarado es aceptable; uno oculto no. Última actualización: oleada
8, carril insignias/toolchain/docs (el sobre de 700k cuenta líneas
reales Kotlin+Rust reportadas por separado y no es techo — Emanuel,
2027-01-01. No se agrega relleno para acercarse; los totales de la
oleada se reportan al cierre, no se adivinan acá).

> La documentación principal es en inglés
> (`docs/honest-limits.md`); el español es traducción de primera
> clase, no un resumen.

## Plataformas

- Desktop JVM (Windows/Linux/macOS) y Android son de primera clase
  y verificados en CI: build+test en tres OS, app Android
  GameActivity en emulador con tests instrumentados y captura,
  capturas GPU en lavapipe/llvmpipe, capturas del editor en tres
  OS, tests KMP js/wasmJs/linuxX64.
- El comportamiento Android en **dispositivo real** (giroscopio,
  gamepad, háptica, térmicos) no está verificado: solo corrió el
  emulador de CI.
- El target KMP Android está cableado tras
  `-Pma3d.kmp.androidTargets=true` y ejercitado por el job android
  de CI; no es parte del build offline por defecto (AGP solo se
  resuelve con la puerta activada).
- Web viene después, iOS al final, consolas nunca (decisión de
  Emanuel, ADR-0041). VR/AR está listo en arquitectura para OpenXR
  después, no implementado.

## Render

- Presentador Vulkan con swapchain, luces clustered en el fragment
  shader, cascadas de sombra, ejecución de frame graph y picking
  por ID corren en lavapipe en CI. Es un driver Vulkan por
  software: rendimiento en GPU real y rarezas de driver no están
  verificados.
- La oleada 7 cableó asignación clustered de luces por compute,
  TAA, volumétricos froxel, decals proyectados, feedback/resolve de
  texturizado virtual y SSR Hi-Z como pasadas GPU en el presentador
  Vulkan, más timestamps de profiler GPU y billboards de partículas
  persistentes. La primera ejecución real es lavapipe en CI; cada
  pasada degrada con razón declarada ante rechazo del driver.
  Simplificaciones conocidas: la velocidad TAA es solo de cámara
  (sin movimiento de objetos), las normales SSR se reconstruyen
  (sin G-buffer), los decals mezclan forward sobre color iluminado,
  VT todavía no tiene streaming de materiales cableado, la
  asignación clustered GPU es un superconjunto correcto en sombreado
  de la de CPU. OpenGL ganó cascadas de sombra; el camino GL sigue
  limitando luces puntuales.
- El rechazo lavapipe del pipeline compute de partículas (VK -13)
  se diagnosticó de raíz (Block SPIR-V anidado) y se arregló en la
  oleada 6; la prueba es CI, no corridas locales.

## Lenguaje, stdlib y editor

- Rotlang es lexer/parser/checker/VM bytecode completo con sintaxis
  estilo Kotlin e identidad propia, corrutinas `suspend`
  estructuradas con scheduler determinista, resultados tipados (sin
  excepciones), hot reload, LSP por stdio y backend AOT
  Rotlang-a-Rust. Oleada 7: AOT baja corrutinas `suspend` a máquinas
  de estado con scheduler Rust verificado por conformidad contra la
  VM, enlaza módulos (`generateLinked`), soporta argumentos con
  nombre en todos lados y pasa valores función por el puente host
  por handle. Queda: break/continue a través de una *expresión*
  match dentro de suspend es diagnóstico, handles/scheduler son
  monohilo, y una lambda que solo llama una clausura suspend
  capturada sin contexto spawner recibe el error tipado stub.
- La API host cubre ECS/escenas, input, física, render/HUD/UI,
  audio, animación, primitivas IA, red, guardado, assets,
  matemática, tiempo, eventos, corrutinas y testing de simulación
  sin ventana. El transporte de red real desde script todavía va
  por un hook de cáscara (transporte simulado determinista en tests).
- Ma3d Studio (Compose, solo UI del editor) tiene docking,
  jerarquía, inspector, nodos visuales que generan Rotlang ida y
  vuelta, historial, profiler y paneles verificados por captura.
  Oleada 7: el profiler registra frames medidos reales (vacío hasta
  que algo renderiza — nunca sembrado), el inspector profundo está
  atado a la entidad seleccionada con ediciones de componentes
  deshacibles, el panel Assets corre sobre la sesión AssetStudio,
  las paletas navegan por teclado y la identidad D2 blanco sobre
  negro es el tema por defecto. Código legacy de paneles queda sin
  uso en el dock; el sembrado demo de componentes es por nombre de
  nodo. Sin IA en Studio (ADR-0023), sin mods oficiales (ADR-0021),
  cero telemetría sin excepción (ADR-0027).

## Juegos

- Dos insignias: Emberfall (3D, edición Rotlang con co-op rollback)
  y la campaña 2D (40 niveles / 10 mundos desde la oleada 8). La
  oleada 7 borró la edición Kotlin legacy de Emberfall tras portar
  sus sistemas únicos: la proporción Rotlang era ~83% (Kotlin es
  solo cáscara host) y el Acto III de la oleada 8 (juramentos,
  forja, contratos, grietas, escalera de ecos) es todo Rotlang,
  subiéndola más; la proporción exacta se recalcula al cierre de la
  oleada. Shardhold (tower defense, tres mapas) y Rotfall (arena)
  llevan el mismo sistema de contratos. Los niveles de mundos
  nuevos reusan geometrías probadas y se testean por autopiloto con
  la campaña; el balance más allá de oleadas tempranas no está
  verificado. La localización EN/ES de diálogo/misiones es parcial
  fuera de las superficies que toca cada oleada; los sistemas de la
  oleada 8 salen EN/ES juntos.

## Distribución

- Apache-2.0 para todo, sin regalías. La publicación Maven está
  preparada pero **no publicada** hasta que Emanuel compre el
  dominio para coordenadas `dev.ma3d:*`; hasta entonces las
  dependencias se añaden manual/local.
- El protocolo del registro abierto de paquetes (paquetes firmados,
  resolver, lockfile) existe como modelos y CLI; todavía no hay
  registro hospedado. La oleada 7 sumó un Ed25519 rápido
  (radix-2^26, vectores RFC 8032, verificación batch) — todavía no
  auditado tiempo-constante. Huecos de contenido, declarados: el
  decode de residuo Vorbis no está verificado interop contra
  archivos libvorbis (falla tipado en vez de emitir PCM), las
  secuencias FSE Zstd de frames de referencia no están verificadas
  interop (la salida del encoder propio pasa `zstd -t`), ETC2/EXR
  PIZ carecen de interop de referencia a nivel byte, BasisLZ no
  está implementado.

## Determinismo y escala

- Simulación de pasos fijos, RNG con semilla, iteración
  determinista, replay y rollback están testeados en JVM y en CI.
  El determinismo float entre dispositivos en hardware Android real
  y GPUs reales no está verificado.
- Los números de rendimiento vienen de runners CI compartidos y una
  VM compartida, etiquetados como tales donde aparecen.

## Núcleo nativo (Rust, ADR-0044)

- Decisión de Emanuel 2027-01-01: el núcleo duro (ECS, física,
  jobs, renderer, DSP de audio, red baja, codecs) migra a Rust por
  carriles detrás de las mismas interfaces Kotlin, con tests de
  equivalencia contra la referencia Kotlin antes de que cambie
  cualquier default; Kotlin orquesta (Studio, toolchain, plugin
  Gradle, LSP, editor, carga JNI); Rotlang sigue siendo el único
  camino de autoría. La oleada 7 entregó el workspace Cargo (9
  crates, solo std, ~12,5k líneas Rust, 104 tests cargo, clippy/fmt
  limpios), ABI C + shim JNI crudo, bindings Kotlin
  (`:native-core`) y vectores de equivalencia compartidos. Las
  implementaciones Kotlin siguen siendo default y referencia; el
  renderer GPU sigue Kotlin/LWJGL tras el contrato de draw list,
  los targets nativos Android compilan en CI (no en dispositivo
  real) y la física densa en Rust es mediblemente lenta
  (~111 ms/paso para 2k esferas solapadas en la VM compartida) —
  primer candidato de optimización, semántica intacta.
