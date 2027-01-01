# ADR-0031: Ma3d's own audio engine

Status: accepted (Emanuel, 2026-12-31)

## Decision

Audio is **Ma3d's own engine**: mixer, 3D spatialization, effects,
adaptive music, DSP in Kotlin with Rust/JNI where low level demands
it (ADR-0010), platform output as leaf backends (ADR-0015).
**No FMOD, no Wwise** — no proprietary middleware, no licensing
surprises for shipped games, consistent with Apache-2.0/no-royalties.

Authoring in Rotlang std + Studio (buses, snapshots, adaptive music
states declared in code/`ma3d.rot`); assets OGG/WAV open formats
cooked per platform (ADR-0026). Subtitles/captions for important
sounds are part of the same system (ADR-0028).
