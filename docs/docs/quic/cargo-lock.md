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
