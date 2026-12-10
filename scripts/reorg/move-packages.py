#!/usr/bin/env python3
"""Moves Kotlin packages: the 5.0 reorganisation's step R5, driven by packages.tsv beside this file.

  move-packages.py STEP...      apply these steps of packages.tsv to the checkout (git mv + rewrite)
  move-packages.py --public [STEP...]
                                print the public names every step (or the STEPs) moved, as rows of
                                docs/migration/5.0-reorg.tsv (run on the tree BEFORE the steps)

A step's rows say which files move (`package` = every file of a module in that package, `file` = one file name of a
module in that package) and which single declarations are cut out of a file that stays (`decl`). For every file that
moved or names something that moved it rewrites the package line and the imports, adds the import a same-package name
now needs, and rewrites qualified names (a.b.C and a/b/C) in comments, strings, scripts, workflows and baseline
profiles. Run ktlintFormat after it: import order and an import that turned out unused are its job. What it cannot see
is a package named without a declaration (`a.b.*` in a test filter): grep for the old package afterwards.
"""
import os, re, subprocess, sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
# Recorded evidence and generated dumps keep the names they were made with.
FROZEN_ALWAYS = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|\.api$|^\.github/scripts/tests/migrate-consumer")
FROZEN_DATA = re.compile(r"/resources/|/fixtures/|\.trace$|package-lock")
FROZEN = type("Frozen", (), {"search": staticmethod(lambda path: bool(FROZEN_ALWAYS.search(path)) or (bool(FROZEN_DATA.search(path)) and not path.endswith(".kt") and "/META-INF/services/" not in path))})
MODIFIERS = (r"(?:(?:public|internal|private|protected|expect|actual|sealed|abstract|open|final|value|data|enum|annotation|"
             r"inline|suspend|fun|const|lateinit|external|tailrec|operator|infix|override)\s+|@[\w.:]+(?:\([^()\n]*\))?\s+)*")
DECL = re.compile(r"^(" + MODIFIERS + r")(class|interface|object|fun|val|var|typealias)\s+(.*)$")


class Decl:
    """`receiver`: the type an extension function or property is on, "" for anything else."""
    def __init__(self, name, callable_, receiver, vis):
        self.name, self.callable, self.receiver, self.vis = name, callable_, receiver, vis


def declarations(text):
    """The top-level declarations of a Kotlin file: what sits at column 0 outside comments."""
    out, comment = [], False
    lines = text.split("\n")
    for i, line in enumerate(lines):
        if comment:
            comment = "*/" not in line
            continue
        if line.startswith("/*"):
            comment = "*/" not in line
            continue
        m = DECL.match(line)
        if not m:
            continue
        modifiers, kind, rest = m.groups()
        vis = next((v for v in ("private", "internal") if v in modifiers.split()), "public")
        if kind in ("class", "interface", "object", "typealias"):
            n = re.match(r"`?(\w+)", rest)
            if n:
                out.append(Decl(n.group(1), False, "", vis))
            continue
        rest = " ".join([rest] + [l.strip() for l in lines[i + 1:i + 6]])
        if rest.startswith("<"):  # type parameters
            depth = 0
            for j, c in enumerate(rest):
                depth += (c == "<") - (c == ">" and rest[j - 1] != "-")
                if depth == 0:
                    break
            rest = rest[j + 1:].lstrip()
        head = re.match(r"((?:\([^)]*\)|[\w`]+(?:<[^=(]*?>)?\??)\.)*`?(\w+)`?\s*(?:[(:=<]|by\b|get\(|$| )", rest)
        if head:
            out.append(Decl(head.group(2), True, rest[:head.start(2)].strip("`."), vis))
    return out


class KFile:
    def __init__(self, path):
        self.path = path
        self.text = open(os.path.join(ROOT, path), encoding="utf-8").read()
        m = re.search(r"^package\s+([\w.]+)", self.text, re.M)
        self.pkg = m.group(1) if m else ""
        head, _, tail = path.partition("src/")
        self.module = head.rstrip("/") or "."
        sourceset = tail.split("/")[0]
        self.test = "Test" in sourceset or sourceset in ("test", "loopbackShared", "seamFakes", "http3SendRig", "image")
        self.decls = declarations(self.text)
        self.new = self.pkg
        self.base = os.path.basename(path)

    def facade(self):
        jvm = re.search(r'@file:JvmName\("(\w+)"\)', self.text)
        return jvm.group(1) if jvm else self.base[:-3].replace(".", "_").replace("-", "_") + "Kt"


def tracked():
    return subprocess.check_output(["git", "ls-files"], cwd=ROOT, text=True).split("\n")


def cut(text, name):
    """(the text without top-level declaration `name`, the declaration with its KDoc and annotations)."""
    lines = text.split("\n")
    at = next(i for i, l in enumerate(lines) if (m := DECL.match(l)) and m.group(2) != "fun" and re.match(name + r"\b", m.group(3)))
    start = at
    while lines[start - 1].strip():
        start -= 1
    end, depth, opened = at, 0, False
    while True:
        code = re.sub(r'"(?:\\.|[^"\\])*"|//.*', "", lines[end])
        depth += sum(code.count(c) for c in "({") - sum(code.count(c) for c in ")}")
        nxt = lines[end + 1] if end + 1 < len(lines) else ""
        if depth == 0 and not re.match(r"\s*(:|\{|\)|,)", nxt) and not nxt.startswith(" "):
            break
        end += 1
    return "\n".join(lines[:start] + lines[end + 2:]), "\n".join(lines[start:end + 1])


def split_decls(rows):
    """Cuts the `decl` rows' declarations into files of their own in the old package; they then move as files do."""
    made = {}
    for module, pkg, (file, name), new, target in rows:
        src = next(p for p in tracked() if os.path.basename(p) == file and (p.startswith("src/") if module == "." else f"{module}/" in p + "/") and "Main/" in p
                   and re.search(r"^package " + re.escape(pkg) + "$", open(os.path.join(ROOT, p)).read(), re.M))
        text = open(os.path.join(ROOT, src)).read()
        rest, body = cut(text, name)
        out = os.path.join(os.path.dirname(src), target)
        if out not in made:
            header = text[:re.search(r"^package .*$", text, re.M).end()]
            header += "\n\n" + "\n".join(re.findall(r"^import .*$", text, re.M)) + "\n"
            made[out] = [header]
        made[out].append(body)
        open(os.path.join(ROOT, src), "w").write(re.sub(r"\n{3,}", "\n\n", rest).rstrip("\n") + "\n")
    for out, parts in made.items():
        open(os.path.join(ROOT, out), "w").write("\n".join(p.rstrip("\n") + "\n" for p in parts))
        subprocess.check_call(["git", "add", out], cwd=ROOT)
    return made


def identifiers(text):
    """(bare names, names after a dot) the code or a KDoc link uses."""
    body = re.sub(r"^(package|import) .*$", "", text, flags=re.M)
    doc = " ".join(re.findall(r"\[([A-Za-z_][\w.]*)\]", body))
    code = re.sub(r"/\*.*?\*/", " ", body, flags=re.S)
    code = re.sub(r"(?<!:)//.*", " ", code) + " " + doc
    return set(re.findall(r"(?<![\w@])(?<![^.]\.)(?:@)?`?([A-Za-z_]\w*)", code)) | set(re.findall(r"@(?:file:|get:|field:)?([A-Za-z_]\w*)", code)) \
        | set(re.findall(r"::([A-Za-z_]\w*)", code)), set(re.findall(r"\.\s*([A-Za-z_]\w*)", code))


def load(steps):
    rows = []
    for line in open(os.environ.get("PACKAGES_TSV") or os.path.join(HERE, "packages.tsv")):
        if line.startswith("#") or not line.strip():
            continue
        step, kind, module, pkg, what, new, *target = line.rstrip("\n").split("\t")
        if steps is None or step in steps:
            rows.append((kind, module, pkg, what, new, target[0] if target else ""))
    return rows


def plan(rows):
    files = [KFile(p) for p in tracked() if p.endswith(".kt") and not p.startswith("docs/") and os.path.exists(os.path.join(ROOT, p))]
    for kind, module, pkg, what, new, _ in rows:
        hit = False
        for f in files:
            if f.module != module or f.pkg != pkg:
                continue
            if kind == "package" and f.new == f.pkg or kind == "file" and f.base == what:
                f.new, hit = new, True
        if not hit and kind != "decl":
            sys.exit(f"packages.tsv: no file matches {kind} {module} {pkg} {what}")
    table = defaultdict(list)  # (old package, name) -> [(module, test, new package, decl)]
    for f in files:
        for d in f.decls:
            if d.vis != "private":
                table[f.pkg, d.name].append((f.module, f.test, f.new, d))
    return files, table


def visible(entries, f):
    """What a name in `f` can be: its own module's (a test's only in a test), else another's public API."""
    own = [e for e in entries if e[0] == f.module and (f.test or not e[1])]
    return own or [e for e in entries if not e[1] and e[3].vis == "public"]


def import_order(entry):
    """ktlint's order: everything else, java, javax, kotlin, aliases."""
    path, alias = entry
    root = path.split(".")[0]
    return (bool(alias), {"java": 1, "javax": 2, "kotlin": 3}.get(root, 0), path)


def rewrite_kotlin(f, table, packages):
    imports = re.findall(r"^import\s+([\w.`]+(?:\.\*)?)((?:\s+as\s+\w+)?)$", f.text, re.M)
    new, changed, simple = [], False, set()
    for path, alias in imports:
        parts = path.split(".")
        simple.add(alias.split()[-1] if alias else parts[-1])
        hit = None
        if parts[-1] == "*" and ".".join(parts[:-1]) in packages:
            pkg = ".".join(parts[:-1])
            targets = sorted({e[2] for (p, _), es in table.items() if p == pkg for e in visible(es, f)})
            new += [(f"{t}.*", "") for t in targets]
            changed |= targets != [pkg]
            continue
        for i in range(len(parts) - 1, 0, -1):
            entries = table.get((".".join(parts[:i]), parts[i]))
            if entries:
                hit = (i, visible(entries, f) or entries)
                break
        if not hit:
            new.append((path, alias))
            continue
        i, entries = hit
        for target in sorted({e[2] for e in entries}):
            if target == f.new and i == len(parts) - 1 and not alias:
                changed = True
                continue
            moved = ".".join([target] + parts[i:])
            changed |= moved != path
            new.append((moved, alias))
    bare, dotted = identifiers(f.text)
    for name in sorted((bare | dotted) - simple - {d.name for d in f.decls}):
        wanted = set()
        for module, test, target, d in visible(table.get((f.pkg, name), []), f):
            # An extension on a companion is called on the type's name, so a file without that name calls something else.
            companion = d.receiver.endswith(".Companion") and d.receiver.split(".")[0] not in bare
            # An extension is called on an explicit receiver (dotted) or, inside a lambda or class with that receiver, by
            # its bare name as a call.
            implicit = bool(d.receiver) and name in bare and re.search(r"(?<![\w.])" + re.escape(name) + r"\s*[({]", f.text) \
                and not re.search(r"\b(?:val|var|fun)\s+" + re.escape(name) + r"\b", f.text)
            # A member of the file's own class that shares the extension's name is not a use of the extension.
            member = d.callable and name not in dotted and not re.search(r"(?<![\w])" + re.escape(name) + r"\s*\(", f.text) \
                and re.search(r"\b(?:val|var)\s+" + re.escape(name) + r"\b", f.text)
            if (name in (dotted if d.receiver else bare) or implicit) and not companion and not member:
                wanted.add(target)
        for target in wanted - {f.new}:
            new.append((f"{target}.{name}", ""))
            changed = True
    text = f.text
    if changed:
        block = "\n".join(f"import {p}{a}" for p, a in sorted(set(new), key=import_order))
        text = re.sub(r"^import .*\n", "", text, flags=re.M)
        text = re.sub(r"^(package .*)\n+", lambda m: m.group(1) + "\n\n" + (block + "\n\n" if block else ""), text, count=1, flags=re.M)
    if f.new != f.pkg:
        text = re.sub(r"^package .*$", "package " + f.new, text, count=1, flags=re.M)
    return text


def qualified(table, files):
    """(regex, replacement) for every name that moved to exactly one package, written a.b.C or a/b/C."""
    names = defaultdict(lambda: defaultdict(set))
    for (pkg, name), entries in table.items():
        for e in entries:
            names[pkg][name].add(e[2])
    for f in files:
        if any(d.callable for d in f.decls):
            names[f.pkg][f.facade()].add(f.new)
        names[f.pkg][f.base[:-3]].add(f.new)
    out = []
    for pkg, by in names.items():
        moved = {n: next(iter(t)) for n, t in by.items() if t != {pkg} and len(t) == 1}
        for n, t in by.items():
            if len(t) > 1:
                print(f"note: {pkg}.{n} became {sorted(t)}; qualified uses are left as they are", file=sys.stderr)
        if moved:
            alt = "|".join(sorted(map(re.escape, moved), key=len, reverse=True))
            to = lambda sep, moved=moved: lambda m: moved[m.group(2)].replace(".", sep) + m.group(1) + m.group(2)
            # ktlint wraps a long qualified name before a dot.
            out.append((re.compile(r"(?<![\w])(?<![^.]\.)" + re.escape(pkg) + rf"(\s*\.)({alt})(?!\w)"), to(".")))
            out.append((re.compile(r"(?<![a-z])" + re.escape(pkg.replace(".", "/")) + rf"(/)({alt})(?!\w)"), to("/")))
            # JNI symbol names (Java_com_ditchoom_..._Class_method) spell the package with underscores.
            out.append((re.compile(r"(?<![a-z])" + re.escape(pkg.replace(".", "_")) + rf"(_)({alt})(?![A-Za-z0-9])"), to("_")))
    return out


def main():
    if sys.argv[1:2] == ["--public"]:
        only = set(sys.argv[2:]) or None
        files, table = plan([r for r in load(only) if r[0] != "decl"])
        decl = {(m, p, w.split(":")[1]): n for k, m, p, w, n, _ in load(only) if k == "decl"}
        rows = set()
        for f in files:
            if f.new != f.pkg and not f.test and any(d.callable and d.vis == "public" for d in f.decls):
                rows.add(("facade", f"{f.pkg}.{f.facade()}", f"{f.new}.{f.facade()}"))
            for d in f.decls:
                new = decl.get((f.module, f.pkg, d.name), f.new)
                if new != f.pkg and not f.test and d.vis == "public":
                    rows.add(("member" if d.callable else "type", f"{f.pkg}.{d.name}", f"{new}.{d.name}"))
        print("\n".join("\t".join(r) for r in sorted(rows, key=lambda r: (["type", "member", "facade"].index(r[0]), r[1:]))))
        return
    if not sys.argv[1:]:
        sys.exit(__doc__)
    rows = load(set(sys.argv[1:]))
    split_decls([(m, p, w.split(":"), n, t) for k, m, p, w, n, t in rows if k == "decl"])
    rows += [("file", m, p, t, n, "") for k, m, p, w, n, t in rows if k == "decl"]
    rows = list(dict.fromkeys(r for r in rows if r[0] != "decl"))
    files, table = plan(rows)
    packages = {f.pkg for f in files}
    names = qualified(table, files)
    # A package that moved whole is also rewritten where only the package is named (a test filter, a build script, a
    # proguard rule): a.b.* and a/b/ . Packages split over several targets are left to the names above.
    where = defaultdict(set)
    for f in files:
        where[f.pkg].add(f.new)
    whole = sorted((p for p, n in where.items() if len(n) == 1 and n != {p} and p.startswith("com.ditchoom.")), key=len, reverse=True)
    target = {p: next(iter(where[p])) for p in whole}
    if whole:
        dotted = re.compile(r"(?<![\w.])(" + "|".join(map(re.escape, whole)) + r")(?![\w])")
        slashed = re.compile(r"(?<![\w.])(" + "|".join(re.escape(p.replace(".", "/")) for p in whole) + r")(?![\w])")
        names.append((dotted, lambda m: target[m.group(1)]))
        names.append((slashed, lambda m: target[m.group(1).replace("/", ".")].replace(".", "/")))
    clash = defaultdict(set)
    for f in files:
        clash[f.new, f.base, f.test].add(f.module)
    for (pkg, base, _), mods in sorted(clash.items()):
        if len(mods) > 1 and pkg != "":
            print(f"CLASH: {pkg}/{base} in {sorted(mods)}", file=sys.stderr)
    kotlin = {f.path: f for f in files}
    for path in tracked():
        full = os.path.join(ROOT, path)
        if not path or not os.path.isfile(full) or os.path.islink(full) or FROZEN.search(path):
            continue
        f = kotlin.get(path)
        try:
            old = f.text if f else open(full, encoding="utf-8").read()
        except UnicodeDecodeError:
            continue
        text = rewrite_kotlin(f, table, packages) if f else old
        # Imports and the package line are already right; everything else is matched by its qualified name.
        parts = re.split(r"(^(?:import|package) .*$)", text, flags=re.M) if f else [text]
        for i in range(0, len(parts), 2 if f else 1):
            for pattern, to in names:
                parts[i] = pattern.sub(to, parts[i])
        text = "".join(parts)
        if f:
            f.out = path
            old_dir, new_dir = f.pkg.replace(".", "/"), f.new.replace(".", "/")
            if f.new != f.pkg and os.path.dirname(path).endswith(old_dir):
                f.out = os.path.dirname(path)[: -len(old_dir)] + new_dir + "/" + f.base
                os.makedirs(os.path.join(ROOT, os.path.dirname(f.out)), exist_ok=True)
                subprocess.check_call(["git", "mv", path, f.out], cwd=ROOT)
            full = os.path.join(ROOT, f.out)
        if text != old:
            open(full, "w", encoding="utf-8").write(text)
    moved = [f for f in files if f.new != f.pkg]
    print(f"{len(moved)} files, {sum(1 for f in moved if not f.test for d in f.decls if d.vis == 'public' and not d.callable)} public types")


if __name__ == "__main__":
    main()
