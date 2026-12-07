# Reorg baselines (alpha05, commit c1ac56829)

The reorg steps (plan §6) prove themselves against three files made at R0.

| File | What | How a step uses it |
|---|---|---|
| `abi-before-alpha05/` | every module's klib + JVM/Android `.api` dumps (macos and linux) at c1ac56829 | `scripts/reorg/abi-diff.sh` (per-module counts), `--full` (the diff), `--removals-only` (exit 1 if anything was added) |
| `r0-test-inventory-alpha05.tsv` | executed/skipped/failed per CI lane x module x test task, from alpha05's full run 47914418488 | `python3 scripts/test-inventory.py compare docs/reorg/r0-test-inventory-alpha05.tsv AFTER.tsv` fails on any drop or vanished target; make AFTER.tsv with `python3 scripts/test-inventory.py collect DOWNLOADED_ARTIFACTS_DIR -o AFTER.tsv` (`gh run download RUN -p 'junit-summary-*'`) |
| `footprint-before-alpha05.md` | R8 dex / iOS framework / JS bundle size per probe, HTTP probe included, and how to re-run the rig | the budget gate: red above +2 % |
