"""A minimal reader of a Cargo.lock: [[package]] blocks with name, version, source and a `dependencies = [...]` list of "name" or "name version" strings."""
import re


def read_lock(path):
    """Returns {name: [{"version": v, "source": s or None, "deps": [name, ...]}]}."""
    packages = {}
    cur = None
    in_deps = False
    with open(path) as f:
        for raw in f:
            line = raw.strip()
            if line == "[[package]]":
                cur = {"name": None, "version": None, "source": None, "deps": []}
                in_deps = False
                continue
            if cur is None:
                continue
            if in_deps:
                if line == "]":
                    in_deps = False
                    continue
                m = re.match(r'"([^"]+)"', line)
                if m:
                    cur["deps"].append(m.group(1).split(" ")[0])
                continue
            m = re.match(r'(name|version|source) = "([^"]*)"', line)
            if m:
                cur[m.group(1)] = m.group(2)
                if m.group(1) == "version" and cur["name"]:
                    packages.setdefault(cur["name"], []).append(cur)
                continue
            if line.startswith("dependencies = ["):
                in_deps = not line.endswith("]")
                for m in re.finditer(r'"([^"]+)"', line):
                    cur["deps"].append(m.group(1).split(" ")[0])
    return packages
