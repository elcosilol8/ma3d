# Modelo de amenazas

Estado: documento vivo, sembrado en Fase 0 y actualizado a medida
que salen superficies. Debe revisarse antes de que salga cualquier
función que cargue contenido no confiable (assets importados, red,
marketplace). No hay mods oficiales (ADR-0021) ni telemetría
(ADR-0027), lo que elimina dos clases enteras de actor por diseño.

> La documentación principal es en inglés
> (`docs/threat-model.md`); el español es traducción de primera
> clase, no un resumen.

## Activos a proteger

- La máquina y archivos del jugador (un juego nunca debe volverse
  vector de ejecución de código o acceso a archivos más allá de su
  sandbox).
- Guardados y contenido de usuario (integridad; sin corrupción
  silenciosa).
- Credenciales de desarrollador y claves de firma (nunca en el
  repo; el pipeline de release falla cerrado sin ellas).
- Integridad de build (toolchain fijado, descargas con checksum,
  verificación de dependencias; una dependencia comprometida debe
  ser detectable).

## Actores

- Scripts Rotlang maliciosos o con bugs (mods, UGC, contenido de
  marketplace).
- Archivos asset maliciosos (meshes/texturas/archivos armados
  alimentados a importadores).
- Pares de red maliciosos (replicación, cuando exista red).
- Atacantes de cadena de suministro (dependencia, mirror o
  toolchain comprometidos).
- El desarrollador honesto pero equivocado (commit accidental de
  secreto, API insegura).

## Superficie actual y mitigaciones

- **Los scripts Rotlang están en sandbox.** La VM corre scripts con
  presupuestos de instrucciones/profundidad/pila; el lenguaje no
  tiene acceso a filesystem, red, reloj ni reflexión. Las funciones
  host son el único puente, chequeadas en aridad/tipos en
  compilación y en llamada, y los errores cruzan como resultados
  tipados — nada lanza a través de la API, incluida la frontera
  AOT/nativa (valores de estado, nunca panics). `ma3d verify` además
  lint-ea scripts de gameplay por lecturas de reloj de pared y
  aleatoriedad sin semilla, protegiendo la integridad de replays.
- **Los importadores tratan bytes como hostiles.** Los importadores
  binarios (glTF, PNG, OGG/Vorbis, EXR, KTX2/ETC2, Zstd) validan
  longitudes/offsets antes de alocar y fallan con errores tipados
  en vez de emitir datos parciales; varios están cubiertos por
  fuzzing en CI. Los huecos de interop se declaran en
  `docs/es/limites-honestos.md`, no se ocultan.
- **Los paquetes se firman.** El protocolo del registro abierto
  firma paquetes (Ed25519) y el toolchain verifica antes de
  instalar (`ma3d registry verify`); la resolución es offline y
  determinista, y `ma3d.lock` fija lo que un proyecto resolvió.
- **Las rutas de assets no pueden escapar.** `AssetId.normalizePath`
  rechaza segmentos `..`; las claves de catálogo son ids derivados,
  no rutas crudas.
- **Cadena de suministro.** Las descargas JDK/Gradle están fijadas
  por versión y SHA-256 desde fuentes oficiales. Las versiones de
  dependencias viven en un catálogo (`gradle/libs.versions.toml`);
  el núcleo Rust es solo std (ningún crate). Los artefactos
  pre-descargados se verifican por checksum contra los hashes del
  publicador. No se ejecutan scripts de instalación de internet; no
  se usan mirrors no confiables.
- **Secretos.** Ninguna credencial en el repo. Las credenciales de
  publicación vienen de secretos CI / flujo seguro a variables de
  entorno solamente; los repositorios remotos ni se registran salvo
  opt-in explícito de publicación (ver `docs/es/distribucion.md`).
- **Determinismo como integridad.** Los hashes de estado dejan a un
  cliente/servidor o replay detectar divergencia; son huellas
  FNV-1a, explícitamente no autenticación criptográfica. El rollback
  netcode valida inputs, no identidad.
- **Cero telemetría.** No existe camino de código de analítica que
  abusar: nada en Studio, el toolchain o el runtime llama a casa, y
  los diagnósticos son archivos locales que el usuario puede elegir
  compartir.

## Ítems abiertos

1. Profundidad de fuzzing de scripts hostiles (los presupuestos de
   sandbox existen; la cobertura crece).
2. Reglas de extracción de archivos para bundles de usuario más
   allá del formato de export determinista.
3. Autenticación de protocolo de red para servidores dedicados /
   P2P (la validación de replicación existe; la identidad no).
4. Releases firmados, SBOM y metadata de verificación de
   dependencias antes del primer release público (bloqueado por el
   dominio, por decisión).
5. Auditoría tiempo-constante de la implementación Ed25519.
