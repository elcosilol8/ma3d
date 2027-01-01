# ADR-0027: Zero telemetry

Status: accepted (Emanuel, 2026-12-31)

## Decision

**Zero telemetry in Ma3d, no exceptions.** Neither Studio nor the
runtime/games send telemetry. No opt-in system is built either: the
code path does not exist, so it cannot be turned on by accident,
configuration or a future default change.

Local diagnostics (profiler, logs, crash dumps the user chooses to
share manually) stay local. Crash reporting, if a game wants it, is
the game's own code — not an engine feature phoning home.

## Consequences

- Any existing consent-based telemetry model from early phases is
  removed or reduced to local-only diagnostics; nothing network-bound
  is added to Studio/toolchain/runtime for analytics.
- Executed in wave 5 (ADR-0042): the `telemetry` module, its
  settings entry and its Maven description are deleted. Local
  diagnostics remain: `ma3d doctor`, structured check diagnostics,
  the LSP `--log-file` and AOT export reports.
