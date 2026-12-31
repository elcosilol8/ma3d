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
