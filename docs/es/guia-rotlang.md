# Guía de Rotlang

Rotlang es el único lenguaje de gameplay de Ma3d. **Casi todo lo que un
juego necesita se escribe en Rotlang**: gameplay, IA, HUD/UI, escenas,
oleadas, puntaje, guardado, cues de audio, shaders. Los assets viven en
el proyecto/Studio; la lógica vive en scripts `.rot`. No hay camino
paralelo: nada de GDScript más C#, nada de extensiones nativas para
usuarios. Kotlin es el motor y el toolchain. Si algo no se puede hacer
en Rotlang, el problema es de la API std y se arregla ahí.

```rotlang
archetype bat { hp = 20.0; sprite = "bat"; score = 10 }

var score = 0

scene game {
    enter {
        val hero = spawnEntity("player", 480.0, 320.0, 26.0, 26.0)
        setSprite(hero, "hero")
        playMusic("game-theme", 0.6)
    }
    tick {
        val moveX = axis("moveX", "left", "right")
        setVelocity(playerId, moveX * 210.0, 0.0)
        physicsStep(dt)
        if (keyPressed("space")) { shoot() }
    }
    draw {
        drawEntities(5)
        drawBar(20.0, 18.0, 240.0, 16.0, playerHpFraction(), "#5aff8a", "#222233", 20)
        drawText(20.0, 58.0, "PUNTOS $score", 22.0, "#ffffff", 20)
    }
}
```

## Sintaxis: inspirada en Kotlin, con identidad propia

Rotlang toma lo mejor de Kotlin —declaraciones limpias, lambdas y DSLs,
tipos data/sealed/enum, extensiones, nullables— y lo dobla hacia los
juegos. No es un clon de Kotlin y no se parece a Rust.

```rotlang
val speed: Float = 210.0
var hp = 100
fun damage(amount: Int): Int = hp - amount

val doubled = map([1, 2, 3]) { it * 2 }              // trailing lambda
val label = if (hp > 0) { "vivo" } else { "muerto" }

val text = when (hp) {
    0 -> "muerto"
    in 1..25 -> "crítico"
    100 -> "completo"
    else -> "herido"
}
val shown = maybeName?.upper() ?: "desconocido"       // ?. y elvis
```

- `data class Player(val name: String, var hp: Int = 100)` con `==`
  estructural, `hashCode()`, `toString()`, `copy(hp = 30)` y
  destructuring `val (name, hp) = player`.
- `sealed class` con `when` exhaustivo, `enum class`, `object` y
  companion, funciones de extensión, `infix`, operadores acotados,
  delegados `by lazy` / `by observable`, genéricos con varianza,
  templates de string, rangos, argumentos nombrados y por defecto.
- **Errores solo con resultados tipados, sin excepciones**: la std
  devuelve `Result` y el `when` exhaustivo obliga a tratar el error.
- **Corrutinas estructuradas** atadas a entidad/escena para gameplay y
  jobs ECS deterministas para el trabajo pesado. Sin hilos con locks.
- **Shaders en Rotlang** (dialecto GPU) que compilan a GLSL y SPIR-V,
  con uniforms tipados compartidos con el código del juego.
- **UI con DSL Rotlang** declarativo renderizado por GPU; Compose solo
  en Studio, nunca dentro del juego.
- **Nodos visuales** en Studio generan este mismo Rotlang legible, ida
  y vuelta. No hay runtime visual separado.

### Giros propios

- **`scene` es estructura del lenguaje**, no un patrón de librería:
  `scene menu { enter { ... } tick { ... } draw { ... } }`, con `dt`
  gratis en `tick`.
- **`archetype` son tablas de tuning en el lenguaje**, sin round-trip
  por el pipeline de assets para números que ajusta un diseñador.
- **Determinismo como contrato**: sin reloj real, sin azar ambiente.
  El tiempo avanza por ticks y el RNG son streams con semilla. Misma
  semilla + mismos inputs = mismo resultado, en desktop y Android.
  Los replays guardan inputs, no video.
- **Hot reload en la sintaxis**: `val` de nivel superior es tuning (la
  recarga toma el valor nuevo), `var` es estado (se preserva). Editar
  gameplay en caliente nunca resetea el mundo; una edición rota deja
  corriendo el script anterior.
- Las grafías viejas estilo Rust (`fn`, `let`, `match`) siguen como
  alias deprecados; el formatter y el LSP emiten la sintaxis principal.

## Ciclo de vida del código

En desarrollo, `.rot` compila a bytecode propio ejecutado por la VM con
hot reload. Al exportar, viaja bytecode optimizado empaquetado con el
runtime Kotlin y los assets cocinados (Studio/toolchain no viajan). La
vía de máximo rendimiento es AOT: Rotlang → Rust → librería nativa
(`.so`/`.dll`/`.dylib`).

## Testing de primera clase

```rotlang
test("el jugador salta y aterriza") {
    val game = simulate(level1, seed = 42)
    game.press(jump)
    game.ticks(60)
    expect(game.player.onGround)
}
```

Tests unitarios con DSL limpio, simulación headless determinista con
inputs por acción, tests de replay (un bug grabado se vuelve regresión)
y property testing para la std, todo en CI sin ventana.

## Sandbox

Los scripts corren en una VM con límites (presupuesto de instrucciones,
profundidad, pila). No hay acceso a filesystem, red ni reloj desde el
lenguaje; las funciones host son el único puente, chequeadas en
compilación y en llamada. Nada lanza excepciones a través de la API.

## Puntos de entrada: `scene game` primero, `main()` opcional

Un juego no necesita una función `main()`. Entra por la declaración
`scene game`, con la clave `main` de `ma3d.rot` apuntando al
archivo principal:

```rotlang
// scripts/main.rot — ma3d.rot declara main = "scripts/main.rot"
scene game {
    enter { /* construir el mundo */ }
    tick { /* un paso fijo, dt en alcance */ }
    draw { /* draw list como datos */ }
}
```

`fun main()` queda para programas sueltos, herramientas, tests y
la entrada del export AOT (`--entry main` hace un binario suelto;
la forma librería mantiene el runtime del motor en control).
`ma3d verify` impone la regla: un proyecto sin `scene game` ni
`fun main()` falla la puerta de CI, y `ma3d export-plan` reporta
qué tipo de entrada usará un export antes de compilar nada. Los
juegos insignia son la referencia: Emberfall, Puzzle Endless,
Shardhold y Rotfall entran por escenas, con guardado, HUD y menús
en los mismos archivos Rotlang.
