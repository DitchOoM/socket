#!/usr/bin/env bash
#
# The Rust crates the notice lists as linked into libquiche, against quic-quiche/cargo/Cargo.lock. Green on the tree; red on a copy whose
# lock moved a linked crate to another version, whose linked crate gained a dependency nobody classified, whose quiche pin moved, and
# whose lock lost a checksum. The Rust standard library's third-party crates and in-tree parts are checked the same way: red when a
# std crate's section or MIT text is gone, an in-tree part's section is gone, a toolchain's library/Cargo.lock moved a std crate or gained a
# dependency nobody classified; green against a lock built from the notice itself, and against the installed toolchain's own lock when it
# has the rust-src component.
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
red() { # $1 = what changed; the finding is printed so a red for the wrong reason is visible
  local out
  if out="$(python3 -I "$check" "$work/t")"; then echo "FAIL: check stayed green: $1"; fail=1; else echo "red ok ($1): $(printf '%s' "$out" | head -1)"; fi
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

# --- the Rust standard library's third-party crates and in-tree parts
notice="$work/t/THIRD_PARTY_NOTICES/quiche-rust-crates.md"
stdlock="$work/std.lock"
# a library/Cargo.lock shaped like the toolchain's, built from the notice's own std lists: std depends on every linked crate,
# every classified-not-linked crate, and one in-tree package
python3 - "$root/THIRD_PARTY_NOTICES/quiche-rust-crates.md" "$stdlock" <<'PY'
import re, sys
n = open(sys.argv[1]).read()
def block(name):
    return re.search(r"<!-- %s: ([^>]*?)(?: \(.*\))? -->" % name, n).group(1).split()
linked = [x.split("=") for x in block("std-linked")]
not_linked = block("std-not-linked")
out = []
def pkg(name, version, source, deps):
    out.append("[[package]]\nname = \"%s\"\nversion = \"%s\"\n" % (name, version) + ('source = "registry+https://github.com/rust-lang/crates.io-index"\n' if source else "") +
               ("dependencies = [\n" + "".join(' "%s",\n' % d for d in deps) + "]\n" if deps else ""))
pkg("std", "0.0.0", False, [n for n, _ in linked] + not_linked + ["core"])
pkg("core", "0.0.0", False, [])
for name, version in linked:
    pkg(name, version, True, [])
for name in not_linked:
    pkg(name, "1.0.0", True, [])
open(sys.argv[2], "w").write("\n".join(out))
PY
stdcheck() { python3 -I "$check" "$work/t" --std-lock "$stdlock"; }
fresh
stdcheck || { echo "FAIL: the notice's std lists do not match a lock built from them"; fail=1; }
std_red() { # $1 = what changed
  local out
  if out="$(stdcheck)"; then echo "FAIL: check stayed green: $1"; fail=1; else echo "red ok ($1): $(printf '%s' "$out" | head -1)"; fi
}

# red 5: a std crate's version moves in the toolchain's lock
fresh; cp "$stdlock" "$work/std.lock.keep"
sed -i.bak -E '/name = "hashbrown"/{n;s/version = "[^"]+"/version = "9.9.9"/;}' "$stdlock"
std_red "the toolchain's lock moved hashbrown"
cp "$work/std.lock.keep" "$stdlock"

# red 6: std gains a registry dependency nobody classified
fresh
python3 - "$stdlock" <<'PY'
import sys
p = sys.argv[1]; s = open(p).read()
s = s.replace('dependencies = [\n "addr2line",', 'dependencies = [\n "brand-new-crate",\n "addr2line",', 1)
s += '\n[[package]]\nname = "brand-new-crate"\nversion = "1.0.0"\nsource = "registry+https://github.com/rust-lang/crates.io-index"\n'
open(p, "w").write(s)
PY
std_red "std depends on a crate the notice does not classify"
cp "$work/std.lock.keep" "$stdlock"

# red 7: a std crate loses its section
fresh
python3 - "$notice" <<'PY'
import re, sys
p = sys.argv[1]; s = open(p).read()
s2 = re.sub(r"^## memchr 2\.8\.3 \(Rust standard library.*?(?=^## )", "", s, count=1, flags=re.M | re.S)
assert s2 != s
open(p, "w").write(s2)
PY
red "the memchr section is gone"

# red 8: a std crate's section keeps its heading but loses the MIT text
fresh
python3 - "$notice" <<'PY'
import re, sys
p = sys.argv[1]; s = open(p).read()
s2 = re.sub(r"(^## gimli 0\.34\.0 \(Rust standard library[^\n]*\n).*?(?=^## )", r"\1\n", s, count=1, flags=re.M | re.S)
assert s2 != s
open(p, "w").write(s2)
PY
red "the gimli section has no licence text"

# red 9: the Unicode tables' section is gone
fresh
python3 - "$notice" <<'PY'
import re, sys
p = sys.argv[1]; s = open(p).read()
s2 = re.sub(r"^## Unicode tables of core.*?(?=^## )", "", s, count=1, flags=re.M | re.S)
assert s2 != s
open(p, "w").write(s2)
PY
red "the Unicode section is gone"

# green against the installed toolchain's own lock, when it has rust-src (CI's `stable` moves; a drift there is a finding to act on)
sysroot="$(rustc --print sysroot 2>/dev/null || true)"
if [ -n "$sysroot" ] && [ -f "$sysroot/lib/rustlib/src/rust/library/Cargo.lock" ]; then
  fresh
  python3 -I "$check" "$work/t" --std-lock "$sysroot/lib/rustlib/src/rust/library/Cargo.lock" || { echo "FAIL: the installed toolchain's std lock disagrees with the notice"; fail=1; }
else
  echo "quiche-crate-notices: no rust-src on this machine; the toolchain-lock comparison was skipped"
fi

[ "$fail" -eq 0 ] && echo "quiche-crate-notices: ok"
exit "$fail"
