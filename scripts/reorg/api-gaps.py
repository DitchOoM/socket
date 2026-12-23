#!/usr/bin/env python3
"""Public API of an old release that is gone and has no row in docs/migration/5.0-reorg.tsv.

  api-gaps.py [--members] [--tag v5.0.0-alpha05] [--all]

Reads the checked-in ABI dumps (JVM, Android and klib, macOS and Linux) at the tag and in the working tree, and prints
every public type, and with --members every public function or property of a type that is still there, that the old
dump has and the new ones do not, unless the map has a row for it (the type, its facade, the member, or the type the
member belongs to). A name still present anywhere under the same fully qualified name is not a gap. Needs only git:
no network, no build. Exit status 1 when a gap is listed, so a test can pin a known list.
"""
import os, re, subprocess, sys

reports = {}
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=os.path.dirname(os.path.abspath(__file__)), text=True).strip()
SKIP_TYPE = re.compile(r"\$(DefaultImpls|\$serializer|\d+)(\$|$)|\$WhenMappings|\$Companion\$")
SKIP_MEMBER = re.compile(r"_|^(<init>|<clinit>|copy|equals|hashCode|toString|component\d+|valueOf|values|getEntries|entries|constructor)$|\$|^access")


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True)


def dump_paths(ref):
    names = git("ls-tree", "-r", "--name-only", ref).split("\n") if ref else git("ls-files").split("\n")
    return [n for n in names if n.endswith(".api") and not n.startswith("docs/")]


def read(ref, path):
    return git("show", f"{ref}:{path}") if ref else open(os.path.join(ROOT, path), encoding="utf-8").read()


def forms(name):
    name = re.sub(r"-[\w-]{7}$", "", name)  # value-class hash
    out = {name}
    m = re.match(r"^(get|is|set)([A-Z]\w*)$", name)
    if m:
        out.add(m.group(2)[0].lower() + m.group(2)[1:])
    if name.startswith("<get-") or name.startswith("<set-"):
        out.add(name[5:-1])
    return out


def parse_jvm(text, types):
    cur = None
    for line in text.split("\n"):
        m = re.match(r"^(public|protected)?.*?\b(class|interface)\s+(\S+?)(?:\s*:|\s*\{|\s*$)", line)
        if m and not line.startswith("\t") and line.rstrip().endswith("{"):
            fqn = m.group(3).replace("/", ".").replace("$", ".")
            cur = None if SKIP_TYPE.search(m.group(3)) else fqn
            if cur:
                types.setdefault(cur, set())
            continue
        m = re.match(r"^\t(?:public|protected)\s.*?\b(?:fun|field)\s+(\S+)", line)
        if m and cur:
            types[cur] |= forms(m.group(1))


def parse_klib(text, types):
    """A klib line ends in `// pkg/Outer.Inner|signature`: that names the declaration, generics and all."""
    stack = []  # (indent, fqn) of the classes being read
    for line in text.split("\n"):
        if " // " not in line or line.lstrip().startswith("//"):
            continue
        code, _, comment = line.partition(" // ")
        indent = len(code) - len(code.lstrip())
        while stack and stack[-1][0] >= indent:
            stack.pop()
        s = code.strip()
        m = re.match(r"^([\w.]+)/([\w.]+)\|", comment)
        if re.match(r"^(?:[\w]+\s+)*(class|interface|object)\s", s) and m:  # one with an empty body has no brace
            fqn = f"{m.group(1)}.{m.group(2)}"
            stack.append((indent, fqn))
            types.setdefault(fqn, set())
            continue
        m = re.match(r"^[\w.]+/([\w.<>-]+?)(?:\||$)", comment)
        em = re.match(r"^enum entry (\w+)", s)
        if em and stack:
            types[stack[-1][1]].add(em.group(1))
        elif re.match(r"^(?:\w+\s+)*(fun|val|var|constructor)\b", s) and m:
            name = m.group(1).rsplit(".", 1)[-1]
            if stack:
                types[stack[-1][1]] |= forms(name)
            else:
                pkg = re.match(r"^([\w.]+)/", comment).group(1)
                types.setdefault(f"{pkg}.Kt", set()).update(forms(name))


def collect(ref):
    types = {}
    for path in dump_paths(ref):
        text = read(ref, path)
        (parse_klib if path.endswith(".klib.api") else parse_jvm)(text, types)
    return types


def load_map():
    rows = {}
    reports.clear()
    for line in open(os.path.join(ROOT, "docs/migration/5.0-reorg.tsv"), encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        if len(f) == 3 and f[0] in ("type", "member", "facade"):
            rows[f[1]] = f[2]
        elif len(f) == 3 and f[0] == "report":
            reports[f[1]] = f[2]
    return rows


def main(argv):
    tag = "v5.0.0-alpha05"
    members = "--members" in argv
    if "--tag" in argv:
        tag = argv[argv.index("--tag") + 1]
    old, new, rows = collect(tag), collect(None), load_map()
    newnames = {}  # simple member name -> exists anywhere (top level members moved packages)
    gaps = []
    def successor(fqn):
        """The row that covers fqn: (the type it names now, or None when the row says it is gone) or False when there is none.
        Nested types follow their enclosing type's row."""
        rest = ""
        while fqn:
            if fqn in rows:
                target = rows[fqn]
                return (target + rest) if re.fullmatch(r"[\w.]+", target) and target != "internal" else None
            fqn, _, last = fqn.rpartition(".")
            rest = "." + last + rest
        return False

    newnames = set().union(*new.values())
    for fqn in sorted(old):
        if fqn.endswith(".Kt") or fqn.endswith(".Companion"):
            continue
        if fqn.endswith("Kt") and fqn not in new and successor(fqn) is False:
            # A facade of top-level functions: a gap when one of them is gone and no row names it (a function that moved is found by name).
            lost = [m for m in sorted(old[fqn]) if not m.startswith(("get", "set", "<")) and not SKIP_MEMBER.search(m) and m not in newnames
                    and f"{fqn.rpartition('.')[0]}.{m}" not in rows]
            if lost:
                gaps.append(("facade", f"{fqn} ({', '.join(lost)})"))
            continue
        succ = successor(fqn)
        if succ is False:
            if fqn not in new:
                gaps.append(("type", fqn))
            elif members:
                gone = old[fqn] - new[fqn]
                gaps.extend(("member", f"{fqn}.{m}") for m in sorted(gone) if not SKIP_MEMBER.search(m) and f"{fqn}.{m}" not in rows)
        elif members and succ and succ in new:
            gone = old[fqn] - new[succ]
            gaps.extend(("member", f"{fqn}.{m} (now {succ})") for m in sorted(gone) if not SKIP_MEMBER.search(m) and f"{fqn}.{m}" not in rows)
        elif succ is not None and succ != fqn and succ not in new and fqn not in new and not fqn.endswith("Kt"):
            # Covered by a parent's row, but the nested name did not follow it.
            gaps.append(("nested", f"{fqn} (the row's successor has no {succ})"))
    # A JVM facade class (FooKt) is a gap only when it is gone and has no facade row; its functions are checked by name.
    # Migration text counts as an answer: the name, written as a consumer writes it (Outer.Inner, or the simple name of a top-level type).
    docs = "".join(open(os.path.join(ROOT, "docs/migration", f), encoding="utf-8").read() for f in os.listdir(os.path.join(ROOT, "docs/migration")) if f.endswith(".md"))

    keys = [r for r in reports if len(r) > 3 and not r.startswith(".")]

    def explained(name):
        # A `report` row names a leaf the way code writes it (End.ByPeer.Finished): the end of the dotted name.
        bare = name.split(" ")[0]
        if any(bare == k or bare.endswith("." + k) for k in keys):
            return True
        parts = name.split(" ")[0].split(".")
        tail = [p for p in parts if p[:1].isupper() or p.endswith("Kt")]
        key = ".".join(tail[-2:]) if len(tail) > 1 else tail[-1] if tail else parts[-1]
        # A top-level type needs a row: a simple name in prose proves nothing.
        return "." in key and re.search(rf"(?<!\w){re.escape(key)}(?!\w)", docs) is not None

    gaps = [g for g in gaps if "--all" in argv or not explained(g[1])]
    for kind, name in gaps:
        print(f"{kind}\t{name}")
    return 1 if gaps else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
