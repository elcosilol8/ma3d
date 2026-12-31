# ADR-0003: Prefetched local Maven repository in the Phase 0 VM

Date: 2026-12-30
Status: accepted as an environment workaround

## Context

In the Phase 0 VM, egress goes through an authenticated proxy. curl and
Python resolve dependencies fine, but Gradle's HTTP client gets connection
resets during TLS through that proxy (also via a local CONNECT bridge),
while plain Java HTTPS through the same bridge succeeds.

## Decision

`tools/prefetch-deps.py` downloads the pinned artifacts and their transitive
POM dependencies from the official repositories (Maven Central, Gradle
Plugin Portal) into `../local-maven`, verifying published SHA-256/SHA-1
checksums. When that directory exists, build scripts resolve offline from
it via `tools/local-maven.init.gradle`. Otherwise builds use the network
normally. No credentials are written to disk; the proxy stays in the
environment of the prefetch process only.

## Consequences

- Builds in this VM are reproducible offline after one prefetch.
- A clean checkout on a normal network needs no prefetch.
- If the VM network is fixed, delete `../local-maven` and this ADR's
  workaround becomes inert.
