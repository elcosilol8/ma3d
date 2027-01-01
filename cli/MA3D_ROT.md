# `ma3d.rot` — the Ma3d project file (ADR-0011)

`ma3d.rot` at the project root is Ma3d's equivalent of `Cargo.toml` /
`build.gradle.kts` / `package.json`, written in Rotlang as a
**declarative DSL**. Ma3d Studio and the Ma3d Toolchain evaluate it in
a sandbox with no arbitrary side effects: only sections, literal
assignments and dependency declarations exist. Anything executable
(`fn`, `let`, `var`, `import`, operators, host calls) is rejected with
a sandbox error (`E510`), so opening a project can never run code.

The new-project templates generate it; `ma3d migrate` generates it for
legacy `ma3d.project` projects and rewrites older schemas canonically;
`ma3d lock` (and `ma3d build`) generate `ma3d.lock`, which pins the
declared dependencies plus a hash of `ma3d.rot` and is never edited by
hand. `ma3d check` validates everything and warns when the lock is
missing or stale.

## Example

```rot
// ma3d.rot — Ma3d project file (ADR-0011).
project {
    schema = 1
    name = "my-game"
    version = "0.1.0"
    entry = "scripts/main.rot"
}

window {
    title = "My Game"
    width = 1280
    height = 720
    fullscreen = false
    vsync = true
    resizable = true
}

render {
    backend = "auto"        // auto | vulkan | opengl | software
    msaa = 4                // 0 | 2 | 4 | 8
    hdr = false
    maxFps = 0              // 0 = uncapped
}

physics {
    gravity = [0.0, -9.8, 0.0]
    tickRate = 60
    substeps = 1
}

targets {
    desktop { enabled = true }
    android {
        enabled = true
        minSdk = 24
        targetSdk = 34
        orientation = "landscape"   // landscape | portrait | sensor
        applicationId = "dev.ma3d.my-game"
    }
}

assets {
    include = ["assets/**"]
    compression = "deflate"         // deflate | stored | lz77
}

dependencies {
    rotlang("core-utils", "1.2.0")
    rotlang("ui-kit", "0.4.0")
}

build {
    output = "build"
    cook = true
    exportDesktop = true
    exportAndroid = true
}

profiles {
    debug   { optimize = 0  debugSymbols = true }
    release { optimize = 2  debugSymbols = false }
}
```

## Grammar (declarative subset)

```
file       := section*
section    := IDENT '{' body '}'
body       := (assignment | section | call | ';')*
assignment := IDENT '=' value
call       := IDENT '(' (value (',' value)*)? ')'   // dependencies only
value      := STRING | INT | FLOAT | '-' number | 'true' | 'false'
            | IDENT                        // bare enum word
            | '[' (value (',' value)*)? ']'
```

`//` and `/* */` comments. Enum values accept quoted strings or bare
words (`backend = auto`). Every section and key is optional; defaults
are the values in the example above (`android.enabled` defaults to
`false`, `profiles` to debug/release).

## Schema rules

- `project.schema` — format version (current: **1**). Newer than the
  toolchain is an error (`E501`); older migrates with an info note.
- `project.name` — letters/digits/`-`/`_`, starting alphanumeric.
- `project.version` — `MAJOR.MINOR.PATCH` (optional suffix).
- `window.width/height`, `physics.tickRate/substeps` — positive.
- `render.msaa` ∈ {0,2,4,8}; `render.maxFps` ≥ 0.
- `physics.gravity` — exactly 3 numbers.
- `targets.android.minSdk` ≥ 21, `targetSdk` ≥ `minSdk`.
- `profiles.*.optimize` ∈ 0..3.
- Duplicate sections/keys/dependencies are errors (`E506`).
- Unknown sections are errors (`E521`); unknown keys warn (`W521`) so
  newer Studio versions can add settings without breaking older
  toolchains.
- Type mismatches report the expected type and line (`E520`).

## Evaluator boundary

The toolchain implements `ProjectFileEvaluator` with a declarative
parser (`DeclarativeProjectFileEvaluator`) — no dependency on the
Rotlang VM, so project files load instantly and safely. If the Rotlang
VM later grows a sandboxed declarative mode with LSP completion, it
implements the same interface; the schema, model, migration and
lockfile stay as they are.
