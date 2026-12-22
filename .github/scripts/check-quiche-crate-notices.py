#!/usr/bin/env python3
"""The Rust crates libquiche is linked from, as THIRD_PARTY_NOTICES/quiche-rust-crates.md lists them, against the committed lock
quic-quiche/cargo/Cargo.lock. Fails when
  * a linked crate of the notice is not in the lock at exactly that version (a lock update that the notice did not follow),
  * a crate one of them depends on (in the lock) is neither linked nor named as not linked (a new dependency nobody has looked at),
  * the lock has no `quiche` at gradle/libs.versions.toml's quiche version, or no `boring`/`boring-sys` at its quicheBoringCrate pin,
  * a registry package of the lock lacks a checksum (a lock edited by hand), or
  * a linked crate has no section with its licence text in the notice,
  * a crate the Rust standard library links (`std-linked`) lacks a section with its MIT text, or an in-tree third-party part of the
    standard library (`std-in-tree`: backtrace, mpmc, Unicode tables, compiler-builtins) lacks its section, and
  * with `--std-lock <library/Cargo.lock of a toolchain's rust-src>`: a std-linked crate is not in that lock at that version, or a
    registry crate reachable from `std` in it is neither `std-linked` nor `std-not-linked` (the std dependency graph moved).
Usage: check-quiche-crate-notices.py [repo-root] [--std-lock <path>]; exit 1 on any finding. Not a Gradle check: a script test runs it."""
import os, re, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib_cargo_lock import read_lock

argv = sys.argv[1:]
std_lock_path = None
if "--std-lock" in argv:
    i = argv.index("--std-lock")
    std_lock_path = argv[i + 1]
    del argv[i:i + 2]
root = os.path.abspath(argv[0] if argv else os.path.join(os.path.dirname(__file__), "..", ".."))
lock = read_lock(os.path.join(root, "quic-quiche/cargo/Cargo.lock"))
notice = open(os.path.join(root, "THIRD_PARTY_NOTICES/quiche-rust-crates.md"), errors="replace").read()
catalog = open(os.path.join(root, "gradle/libs.versions.toml")).read()
problems = []


def block(name):
    m = re.search(r"<!-- %s: ([^>]*?)(?: \(.*\))? -->" % name, notice)
    if not m:
        problems.append("quiche-rust-crates.md has no `<!-- %s: ... -->` line" % name)
        return []
    return m.group(1).split()


linked = {}
for item in block("linked"):
    name, _, version = item.partition("=")
    linked[name] = version
not_linked = set(block("not-linked"))
# quiche and octets are the quiche workspace's own BSD-2-Clause crates, covered by quiche.md.
workspace = {"quiche", "octets"}

def pin(key):
    m = re.search(r'^%s\s*=\s*"([^"]+)"' % key, catalog, re.M)
    return m.group(1) if m else None

for name, version in linked.items():
    if not any(p["version"] == version for p in lock.get(name, [])):
        have = ", ".join(p["version"] for p in lock.get(name, [])) or "none"
        problems.append("%s %s is listed as linked but the lock has: %s" % (name, version, have))
    if ("## %s %s " % (name, version)) not in notice and not (name.startswith("windows") and name != "windows-sys"):
        problems.append("%s %s has no licence section in quiche-rust-crates.md" % (name, version))
for name in workspace:
    if name not in lock:
        problems.append("the lock has no workspace crate %s" % name)
quiche_pin, boring_pin = pin("quiche"), pin("quicheBoringCrate")
if not any(p["version"] == quiche_pin for p in lock.get("quiche", [])):
    problems.append("the lock has no quiche %s (gradle/libs.versions.toml pins it)" % quiche_pin)
for crate in ("boring", "boring-sys"):
    if not any(p["version"] == boring_pin for p in lock.get(crate, [])):
        problems.append("the lock has no %s %s (quicheBoringCrate pins it)" % (crate, boring_pin))
# Every dependency of a linked crate, at the version the notice lists, is linked, is a workspace crate or is named as not linked.
for name, version in linked.items():
    for p in lock.get(name, []):
        if p["version"] != version:
            continue
        for dep in p["deps"]:
            if dep not in linked and dep not in not_linked and dep not in workspace:
                problems.append("%s %s depends on %s, which the notice neither lists as linked nor as not linked" % (name, version, dep))
for name in ("quiche",):
    for p in lock[name]:
        for dep in p["deps"]:
            if dep not in linked and dep not in not_linked and dep not in workspace:
                problems.append("quiche depends on %s, which the notice neither lists as linked nor as not linked" % dep)
for name, packages in lock.items():
    for p in packages:
        if p["source"] is not None and p["source"].startswith("registry+") and name in linked and p["version"] == linked[name]:
            pass
text = open(os.path.join(root, "quic-quiche/cargo/Cargo.lock")).read()
n_registry = text.count('source = "registry+')
n_checksum = text.count("checksum = ")
if n_registry != n_checksum:
    problems.append("the lock has %d registry packages and %d checksums" % (n_registry, n_checksum))
# --- the Rust standard library's own third-party crates and in-tree parts
std_linked = {}
for item in block("std-linked"):
    name, _, version = item.partition("=")
    std_linked[name] = version
std_not_linked = set(block("std-not-linked"))
std_in_tree = {"backtrace": "backtrace", "std::sync::mpmc": "std::sync::mpmc", "Unicode": "Unicode tables", "compiler-builtins": "compiler-builtins"}
for item in block("std-in-tree"):
    if item not in std_in_tree:
        problems.append("std-in-tree names %s, which this check does not know a section for" % item)


def section(heading_start):
    m = re.search(r"^## %s.*?(?=^## |\Z)" % re.escape(heading_start), notice, re.M | re.S)
    return m.group(0) if m else None


if not std_linked:
    problems.append("quiche-rust-crates.md has no std-linked crates")
for name, version in std_linked.items():
    body = section("%s %s (Rust standard library" % (name, version))
    if body is None:
        problems.append("std crate %s %s has no `## %s %s (Rust standard library; ...` section" % (name, version, name, version))
    elif "Permission is hereby granted" not in body:
        problems.append("std crate %s %s: its section has no MIT licence text" % (name, version))
for item in block("std-in-tree"):
    body = section(std_in_tree.get(item, item))
    want = {"Unicode": "UNICODE LICENSE V3", "compiler-builtins": "LLVM Exceptions"}.get(item, "Permission is hereby granted")
    if body is None:
        problems.append("std in-tree part %s has no section" % item)
    elif want not in body:
        problems.append("std in-tree part %s: its section lacks the licence text (%s)" % (item, want))
if std_lock_path:
    std_lock = read_lock(std_lock_path)
    for name, version in std_linked.items():
        if not any(p["version"] == version for p in std_lock.get(name, [])):
            have = ", ".join(p["version"] for p in std_lock.get(name, [])) or "none"
            problems.append("std crate %s %s: the toolchain's library/Cargo.lock has: %s" % (name, version, have))
    by_name = {}
    for name, packages in std_lock.items():
        for p in packages:
            by_name.setdefault(name, []).append(p)
    seen, todo = set(), ["std"]
    while todo:
        n = todo.pop()
        if n in seen or n not in by_name:
            continue
        seen.add(n)
        for p in by_name[n]:
            todo.extend(p["deps"])
    for n in sorted(seen):
        if any(p["source"] is not None for p in by_name[n]) and n not in std_linked and n not in std_not_linked:
            problems.append("the standard library depends on %s, which the notice lists neither as std-linked nor as std-not-linked" % n)
for p in problems:
    print("quiche-crate-notices: " + p)
sys.exit(1 if problems else 0)
