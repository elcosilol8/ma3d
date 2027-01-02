# Manual del editor Ma3d

El editor es un modelo de sesión/comandos sin ventana (módulo
`editor`) hospedado por una ventana desktop (`platform-jvm`) y por
Ma3d Studio (`editor-gui`, Compose solo para la UI del editor; el
viewport del juego es GPU directo). Todo lo de este manual está
disponible desde la API del modelo y cubierto por tests E2E de la
capa de comandos; la ventana es una vista sobre la misma sesión.

> La documentación principal es en inglés
> (`docs/editor-manual.md`); el español es traducción de primera
> clase, no un resumen.

## Escenas

- Abrir un proyecto o escena, o crear una escena nueva. La
  jerarquía es una lista pre-orden con profundidad, ruta de nombre
  y ruta de índice por nodo.
- La selección soporta simple, aditiva, toggle y múltiple con
  selección primaria. El inspector edita nombre y transform con
  validación (nombres no vacíos, transforms finitos, cuaterniones
  no nulos).
- Mover, renombrar, agregar, borrar, duplicar y reparentar son
  comandos deshacibles. Borrar restaura el índice entre hermanos al
  deshacer. Reparentar rechaza ciclos.
- La raíz sintética se puede seleccionar e inspeccionar pero no
  renombrar, mover, borrar ni reparentar.

## Modo Play

- Play toma una foto de la escena (jerarquía, transforms,
  referencias a entidades). Editar durante Play es deshacible hasta
  Stop. Stop restaura la foto exactamente. Abrir o cargar una
  escena durante Play se rechaza.
- El historial de deshacer no cruza la frontera de Play; Play y
  Stop lo limpian, porque restaurar crea instancias nuevas.

## Guardar y cargar

- Las escenas se guardan en el formato de texto versionado
  `ma3d-scene 1`: pre-orden determinista, floats con ida y vuelta
  exacta, nombres entre comillas con escapes, referencias a
  entidades como `índice:generación`.
- Los archivos corruptos fallan con número de línea base-1 y dejan
  la sesión intacta. Las versiones futuras del formato se rechazan
  en la línea 1.
- El formato guarda nombre, jerarquía, transform local y referencia
  a entidad. Componentes, materiales y enlaces a scripts todavía
  no están en v1.

## Scripts y prefabs

- Los documentos de script siguen estado sucio y un contador de
  cambios monótono con listeners Edited/Saved/Loaded; ese contador
  maneja el hot reload de Rotlang en la sesión. Cerrar un script
  sucio está protegido.
- Los prefabs capturan un clon de subárbol y lo instancian como
  comando deshacible con nombres únicos deterministas (`Turret`,
  `Turret (2)`, ...). Las instancias son independientes y no aliasan
  la entidad ECS de origen.

## Studio y toolchain

Studio no tiene un camino de proyecto propio: crear, chequear,
cocinar, compilar, exportar y diagnosticar son los comandos del
Ma3d Toolchain (`docs/es/toolchain.md`), así lo que Studio muestra
es exactamente lo que CI verifica con `ma3d verify`. La UI de
juegos se escribe en el DSL Rotlang; Compose nunca entra al juego.
Sin IA en Studio y cero telemetría, sin excepción.
