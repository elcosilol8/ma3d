# ADR-0040: IAP and ads as optional platform adapters

Status: accepted (Emanuel, 2026-12-31)

## Decision

In-app purchases and ads are **optional platform adapters** behind a
Rotlang std API, **declared in `ma3d.rot`** per project. If a game
does not declare them, **they do not travel in the export**: no SDKs,
no permissions, no tracking code in the shipped binary. Declaring
them is an explicit, auditable project decision, consistent with
zero telemetry (ADR-0027) and no mandatory account (ADR-0032).

Adapters are leaf modules per platform/store (Google Play, Steam,
etc.); gameplay code calls the std API and handles typed results
(ADR-0029), testable headless with fake adapters (ADR-0037).
