# Contributing to Ma3d

## Pull request flow (Emanuel's rule)

- New work lands as **stacked pull requests**: each PR targets the previous
  PR in the stack (the first one targets `main`).
- Each PR changes **800-1200 lines of code**. Split larger waves into
  several stacked PRs of that size; group smaller related work until it
  fits the range. Never pad code to reach the range.
- CI must be green on a PR before it merges.
- Merge is always **squash merge**, in stack order. After each squash,
  retarget/rebase the next PR onto `main`.
- The initial import of existing history went directly to `main` as the
  base; everything new follows this rule.

## Quality

- `./tools/ci-local.sh` runs style, ktlint + detekt, compile, tests,
  sample determinism and the line count.
- Versions for every library/tool live in `gradle/libs.versions.toml`.
- No secrets in the repo, ever. The repo is public.
- Honest numbers: functional tested code only, no padding toward the
  700k envelope.

## Governance, language, DCO

Emanuel owns the vision and the Ma3d brand (ADR-0020). Code and docs
are in English; Spanish is a first-class translation of the main
guides. Contributions are open via PR under Apache-2.0 with a
**Developer Certificate of Origin** sign-off — add
`Signed-off-by: Your Name <you@example.com>` to each commit
(`git commit -s`). No CLA. Please follow `CODE_OF_CONDUCT.md`.
