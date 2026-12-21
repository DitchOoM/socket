#!/usr/bin/env bash
#
# The Rust crates the notice lists as linked into libquiche, against quic-quiche/cargo/Cargo.lock. Green on the tree; red on a copy whose
# lock moved a linked crate to another version, whose linked crate gained a dependency nobody classified, whose quiche pin moved, and
# whose lock lost a checksum.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
check="$root/.github/scripts/check-quiche-crate-notices.py"
fail=0
python3 -I "$check" "$root" || { echo "FAIL: tree is not clean"; fail=1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fresh() {
  rm -rf "$work/t"
  mkdir -p "$work/t/quic-quiche/cargo" "$work/t/THIRD_PARTY_NOTICES" "$work/t/gradle"
  cp "$root/quic-quiche/cargo/Cargo.lock" "$work/t/quic-quiche/cargo/"
  cp "$root/THIRD_PARTY_NOTICES/quiche-rust-crates.md" "$work/t/THIRD_PARTY_NOTICES/"
  cp "$root/gradle/libs.versions.toml" "$work/t/gradle/"
}
red() { # $1 = what changed
  if python3 -I "$check" "$work/t" >/dev/null; then echo "FAIL: check stayed green: $1"; fail=1; fi
}
lock="$work/t/quic-quiche/cargo/Cargo.lock"

fresh; python3 -I "$check" "$work/t" || { echo "FAIL: the copy is not clean"; fail=1; }

# red 1: the lock moves bytes to another version
fresh
python3 - "$lock" <<'PY'
import re, sys
p = sys.argv[1]; s = open(p).read()
s2 = re.sub(r'(name = "bytes"\nversion = ")[^"]+', r'\g<1>1.99.0', s, count=1)
assert s2 != s
open(p, "w").write(s2)
PY
red "bytes moved to a version the notice does not list"

# red 2: a linked crate gains a dependency the notice does not classify
fresh
python3 - "$lock" <<'PY'
import sys
p = sys.argv[1]; s = open(p).read()
i = s.index('name = "slab"')
j = s.index("dependencies = [", i) if "dependencies = [" in s[i:s.index("[[package]]", i)] else -1
if j < 0:
    k = s.index("\n\n", i)
    s = s[:k] + '\ndependencies = [\n "some-new-crate",\n]' + s[k:]
else:
    s = s[:j] + 'dependencies = [\n "some-new-crate",' + s[j + len("dependencies = ["):]
open(p, "w").write(s)
PY
red "slab depends on a crate nobody classified"

# red 3: the quiche pin moves
fresh
sed -i.bak -E 's/^quiche = "[^"]*"/quiche = "9.9.9"/' "$work/t/gradle/libs.versions.toml"
red "gradle/libs.versions.toml pins a quiche the lock does not hold"

# red 4: a registry package loses its checksum
fresh
python3 - "$lock" <<'PY'
import sys
p = sys.argv[1]; s = open(p).read()
i = s.index("checksum = ")
j = s.index("\n", i)
open(p, "w").write(s[:i] + s[j + 1:])
PY
red "a checksum was removed from the lock"

[ "$fail" -eq 0 ] && echo "quiche-crate-notices: ok"
exit "$fail"
