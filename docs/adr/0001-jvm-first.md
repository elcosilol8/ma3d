# ADR-0001: JVM-first Phase 0, KMP/Android deferred

Date: 2026-12-30
Status: accepted for Phase 0

## Context

The mega-prompt specifies Kotlin Multiplatform with JVM desktop first and
Android second. The Phase 0 VM has no Java/Kotlin/Gradle preinstalled and no
Android SDK or emulator. The Phase 0 goal is frozen, tested contracts.

## Decision

Phase 0 modules are Kotlin/JVM (`org.jetbrains.kotlin.jvm`) on JDK 21.
Contract code avoids JVM-only APIs where practical (math, ECS, scene, render
submission, asset ids, Rotlang host values and editor commands use only
Kotlin common-style APIs; `KClass` in the ECS API is the known exception to
revisit). No Android code is written or claimed as verified.

## Consequences

- Gate G0's "Gradle/KMP build" is only partially met: Gradle yes, KMP no.
  This is declared in the Phase 0 report, not hidden.
- Phase 1 must decide the KMP conversion point (before the vertical slice
  grows platform code) and record it as a follow-up ADR.
- Android runtime behavior is unverified until a device/emulator run exists.
