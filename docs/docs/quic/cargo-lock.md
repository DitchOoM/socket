---
sidebar_position: 6
title: The locked Rust crates of libquiche
---

# The locked Rust crates of libquiche

quiche ships no `Cargo.lock`, so a plain `cargo build` resolves the newest compatible version of every crate on the day it runs. Two builds of the
same commit then differ, and a hijacked crate release goes straight into the binaries we publish. So the build uses **one committed lock**,
[`quic-quiche/cargo/Cargo.lock`](https://github.com/DitchOoM/socket/blob/main/quic-quiche/cargo/Cargo.lock).

- A cargo lock covers the whole workspace: every target (macOS, iOS, Android, Linux, Windows) and every feature set (production, qlog, the
  simulation and diagnostic flavours). One file serves all of them.
- `downloadQuicheSource` in `quic-quiche/build.gradle.kts` copies it over the clone's `Cargo.lock` after the patches, and every `cargo` call of the
  build (`build`, `rustc`, `ndk build`) passes `--locked`. A patch that changes a dependency, or a lock that no longer fits `Cargo.toml`, fails the build.
- It is an input of every CI cache of a quiche native (`.github/scripts/quiche-native-inputs.sh`, both scopes) and of the cargo registry caches.
- `THIRD_PARTY_NOTICES/quiche-rust-crates.md` lists the crates that are linked into libquiche. `.github/scripts/check-quiche-crate-notices.py`
  (run by `.github/scripts/tests/quiche-crate-notices.test.sh`, not by Gradle) fails when that list and the lock disagree, when a linked crate gains a dependency
  nobody classified, or when the lock no longer holds the quiche and boring versions `gradle/libs.versions.toml` pins.

## Updating the lock

Do this when `quiche` or `quicheBoringCrate` change, when a crate has a security advisory, or on purpose.

```sh
./gradlew :quic-quiche:prepareQuicheSource                 # clones, patches, copies the current lock in
d=$(sed -n 's/^dir=//p' quic-quiche/build/quiche-source.properties)
(cd "$d" && cargo update -p bytes)                          # one crate; plain `cargo update` takes every newer compatible one
cp "$d/Cargo.lock" quic-quiche/cargo/Cargo.lock
bash .github/scripts/tests/quiche-crate-notices.test.sh     # red: edit the table in quiche-rust-crates.md (and its licence sections) to match
git diff quic-quiche/cargo/Cargo.lock                       # review every changed version
```

After a quiche bump the old lock does not fit, so run `cargo update` without `-p`. Then build and test every native (the lock is part of the cache key,
so CI rebuilds them). Which crates changed belongs in the commit message.

## Scanners

`osv-scanner` reads any file called `Cargo.lock` (`osv-scanner --lockfile quic-quiche/cargo/Cargo.lock`). Dependabot's `cargo` ecosystem needs a
`Cargo.toml` beside the lock, which we do not have (the manifests are quiche's, in the clone), so it cannot see this file; run osv-scanner on it.

## The Rust version

The crates are only half of what is linked into libquiche: the compiler and the Rust standard library (with its own third-party crates, see
`THIRD_PARTY_NOTICES/quiche-rust-crates.md`) come from the toolchain. A floating `stable` would put a different compiler and a different std into
the binary we publish on the day a release is cut. So **one file names the exact version: `rust-toolchain.toml` at the repository root**
(`channel = "1.100.1"`, with `rust-src`).

- rustup reads it, so `cargo`, `cargo-ndk` and every Gradle cargo call (they run inside the repository, or inside the quiche clone under it) use that version.
- `quic-quiche/build.gradle.kts` reads the same file and fails the build before cargo runs when the `rustc` it would use is another version. This covers a cargo that
  rustup does not manage, such as Homebrew's `rust` formula, which ignores rust-toolchain.toml: the message says to install rustup and run
  `rustup toolchain install <version>`, or to put that exact version first on `PATH`.
- Every CI step that installs Rust uses `.github/actions/rust-toolchain`, which installs the file's version and checks `rustc --version`. Nothing else may
  (`.github/scripts/tests/rust-pin.test.sh`).
- The version is part of every native cache key (`.github/scripts/quiche-native-inputs.sh`, both scopes), so a bump rebuilds every native once.
- The "script tests" CI job installs the pinned toolchain and `quiche-crate-notices.test.sh` compares the notice with that toolchain's own `library/Cargo.lock`
  (`--std-lock`), so a version bump that leaves the standard library's third-party list behind is red.

### Updating the Rust version

1. Edit `channel` in `rust-toolchain.toml` (an exact `x.y.z`).
2. Install it (`rustup toolchain install <version>`, which brings `rust-src`) and run
   `python3 .github/scripts/check-quiche-crate-notices.py . --std-lock "$(rustc --print sysroot)/lib/rustlib/src/rust/library/Cargo.lock"`.
   It names every std crate that moved or is new. For each, update the `std-linked` / `std-not-linked` lines and the licence sections of
   `THIRD_PARTY_NOTICES/quiche-rust-crates.md` from the toolchain's `library/vendor/<crate>/LICENSE-*` (the section "How the standard library's third-party list was made" says where each text comes from), and the "Rust 1.x.y" mentions there.
3. Build and test every native (the key moved, so CI rebuilds them all), then the allocation and benchmark gates: a compiler update can change codegen.
4. Put the old and new versions, and which std crates changed, in the commit message.

Dependabot's `rust-toolchain` ecosystem proposes the bump as a pull request; that PR is red until step 2 is done, which is the point.
