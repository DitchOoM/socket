#!/usr/bin/env python3
"""The 5.0 names (docs: socket-design-drafts/rename-list-2026-12-09.md, Tables A to C and the owner decisions).

  rename5.py rows      write packages-5.0.tsv for the tree at hand (move-packages.py then moves the packages)
  rename5.py modules   move the Gradle modules and rewrite every module name, path and coordinate

Everything is a RULE over the tree, never a list of today's files, so the same command re-applies onto a newer base.
The rules are in this file; what a rule cannot do (a module build script that has to be merged) is a patch in
scripts/reorg/5.0-patches/, applied by apply-5.0-names.sh after this script.
"""
import importlib.util, os, re, shutil, subprocess, sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("mp", os.path.join(HERE, "move-packages.py"))
mp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mp)
ROOT = mp.ROOT

TCP = "com.ditchoom.tcp"
TRANSPORT = "com.ditchoom.transport"
QUIC = "com.ditchoom.quic"
QUICHE = "com.ditchoom.quic.quiche"
H3 = "com.ditchoom.http.h3"

# ClientSocket, ServerSocket, TLS (Open 13): the root module's files that belong to the tcp package.
TCP_FILES = {"ClientSocket.kt", "ServerSocket.kt", "ClientToServerSocket.kt", "Tls.kt", "TlsConfig.kt"}
# Declarations cut out of a root file that stays: (file, name) -> the file they are cut into.
# (The SSL exceptions stay in transport: SSLSocketException is sealed and so is its family, one package by language rule.)
TCP_DECLS = [("TransportConfig.kt", n, "TcpOptions.kt") for n in ("TcpOption", "KernelBuffer")]
# The SocketAddress family is shared by tcp, udp and quic (Open 14): it moves to transport, Ecn and HopLimit stay in udp.
ADDRESS_FILES = {"SocketAddress.kt", "ExperimentalDatagramApi.kt", "SocketAddressTests.kt", "SocketAddressAllocationTest.kt"}
ADDRESS_DECLS = [("Datagram.kt", "LocalAddress", "LocalAddress.kt")]
# quic: the contract packages keep their commonMain files in `com.ditchoom.quic`, every other file is the engine.
QUIC_CONTRACT_PACKAGES = {"": QUIC, ".session": QUIC + ".session", ".trust": QUIC + ".trust", ".tuning": QUIC + ".tuning", ".trace": QUIC + ".trace"}
QUIC_ENGINE_STEMS = {"QuicStack"}  # rename list C1 names QuicStack engine even though its expect is in commonMain


def stem(base):
    return base.split(".")[0]


def http3_target(base):
    s = stem(base)
    if s.startswith(("Http3Server", "WithHttp3Server")):
        return H3 + ".server"
    if s.startswith(("WebTransport", "QuicSeamWebTransport")):
        return H3 + ".webtransport"
    if s in ("Http3Connection", "Http3Request", "Http3Response", "Http3PromisedRequest", "WithHttp3Connection") or \
            s.startswith(("Http3ConnectionTests", "Http3PushAndConnect")):
        return H3 + ".client"
    return H3


def new_package(f, contract_stems):
    """The package a file of a module moves to, or None when it stays."""
    m, p, b = f.module, f.pkg, f.base
    sub = lambda prefix: p[len(prefix):] if p.startswith(prefix) else None
    if m == ".":
        if p == "com.ditchoom.socket":
            return TCP if b in TCP_FILES else TRANSPORT
        if p == "com.ditchoom.data":
            return TRANSPORT
        if p.startswith("com.ditchoom.socket.iouring"):
            return TCP + ".uring" + p[len("com.ditchoom.socket.iouring"):]
        if p.startswith("com.ditchoom.socket."):
            return TRANSPORT + sub("com.ditchoom.socket")
    elif m == "socket-tcp":
        if p == "com.ditchoom.socket.tcp" or p.startswith("com.ditchoom.socket.tcp."):
            return TCP + p[len("com.ditchoom.socket.tcp"):]
        if p.startswith("com.ditchoom.socket."):
            return TCP + sub("com.ditchoom.socket")
    elif m == "socket-udp":
        if b in ADDRESS_FILES:
            return TRANSPORT
        if p.startswith("com.ditchoom.socket.udp"):
            return "com.ditchoom.udp" + p[len("com.ditchoom.socket.udp"):]
    elif m == "socket-loop" or m == "socket-network":
        return TRANSPORT + p[len("com.ditchoom.socket"):]
    elif m == "socket-trace":
        return "com.ditchoom.trace" + p[len("com.ditchoom.socket.trace"):]
    elif m in ("socket-testkit", "socket-testsuite", "socket-webtransport"):
        return "com.ditchoom" + p[len("com.ditchoom.socket"):]
    elif m == "socket-http3":
        if p == "com.ditchoom.socket.http3":
            return http3_target(b)
        if p.startswith("com.ditchoom.socket.http3."):
            return H3 + p[len("com.ditchoom.socket.http3"):]
    elif m == "socket-quic":
        if p == "com.ditchoom.socket.allocation":
            return QUICHE + ".allocation"
        if p.startswith("com.ditchoom.socket.quic"):
            suffix = p[len("com.ditchoom.socket.quic"):]
            if suffix in (".session", ".trust", ".tuning") or (suffix in ("", ".trace") and stem(b) in contract_stems[suffix] and not f.test):
                return QUIC_CONTRACT_PACKAGES[suffix]
            return QUICHE + suffix
    elif m == "socket-quic-sim":
        # the image's QuicheNativeNames shadows the engine's class of that name, so it keeps the engine's package
        return QUICHE if p == "com.ditchoom.socket.quic" else QUICHE + ".sim"
    elif m == "socket-quic-trace-tools":
        return "com.ditchoom.quic.trace.tools"
    elif m == "ios-probe" and p.startswith("com.ditchoom.socket.quic."):
        return QUIC + p[len("com.ditchoom.socket.quic"):]
    elif m == "tools/hprof-suspended":
        return "com.ditchoom.tools" + p[len("com.ditchoom.socket.tools"):]
    elif m.startswith("benchmarks/") and p.startswith("com.ditchoom.socket.benchmark"):
        return "com.ditchoom.benchmark" + p[len("com.ditchoom.socket.benchmark"):]
    elif m == "http" and p == "com.ditchoom.http.whole":
        return "com.ditchoom.http.client.whole"
    return None


def rows():
    files = [mp.KFile(p) for p in mp.tracked() if p.endswith(".kt") and not p.startswith("docs/") and os.path.exists(os.path.join(ROOT, p))]
    # quic contract = what commonMain of the module declares in a contract package, plus every platform actual of it
    # (an expect and its actuals must share a package).
    contract_stems = {s: set() for s in (".trace", "")}
    for f in files:
        if f.module == "socket-quic" and "/src/commonMain/" in f.path:
            for s in contract_stems:
                if f.pkg == "com.ditchoom.socket.quic" + s and stem(f.base) not in QUIC_ENGINE_STEMS:
                    contract_stems[s].add(stem(f.base))
    out_files, out_packages, out_decls = {}, {}, {}
    for f in files:
        new = new_package(f, contract_stems)
        if new is None or new == f.pkg:
            continue
        out_files.setdefault((f.module, f.pkg, f.base), set()).add(new)
    # An actual follows its expect into a package: the language needs both in one.
    decl = re.compile(r"^(?:[\w@()\" ]+\s)?(expect|actual)\s+(?:(?:suspend|inline|internal|public|open|abstract|data|value|enum|sealed|annotation|const|tailrec|operator|infix)\s+)*"
                      r"(?:class|interface|object|fun|val|var|typealias)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?`?(\w+)", re.M)
    expect_target, actual_files = {}, []
    for f in files:
        if f.module != "socket-quic":
            continue
        for kind, name in decl.findall(f.text):
            if kind == "expect":
                expect_target[f.pkg, name] = (f.base, new_package(f, contract_stems) or f.pkg)
            else:
                actual_files.append((f, name))
    for f, name in actual_files:
        hit = expect_target.get((f.pkg, name))
        mine = new_package(f, contract_stems) or f.pkg
        if hit and hit[1] != mine and not f.test:
            out_files.pop((f.module, f.pkg, f.base), None)
            out_files.setdefault((f.module, f.pkg, f.base), set()).add(hit[1])
    out = ["# GENERATED by rename5.py rows from the tree it was run on; do not edit. step 5.0.",
           "# step\tkind\tmodule\told\twhat\tnew\ttarget"]
    # a file row per (module, package, file name); where a package has one target for every file it is one package row
    by_pkg = defaultdict(dict)
    for (m, p, b), news in out_files.items():
        assert len(news) == 1, (m, p, b, news)
        by_pkg[(m, p)][b] = next(iter(news))
    allfiles = defaultdict(set)
    for f in files:
        allfiles[(f.module, f.pkg)].add(f.base)
    package_rows = []
    for (m, p), fm in sorted(by_pkg.items()):
        default = max(sorted(set(fm.values())), key=lambda t: sum(1 for v in fm.values() if v == t))
        covers_all = set(fm) == allfiles[(m, p)]
        for b, n in sorted(fm.items()):
            if n != default or not covers_all:
                out.append(f"5.0\tfile\t{m}\t{p}\t{b}\t{n}")
        if covers_all:
            package_rows.append(f"5.0\tpackage\t{m}\t{p}\t*\t{default}")
    for m, decls in (("socket-udp", ADDRESS_DECLS), (".", TCP_DECLS)):
        for file, name, target in decls:
            pkg = "com.ditchoom.socket.udp" if m == "socket-udp" else "com.ditchoom.socket"
            if any(f.module == m and f.pkg == pkg and f.base == file for f in files):
                new = TRANSPORT if m == "socket-udp" else TCP
                out.append(f"5.0\tdecl\t{m}\t{pkg}\t{file}:{name}\t{new}\t{target}")
    out += package_rows
    open(os.path.join(HERE, "packages-5.0.tsv"), "w").write("\n".join(out) + "\n")
    print(f"packages-5.0.tsv: {len(out) - 2} rows")


# ---------------------------------------------------------------------------------------------------------------------
# Modules (Table A). (old directory, old project path) -> (new directory, new project path, new artifact id)
MODULES = [
    ("socket-tcp", "tcp", "tcp"),
    ("socket-udp", "udp", "udp"),
    ("socket-quic", "quic", "quic"),
    ("socket-quic-natives", "quic-quiche-natives", None),
    ("socket-quic-sim", "quic-quiche-sim", None),
    ("socket-quic-trace-tools", "quic-trace-tools", "quic-trace-tools"),
    ("socket-webtransport", "webtransport", "webtransport"),
    ("socket-loop", "transport-loop", "transport-loop"),
    ("socket-trace", "trace", "trace"),
    ("socket-testkit", "testkit", "testkit"),
    ("socket-testsuite", "testsuite", "testsuite"),
]
# Folded into another module: their sources move source set by source set, their build script is a patch.
COLLISIONS = {"QpackBlockedStreamsTests.kt": ("QpackBlockedStreamsTests", "QpackBlockedStreamsOnQuicTests")}
FOLDS = [("socket-network", "."), ("socket-http3", "http3")]


# Package names that no Kotlin file declares: cinterop packages (`package =` in a .def), Android test application ids.
# Longest first; each is rewritten wherever it is written as a dotted name or as the path a/b/c.
TEXT_PACKAGES = [
    ("com.ditchoom.socket.quic.quiche.test", "com.ditchoom.quic.test"),
    ("com.ditchoom.socket.quic.harness", "com.ditchoom.quic.quiche.harness"),
    ("com.ditchoom.socket.quic.netctrl", "com.ditchoom.quic.quiche.netctrl"),
    ("com.ditchoom.socket.harness", "com.ditchoom.tcp.harness"),
    ("com.ditchoom.socket.iouring.linux", "com.ditchoom.tcp.uring.linux"),
    ("com.ditchoom.socket.quic.test", "com.ditchoom.quic.test"),
    ("com.ditchoom.socket.http3.test", "com.ditchoom.http.h3.test"),
    ("com.ditchoom.socket.quic.quiche", "com.ditchoom.quic.quiche.cinterop.quiche"),
    ("com.ditchoom.socket.quic.qnet", "com.ditchoom.quic.quiche.cinterop.qnet"),
    ("com.ditchoom.socket.quic.bssl", "com.ditchoom.quic.quiche.cinterop.bssl"),
    ("com.ditchoom.socket.quic.boringssl", "com.ditchoom.quic.quiche.cinterop.boringssl"),
    ("com.ditchoom.socket.udp.nw", "com.ditchoom.udp.nw"),
    ("com.ditchoom.socket.udp.linux", "com.ditchoom.udp.linux"),
    ("com.ditchoom.socket.nwresolve", "com.ditchoom.transport.nwresolve"),
    ("com.ditchoom.socket.nwhelpers", "com.ditchoom.tcp.nwhelpers"),
    ("com.ditchoom.socket.linux", "com.ditchoom.tcp.linux"),
]


# Literal snippets of build scripts that name a package in a way no rule reads (a wildcard, a generated source).
TEXT_RAW = [
    ('namespace = "$group.${rootProject.name}"', 'namespace = "com.ditchoom.transport"'),
    ('namespace = "com.ditchoom.socket.http3"', 'namespace = "com.ditchoom.http.h3"'),
    ('namespace = "com.ditchoom.socket.quic.testsuite"', 'namespace = "com.ditchoom.testsuite"'),
    ('namespace = "com.ditchoom.socket.quic"', 'namespace = "com.ditchoom.quic"'),
    ('namespace = "com.ditchoom.socket.udp"', 'namespace = "com.ditchoom.udp"'),
    ('namespace = "com.ditchoom.socket.minsdkconsumer"', 'namespace = "com.ditchoom.minsdkconsumer"'),
    ('applicationId = "com.ditchoom.socket.minsdkconsumer"', 'applicationId = "com.ditchoom.minsdkconsumer"'),
    ('com.ditchoom.socket.quic.*', 'com.ditchoom.quic.quiche.*'),
    ('com.ditchoom.socket.http3.*', 'com.ditchoom.http.h3.*'),
    ('"com.ditchoom.socket.$it"', '"com.ditchoom.tcp.$it"'),
    ('com.ditchoom.socket.udp.IoUringManager', 'com.ditchoom.udp.IoUringManager'),
    # the test classes that name the QUIC core by its package prefix, in a string the frames are matched against
    ('const val CORE = "com.ditchoom.socket.quic"', 'const val CORE = "com.ditchoom.quic.quiche"'),
]
# What is left in a script, workflow, rule file or C source after the rules: the package a name of that kind most
# likely means. `.kt` files are never touched by this; the compiler is their check.
TEXT_FALLBACK = [
    ("com.ditchoom.socket.quic.core", "com.ditchoom.quic.quiche.core"),
    ("com.ditchoom.socket.quic", "com.ditchoom.quic.quiche"),
    ("com.ditchoom.socket.http3", "com.ditchoom.http.h3"),
    ("com.ditchoom.socket.udp", "com.ditchoom.udp"),
    ("com.ditchoom.socket.tcp", "com.ditchoom.tcp"),
]


def texts():
    forms = []
    for old, new in TEXT_PACKAGES:
        forms.append((re.compile(r"(?<![\w.])" + re.escape(old) + r"(?![\w])"), new))
        forms.append((re.compile(r"(?<![\w/])" + re.escape(old.replace(".", "/")) + r"(?![\w])"), new.replace(".", "/")))
    for path in mp.tracked():
        full = os.path.join(ROOT, path)
        if not path or not os.path.isfile(full) or os.path.islink(full) or mp.FROZEN.search(path):
            continue
        try:
            text = open(full, encoding="utf-8").read()
        except UnicodeDecodeError:
            continue
        new = text
        for a, b in TEXT_RAW:
            new = new.replace(a, b)
        for rx, to in forms:
            new = rx.sub(to, new)
        if not path.endswith(".kt"):
            for old, to in TEXT_FALLBACK:
                new = re.sub(r"(?<![\w.])" + re.escape(old) + r"(?![\w])", to, new)
                new = re.sub(r"(?<![\w.])" + re.escape(old.replace(".", "/")) + r"(?![\w])", to.replace(".", "/"), new)
        if new != text:
            open(full, "w", encoding="utf-8").write(new)


def git(*args, check=True):
    return subprocess.run(["git", *args], cwd=ROOT, check=check, text=True, capture_output=True).stdout


def move_dir(old, new):
    if os.path.exists(os.path.join(ROOT, new)) and not git("ls-files", new).strip():
        shutil.rmtree(os.path.join(ROOT, new))  # only build output of an earlier build can sit there
    os.makedirs(os.path.dirname(os.path.join(ROOT, new)) or ROOT, exist_ok=True)
    git("mv", old, new)


def fold(old, into):
    """git mv every tracked file of module `old` into the same relative path of `into`. Its api dumps and runtime graph
    are regenerated. Its build script replaces `into`'s when `into` is a module that exists only to be merged (http3: the
    patch then adds what the codec module's script had); a root fold keeps the root's."""
    for path in git("ls-files", old).split("\n"):
        if not path:
            continue
        rel = path[len(old) + 1:]
        dest = rel if into == "." else f"{into}/{rel}"
        if rel.startswith("api/") or rel == "runtime-graph.txt" or rel == "gradle.properties":
            git("rm", "-q", "-f", path)
            continue
        if rel == "build.gradle.kts" and into == ".":
            git("rm", "-q", "-f", path)
            continue
        if rel == "build.gradle.kts":
            git("rm", "-q", "-f", dest)
        elif os.path.exists(os.path.join(ROOT, dest)) and rel in ("src/androidMain/AndroidManifest.xml",):
            git("rm", "-q", "-f", path)
            continue
        elif os.path.exists(os.path.join(ROOT, dest)) and os.path.basename(dest) in COLLISIONS:
            # both modules test a class of this name in one package: the folded module's test takes the new name
            old_name, new_name = COLLISIONS[os.path.basename(dest)]
            dest = os.path.join(os.path.dirname(dest), new_name + ".kt")
            text = open(os.path.join(ROOT, path)).read().replace(old_name, new_name)
            open(os.path.join(ROOT, path), "w").write(text)
        elif os.path.exists(os.path.join(ROOT, dest)):
            sys.exit(f"fold: {dest} exists; {old} cannot fold into {into} mechanically")
        os.makedirs(os.path.dirname(os.path.join(ROOT, dest)) or ROOT, exist_ok=True)
        git("mv", path, dest)


# The root project's Gradle path is `:` (only its ARTIFACT is `transport`): `:socket-network:jvmTest` is `:jvmTest`, and
# `:transport:jvmTest` resolves to nothing (Gradle abbreviation then matches `:transport-loop`).
ROOT_TASK = re.compile(r"(?<![\w-]):transport:(?=[a-zA-Z])")
# Validation that reads the built maven-local by path or coordinate: the root artifact is com.ditchoom:transport now.
_MERGED = [("$MERGED/socket/${version}/socket-${version}", "$MERGED/transport/${version}/transport-${version}"),
           ("socket-${target}", "transport-${target}"), ("socket-android", "transport-android"),
           ("com/ditchoom/socket", "com/ditchoom/transport"), ("No socket version", "No transport version")]
ARTIFACT_PATHS = {
    ".github/workflows/validate-artifacts.yaml": _MERGED,
    ".github/workflows/review.yaml": _MERGED[3:],
    ".ci/consumer-smoke/build.gradle.kts": [('"com.ditchoom:socket:$socketVersion"', '"com.ditchoom:transport:$socketVersion"')],
    ".ci/validate-resolution/build.gradle.kts": [('"com.ditchoom:socket:$socketVersion"', '"com.ditchoom:transport:$socketVersion"')],
    "benchmarks/android-app/build.gradle.kts": [('        ":transport",\n', "")],  # the folded socket-network is the root `:` now
    ".ci/android-minsdk-consumer/build.gradle.kts": [('        "socket",\n', "")],
}


def module_words():
    """(regex, replacement) over every text file: module names in project paths, directories, task names and prose."""
    pairs = [("socket-quic-natives", "quic-quiche-natives"), ("socket-quic-sim", "quic-quiche-sim"),
             ("socket-quic-trace-tools", "quic-trace-tools"), ("socket-quic", "quic"), ("socket-tcp", "tcp"),
             ("socket-udp", "udp"), ("socket-loop", "transport-loop"), ("socket-trace", "trace"),
             ("socket-testkit", "testkit"), ("socket-testsuite", "testsuite"), ("socket-webtransport", "webtransport"),
             ("socket-http3", "http3"), ("socket-network", "transport")]
    pairs.sort(key=lambda p: -len(p[0]))
    table = dict(pairs)
    rx = re.compile(r"(?<![\w.-])(" + "|".join(re.escape(p) for p, _ in pairs) + r")(?![\w])")
    return rx, lambda m: table[m.group(1)]


def place_leftover_sources():
    """A file whose directory does not spell its package (NssKeyLog sits in .../quic/core/testing but is package quic) was
    not moved with its package: it follows its directory's package when that moved whole, else its own package."""
    moved = {}
    for line in open(os.path.join(HERE, "packages-5.0.tsv")):
        f = line.rstrip("\n").split("\t")
        if len(f) > 5 and f[1] == "package":
            moved.setdefault(f[3], set()).add(f[5])
    whole = {o.replace(".", "/"): next(iter(n)).replace(".", "/") for o, n in moved.items() if len(n) == 1}
    for path in git("ls-files", "*.kt").split("\n"):
        m = re.match(r"(.*/kotlin/)(com/ditchoom/socket/.*)/([^/]+\.kt)$", path)
        if not m:
            continue
        root, directory, base = m.groups()
        hit = next((o for o in sorted(whole, key=len, reverse=True) if directory == o or directory.startswith(o + "/")), None)
        if hit:
            new_dir = whole[hit] + directory[len(hit):]
        else:
            package = re.search(r"^package\s+([\w.]+)", open(os.path.join(ROOT, path)).read(), re.M).group(1)
            new_dir = package.replace(".", "/")
        os.makedirs(os.path.join(ROOT, root + new_dir), exist_ok=True)
        git("mv", path, f"{root}{new_dir}/{base}")


def modules():
    place_leftover_sources()
    # 1. directories
    for old, new, _ in MODULES:
        move_dir(old, new)
    for old, into in FOLDS:
        fold(old, into)
        shutil.rmtree(os.path.join(ROOT, old), ignore_errors=True)
    # a folded module is no module of its own any more
    settings = os.path.join(ROOT, "settings.gradle.kts")
    text = open(settings).read()
    for old, _ in FOLDS:
        text = text.replace(f'include(":{old}")\n', "")
    open(settings, "w").write(text)
    # 2. every text file: module names. Recorded evidence keeps its names (FROZEN), as do the sources of a rewrite.
    rx, to = module_words()
    for path in mp.tracked():
        full = os.path.join(ROOT, path)
        if not path or not os.path.isfile(full) or os.path.islink(full) or mp.FROZEN.search(path) or path.endswith((".kt",)) and False:
            continue
        try:
            text = open(full, encoding="utf-8").read()
        except UnicodeDecodeError:
            continue
        new = rx.sub(to, text)
        new = ROOT_TASK.sub(":", new)
        for old_art, new_art in ARTIFACT_PATHS.get(path, ()):
            new = new.replace(old_art, new_art)
        if new != text:
            open(full, "w", encoding="utf-8").write(new)
    # the BOM's list: the root artifact is `transport` now, and a merged module is listed once
    listing = os.path.join(ROOT, "socket-bom/published-artifacts.txt")
    lines = [("transport" if l == "socket" else l) for l in open(listing).read().split("\n") if l]
    open(listing, "w").write("\n".join(dict.fromkeys(lines)) + "\n")
    # transport.network (the folded socket-network) bridges the network monitor to TransportConfig
    build = os.path.join(ROOT, "build.gradle.kts")
    text = open(build).read()
    marker = '            api(project(":outcome"))\n'
    assert marker in text
    text = text.replace(marker, marker + '            // transport.network bridges the network monitor to a TransportConfig.\n            api(project(":network-monitor"))\n', 1)
    open(build, "w").write(text)
    # 3. artifact ids: gradle.properties of each module
    for old, new, artifact in MODULES:
        if artifact is None:
            continue
        gp = os.path.join(ROOT, new, "gradle.properties")
        text = open(gp).read()
        text = re.sub(r"^artifactName=.*$", f"artifactName={artifact}", text, flags=re.M)
        open(gp, "w").write(text)
    gp = os.path.join(ROOT, "gradle.properties")
    text = open(gp).read()
    text = re.sub(r"^artifactName=socket$", "artifactName=transport", text, flags=re.M)
    text = text.replace("libraryName=Socket\n", "libraryName=Transport\n")
    open(gp, "w").write(text)


if __name__ == "__main__":
    {"rows": rows, "modules": modules, "texts": texts}[sys.argv[1]]()
