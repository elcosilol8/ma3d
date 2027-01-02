# Juegos insignia

Ma3d trae dos juegos insignia y dos samples de profundidad. No son
demos: son la prueba de que un solo camino de gameplay — toda la
lógica en Rotlang, Kotlin hospedando sistemas del motor — puede
sostener juegos completos, y son donde la superficie nueva del
motor se ejercita primero. Cada sistema de abajo vive en un archivo
`.rot`; las cáscaras Kotlin solo arrancan, avanzan ticks, exponen
draw/audio/hash y reportan globales del script para herramientas y
tests.

> La documentación principal es en inglés (`docs/flagships.md`); el
> español es traducción de primera clase, no un resumen.

## Emberfall — la insignia 3D (`samples/arena-game`)

Un action RPG cooperativo de dos héroes en un teclado compartido,
con rollback netcode (input delay, predicción, snapshot/restore,
hashes de replay) en la capa de transporte Kotlin y todo lo demás
en `emberfall/emberfall.rot`: mazmorra, cadena de misiones, IA
enemiga, efectos de estado, santuario, oleadas nocturnas, el jefe
Emberlord, HUD, minimapa, diálogo, escenas y guardado versionado.

- **Acto I**: fragmentos, cacería, santuario, Emberlord. Talentos
  (Brasa/Guardia/Flujo), elixires y runas, tablero de recompensas,
  logros, clima y director de eventos, el espíritu de brasa
  compañero, accesibilidad y localización EN/ES.
- **Acto II, la Profundidad cenicienta**: cuando el jefe cae la
  mazmorra se profundiza — enemigos tocados por la ceniza, la caza
  de las cuatro reliquias, crecimiento y posturas del compañero, la
  ultimate Ember Nova, caravanas, transmutación, pruebas del
  santuario, escala NG+.
- **Sistemas oleada 7**: director de dificultad con modelo de
  amenaza, alas procedurales de mazmorra, equipo con nombre,
  rareza, afijos y mochila, facciones (Pueblo, Guardianes, Corte de
  ceniza), mutadores nocturnos, afijos de élite y el diario del
  grupo.
- **Acto III, la Profundidad jurada (oleada 8)**: seis juramentos,
  cada uno una bendición de la mano de una maldición (Brasas,
  Guardia, Flujo, Codicia, Cristal, Gemelos), la forja de
  fragmentos para el equipo equipado, bonus de conjunto, un
  contrato determinista firmado cada noche, grietas de brasas que
  derraman manadas hasta cerrarlas, la escalera de ecos del
  Emberlord, misiones de vínculo del compañero y entradas de
  diario 31–42. La forja también re-templa afijos equipados (Q/W/E
  en la pestaña de juramentos): ciclo determinista por fragmentos +
  oro, un precio en vez de una tragamonedas. El inventario (V)
  tiene una cuarta pestaña: juramentos y forja (1–6 jurar, 7/8/9
  forjar, Q/W/E re-templar, 0 llamar al eco).
  Guardado v6; los guardados viejos migran sin juramento.

El determinismo es el contrato: misma semilla + mismos frames de
input = mismo hash de estado, en ambos pares co-op y en replays. El
hot reload preserva el estado de la partida (globales `var` y
entidades del host) mientras el tuning (`val`) toma el valor nuevo,
así un diseñador puede reajustar el jefe en plena pelea.

## La insignia 2D (`samples/puzzle-game`)

Un plataformas con dos modos que comparten la misma sensación:

- **Campaña**: cuarenta niveles hechos a mano en diez mundos
  (Meadow, Cavern, Ember Deep, Frostveil, Skyfall, Emberfall
  Depths, Shardhold Road, Dawn Eternal, Echo Deep, Oathbound
  Dawn), cuatro niveles por mundo, con temas, pistas, tiempos par
  y puertas de estrellas que suben hasta 66. Cada nivel obedece
  las reglas de diseño — llave antes que puerta, interruptor antes
  que puente, huecos saltables, estrellas opcionales — y el
  autopiloto determinista completa la campaña entera en tests. Un
  nivel que el autopiloto no puede terminar no se publica.
- **Puzzle Endless** (`puzzle/endless.rot`): desciende sala a sala,
  junta estrellas, cuidado con el Guardián cada quinta sala. Las
  salas se agrupan en los mismos diez mundos de cinco; cada mundo
  dobla una regla y construye una característica firma en la sala —
  pozos de gravedad en la Caverna, respiraderos de brasas en la
  Profundidad, hielo en Frostveil, corrientes ascendentes en
  Skyfall, oscuridad de farol en las Profundidades, cintas en el
  Camino de Shardhold, fragmentos estelares en el Alba, ecos en la
  Profundidad del Eco y un santuario de juramento en el Alba
  Jurada. Completar un mundo sin golpe sin escudo paga un bonus de
  maestría impecable. Pasado el mundo 10 el descenso se repite con nivel de
  profundidad. Dash, mutadores de sala, llave/cofre, portales,
  sierras, enemigos dasher/splitter/sniper, monedas estrella y
  tienda, elecciones de reliquia tras matar al Guardián, élites,
  salas malditas, desafío diario y carrera contra fantasma viven
  en Rotlang. W en el menú abre el mapa de diez mundos. Guardado
  v5; los guardados viejos migran.

Menús, HUD, mapa de mundos, logros y ajustes también son Rotlang
(`puzzle/puzzle.rot`), EN/ES, con los cuarenta niveles y diez
mundos de la campaña mostrados desde los mismos datos que juega el
juego.

## Shardhold — tower defense (`samples/arena-game`)

Los cascarones marchan por el camino de ceniza a robar el Fragmento
de Brasa. Cuatro tipos de torre (flecha, cañón, escarcha, arcana),
mejoras, interés sobre oro sin gastar, bonus por llamada temprana,
sinergias entre torres vecinas, botones de pánico meteoro y nova de
escarcha, escala endless con mutadores y tres caminos: Camino de
Ceniza, Descenso de Faroles y — oleada 8 — la Espiral Jurada, que
pasa dos veces por cada cuadrante. Las torres nivel 3 se
especializan (G forjada daño, H vigía larga alcance/tempo), un
contrato determinista se firma cada oleada, campeones marchan desde
la oleada 12, los modos de apuntado por torre ciclan con T
(primero/fuerte/último/cerca/débil, guardados en la torre) y las
defensas desesperadas pueden tomar un préstamo
de bóveda que se devuelve con los bonus de oleada. La composición
de oleada es función determinista del número de oleada: no se gasta
RNG en spawnear, así un replay es la misma marcha cada vez.
Guardado v2.

## Rotfall — arena (`samples/arena-game`)

Un juego de arena completo en Rotlang: oleadas, jefe cada quinta
oleada, pickups, puntaje por combo, núcleos, elecciones de mejora
tras matar al jefe, mutadores de oleada, élites, enemigos
dasher/splitter, pickups de escudo/bomba, cuatro modos (clásico,
Asalto de Jefes, Enjambre, Cañón de Cristal), peligros de arena,
logros, EN/ES y códice. La oleada 8 suma un contrato determinista
por oleada desde la oleada 4, tres pilones de arena
(Brasas/Flujo/Guardia) que pagan buffs por mantener un anillo —
mantené los tres en una oleada para una sobrecarga (+daño/
+velocidad, +15 núcleos) — y
mods de arma comprados con núcleos — perforante, nova, imán — al
lado de la elección del jefe. Los sistemas que spawnean entidades
se activan desde la oleada 4, así el hash de replay grabado de
1800 ticks (oleadas 1–3) queda intacto: determinismo primero,
profundidad después.

## Samples menores

- `samples/hello-engine` — los capítulos del tutorial Rotlang,
  ejecutables y testeados capítulo a capítulo.
- `samples/vertical-slice` — slice PBR sin ventana con movimiento
  ajustado en Rotlang, capturas de frames y reporte de tiempos.
- `samples/ui-hud` — UI de juego en el DSL Rotlang (Compose es solo
  para Studio; la UI de juego es Rotlang).

## Correr y testear

```sh
./tools/run-sample.sh --seed 42 --ticks 600
./gradlew :samples:arena-game:test :samples:puzzle-game:test
```

Los tests insignia son la especificación: campaña completa por
autopiloto, migración de guardado desde cada versión anterior,
hashes deterministas entre corridas y semillas, y aserciones por
sistema manejadas por los mismos puntos de entrada que usan las
cáscaras. Cuando un sistema se mueve de Kotlin a Rotlang, sus tests
se mueven con él: así la proporción Rotlang de Emberfall sigue
subiendo sin que aparezca nunca un segundo camino de gameplay.

## Referencia de controles

Emberfall (dos héroes, un teclado): héroe 1 WASD + F melee + G
rayo + Shift dash + Q poción + E interactuar; héroe 2 flechas +
K/L/J/U/I lo mismo. V inventario (pestañas: equipo, facciones,
diario, juramentos y forja), 1–6 jurar en la pestaña de juramentos,
7/8/9 forjar, Q/W/E re-templar afijos, 0 llamar al eco, Z Ember
Nova, M postura del compañero, T talentos, C códice, B tablero de
recompensas, P/Esc pausa.

Puzzle 2D: flechas mueven, Espacio salta (coyote time), Shift
dashea en Endless, L selección de nivel, W mapa de mundos, A
logros, D diario, H ayuda, S ajustes, I idioma, B tienda de
estrellas en Endless, Y descenso diario, 1/2/3 elección de reliquia.

Shardhold: flechas mueven el cursor, 1–4 construir, U mejorar, X
vender, Espacio llamar la oleada temprano, R meteoro, E nova de
escarcha, M ciclar mapa (tres caminos), G/H especializar en nivel
3, J préstamo de bóveda, T ciclar modo de apuntado
(primero/fuerte/último/cerca/débil).

Rotfall: WASD/flechas mueven, mouse o J disparan, Espacio dashea,
T modo en el menú, C códice, 1/2/3 elección de mejora tras matar
al jefe, 4/5/6 comprar mods de arma (perforante/nova/imán) con
núcleos desde la oleada 4.

## Oleada 9 — la Corte de ceniza (todos los insignias)

Emberfall Acto IV (edictos, favor/rango, duelos, asedios,
reliquias mayores, diario 43–54, guardado v7), el insignia 2D en
cincuenta y dos niveles y trece mundos con medallas/maestría y
Endless mundos 11–13 (estandartes, minas del cielo, fragmentos de
corona, guardado v6), Rotfall estandartes/minas/edictos (guardado
v2) y Shardhold edictos, oleadas de asedio y forja de corona
(guardado v3). Notas completas: [Oleada 9](oleada9.md). Controles
nuevos: pestaña corte de Emberfall (V, TAB ×4; 1–6 edictos, 7
duelo, 8 reliquia mayor, 9 desafiar), Rotfall 7/8/9 edictos,
Shardhold K edicto y O forjar corona.
