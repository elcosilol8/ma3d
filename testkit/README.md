# testkit

Manual clock, seeded RNG with independent streams, fake render backend,
epsilon assertions. Production code must not depend on this module.

## Wave 9 structured fuzzing

ByteMutator (named strategies + Rotlang dictionary), ddmin
CorpusMinimizer, checksummed SeedCorpus, DifferentialTester,
ReplayDivergenceFinder, FlakinessProbe, coverage-guided
BudgetedFuzzer, SeedSweep and PropertyShrinker — all seeded and
reproducible. Bench wave 9 adds scaling fits, percentiles, frame
pacing, checksummed baselines, regression suites and the
reference-workload catalog.
