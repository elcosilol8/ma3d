# ADR-0020: Language and governance

Status: accepted (Emanuel, 2026-12-31)

## Decision

- **Code and documentation in English**; Spanish is a first-class
  translation of the main guides (getting started, Rotlang guide,
  Studio manual), kept in sync per release.
- **Governance**: Emanuel owns the vision and the Ma3d brand.
  Contributions are open via PR with **DCO** sign-off
  (`Signed-off-by`), a code of conduct, and **no heavy CLA**.
  Area maintainers if/when it grows.

## Consequences

- `CONTRIBUTING.md` documents DCO + PR rules (800-1200 line chained
  PRs are the internal wave process; external PRs: focused, tested,
  CI green, squash merge).
- `CODE_OF_CONDUCT.md` at repo root.
- i18n EN/ES already exists in the engine; guides gain `docs/es/`
  translations as they stabilize.
