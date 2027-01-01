# ADR-0012: Distribution — runtime on Maven, game export contents

Date: 2026-12-31. Status: accepted (Emanuel's packaging direction).

The core is Kotlin/JVM, so the engine runtime (except toolchain and
Studio) ships packaged with the game and must be published to Maven.

- Runtime modules are publishable with `dev.ma3d:*` coordinates,
  correct POMs, and sources/javadoc jars where applicable.
- Signing and staging for Maven Central are prepared and documented;
  actual Central publication waits for Emanuel's Sonatype credentials
  through the secure credential flow (never in chat, never invented).
- GitHub Packages is the prior channel when the token allows it.
- A game export packages only: runtime + Rotlang bytecode + cooked
  assets + platform natives. No toolchain, no editor.

## License (Emanuel, 2026-12-31)

Ma3d is **Apache-2.0 for everything** — engine, Rotlang, Studio and
toolchain — open model, no royalties. Future sustainability via
services/support/hosting/asset store/sponsors; the Ma3d brand belongs
to Emanuel. `LICENSE` (Apache-2.0) and `NOTICE` live at the repo root,
Maven POMs declare Apache-2.0, and dependency licenses were checked
for compatibility (Kotlin/Compose/Skiko/AndroidX Apache-2.0, LWJGL
BSD-3-Clause, JUnit EPL-2.0 test-only).

## Update (Emanuel, 2026-12-31): do not publish yet

**Do not publish Ma3d to Maven yet.** Publishing happens later, when
Emanuel buys the domain (target `ma3d.dev`, namespace `dev.ma3d`).
Until then: no Maven Central, no GitHub Packages, no artifact
publishing of any kind. Dependencies are added manually (local
modules / version catalog / local-maven prefetch). The publishing
infrastructure stays prepared and tested locally (publishToMavenLocal
only), never executed against a remote repository.
