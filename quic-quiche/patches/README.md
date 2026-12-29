# quiche patches

`:quic-quiche` builds Cloudflare's quiche from source with these patches on top. One file per patch, applied in the order
of `series`, by `git apply`: a hunk that does not match exactly fails the patch (no fuzz), and the build stops naming it.

- `series` lists the files in the order they apply. A second column names the libraries a file is for (`production`,
  `sim`, `diag`; comma-separated), none means all three. `sim/` and `diag/` hold what only the simulation library
  (`:quic-quiche-sim`) or the diagnostic one gets. The build fails on a listed file that is missing and on a `.patch`
  file that is not listed.
- Each file starts with a header (`Patch:`, `For:`, `Proof:`, `Kind:`, `Order:`), then the notes the patch had as a Kotlin
  function, then a `---` line and the diff. `git apply` ignores everything before the first `diff --git`. `unknown` means
  that the old comments did not say.
- A few patches edit text that another patch edits or appends beside, so they only apply in order (the `Order:` line says
  which). `sim/0027-early-data-reason-ffi.patch` and `sim/0081-path-state-ffi.patch` are the same change as their
  numbered twins with the context of the simulation tree, where a sim-only patch had already added text at the same
  place: one file cannot carry both contexts.
- The patches are an input of every native build: `quichePatchDigest` in `quic-quiche/build.gradle.kts` and
  `.github/scripts/quiche-native-inputs.sh` hash `series` and every `.patch` file, so an edit rebuilds the natives.
  This README and `tools/` are not inputs.
- `0001-boring-crate-pin.patch` pins `boring` to the version in `gradle/libs.versions.toml` (`quicheBoringCrate`); the build
  fails if the two disagree, so a bump of the catalog is an edit of that file too.

## Upstream guards

`upstream-guards` (tab-separated, its header explains the columns) is what the old Kotlin patches checked besides their anchors:
text that must be ABSENT from the untouched quiche (upstream added what the patch adds), text that must be PRESENT exactly once
(upstream moved or fixed the spot), and for every patch with such a check the tests to KEEP if the patch is deleted. The build and
`tools/apply.sh` both run `tools/CheckGuards.java` (a JDK is the only need) once on the untouched tree before the series applies;
a guard that fires names the patch and says: delete it, keep these tests. A patch of `series` without a row fails the same check. A patch that no longer applies prints the same advice.
The list only checks, it changes no byte of the patched tree, so it is not part of the cache key.

## quiche's own tests

`.github/scripts/quiche-rust-tests.sh <empty folder>` clones quiche, applies the series and runs `cargo test --lib --features qlog`: quiche's own suite
and the tests our patches add to it. A job of `build-linux.yaml` runs it. The tests our patches turn red are listed in `upstream-tests-red`, each with the
patch, what the test expects and why we do otherwise. A new red test fails the run, and so does a listed one that is green. The tests our
patches add are listed in `upstream-tests-ours`, one row per test with its patch: a listed test that did not run fails the run, and so
does an added one without a row. `upstream-tests-total` is the number of tests in all, each case of a parametrised test counted: any other number fails the
run, so a lost case or a lost test of quiche is seen. Whoever adds a patch with tests changes it. None of the three is an input of the native builds.

## The folder `multipath/`

RFC 10069, written new, one file a step, last in `series` and for all three libraries: whoever refits the patches above it does so without it. Off by
default. `multipath/same-packets.sh <empty folder>` shows that nothing changes on the wire while it is off: the same runs on two trees, with and
without the folder, packet by packet. `multipath/same-cost.sh <empty folder>` shows that a packet costs the same then: both trees are built as
ours ship, and the instructions of sending and of receiving a packet are counted, not timed; above 1.5 % more it is red, and CI runs it.
`multipath/interop/run.sh <patched tree> <noq tree>` runs it against noq over loopback,
`multipath/interop/run-picoquic.sh` against picoquic, and `multipath/fuzz/run.sh <patched tree> <seconds> [path_frames|path_states]` fuzzes its frames,
or its paths in any order. Its tests are named by the section of the RFC they are for; those with more than one path run over simulated
networks on a clock of their own.

## Tools (plain bash and git, no other dependency)

- `tools/apply.sh <tree> [production|sim|diag] [--keep-going] [--before <file>]` applies the series to a quiche checkout, the
  way the build does. `--keep-going` applies everything it can and lists the patches that failed.
- `tools/try-newer-quiche.sh <tag>` clones that tag and runs `apply.sh --keep-going` for the three libraries: the list of
  patches a newer quiche breaks.
- `tools/CheckGuards.java check <untouched tree> upstream-guards` runs the guards alone.
- `tools/save.sh <tree> <file>` writes an edit of a tree back into a patch file.
- `tools/tree-digest.py <tree>` one SHA-256 over a patched tree (every path, executable bit and byte; not `.git`, `target/`
  or the stamp). Two trees with the same digest build the same libraries.

## Change a patch

1. `git clone --branch 0.30.2 https://github.com/cloudflare/quiche.git /tmp/q && tools/apply.sh /tmp/q --before 0049-handshake-pto-ceiling.patch`
2. `cd /tmp/q && git add -A && git -c user.name=x -c user.email=x@x commit -qm base`, then `git apply` the patch itself
   (`<repo>/quic-quiche/patches/0049-handshake-pto-ceiling.patch`) and edit the Rust.
3. `tools/save.sh /tmp/q patches/0049-handshake-pto-ceiling.patch`, then fix the header by hand if the purpose changed.
4. `tools/apply.sh <fresh clone> --keep-going` (all three libraries): patches after it may need their context refitted the
   same way. Run the patch's test (`Proof:`), then the rest of `:quic-quiche:jvmTest`.

## Try a newer quiche

`tools/try-newer-quiche.sh <tag>` lists what does not apply. Refit each listed patch as above, in order; when all apply, set
`quiche`, `quicheSha256` and the Cargo.lock (`docs/docs/quic/cargo-lock.md`) in the catalog.
