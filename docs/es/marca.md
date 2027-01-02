# Guía de marca Ma3d (identidad D2)

Elegida por Emanuel el 2027-01-01 de la tabla de identidad D
(panel D2): **minimalista blanco sobre negro, tipografía 3D blanca
mate extruida con sombra suave.** La marca es el logotipo mismo —
`Ma3d` en una sans geométrica gruesa, extruida hacia abajo a la
izquierda en grises oscuros, cara frontal blanco puro, flotando
sobre una sombra suave en casi-negro. Sin símbolo, sin color de
acento, sin degradado: la contención es la identidad, y combina
con un motor que renderiza su propio nombre como renderiza juegos
(geometría iluminada sobre negro).

> La documentación principal es en inglés (`docs/brand.md`); el
> español es traducción de primera clase, no un resumen.

## Assets (`brand/`)

| Archivo | Uso |
|---|---|
| `ma3d-logo.svg` / `ma3d-logo.png` | Logotipo principal sobre negro (README, docs, splash) |
| `ma3d-logo-mono.svg` | Logotipo blanco plano, transparente (UI oscura, marcas de agua) |
| `ma3d-icon.svg` / `ma3d-icon-512.png` | Icono cuadrado de app (Studio, Android, tiendas) |
| `favicon.svg` | Favicon del navegador |
| `social-preview.svg` / `social-preview.png` | Tarjeta social/repositorio, 1280×640 |

Android trae el icono adaptativo desde
`android-app/app/src/main/res/` (fondo negro, logotipo blanco
adelante); Studio empaqueta splash e icono desde
`editor-gui/src/main/resources/brand/`.

## Colores

- **Negro Ma3d** `#0A0A0B` — fondo, siempre.
- **Blanco Ma3d** `#FFFFFF` — cara frontal del logotipo, texto principal.
- **Grises de extrusión** `#26262A`–`#4A4A4E` — solo la profundidad 3D.
- **Texto secundario** `#B8B8BC` — subtítulos sobre negro.
- Ningún otro color de marca. La UI de producto puede usar colores
  funcionales (selección, errores, sintaxis), nunca como decoración
  de marca.

## Uso

- Espacio libre alrededor del logotipo: al menos la altura de la
  `M` por cada lado. Ancho mínimo 96 px (debajo usar el icono).
- Siempre blanco sobre negro (o la versión mono sobre superficie
  oscura). Nunca la versión extruida sobre blanco, fotos o
  degradados.
- No recolorear, contornear, rotar, estirar, agregar efectos ni
  cambiar la dirección de extrusión (abajo a la izquierda) o la
  suavidad de la sombra.
- El nombre se escribe **Ma3d** (M mayúscula, a minúscula, dígito
  3, d minúscula) en texto; el lenguaje es **Rotlang**, el editor
  es **Ma3d Studio**, el CLI es **Ma3d Toolchain**.
- Marca registrada: el nombre y la marca Ma3d son de Emanuel; el
  código es Apache-2.0, la marca no (ver ADR-0043).
