#!/usr/bin/env python3
"""Fail if anything about to be published can seed, pin or replace the randomness of a QUIC endpoint, or
belongs to the simulation module. Run on the staged publication files before they are signed and
uploaded, and on the built natives.

  G1  no file contains the simulation library's entropy pin, its state, its generator or its marker,
      nor BoringSSL's deterministic-mode reset
  G3  no file contains the seeding API's classes
  G4  no file name, POM or Gradle module metadata names the simulation module or its natives

Every regular file under the given paths is read. Archives (jar, aar, klib, zip, and any archive inside
one) are opened and their members read the same way, so a native inside a jar, an AAR's jni/ directory or
a klib's embedded static archive is covered wherever it sits. Names are matched in the raw bytes, which is
what a symbol table, a string table and a class file's constant pool store them as; `nm` and `strings` are
run over each native as well.

Fails closed: a path that does not exist, a file that cannot be read, an archive that does not open, a
native `strings` cannot read, a missing `nm` or `strings`, and a scan that found no archive or no quiche
native at all each exit non-zero.

  release-entropy-guard.py [--natives-only] <file-or-directory>...
    --natives-only   the paths are built natives, not publications: no archive is required
"""
import io
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

# G1: only the simulation library, or a BoringSSL built deterministic, has these.
NATIVE_NAMES = [
    b"quiche_set_thread_random_state",
    b"quiche_clear_thread_random_state",
    b"thread_random_state",
    b"SOCKET_RANDOM_STATE",
    b"socket_splitmix64",
    b"socket_quiche_sim_build",
    b"RAND_reset_for_fuzzing",
]
# G3: the seeding API, as a class file path, a constant-pool entry or a klib declaration spells it.
CLASS_NAMES = [
    b"QuicheRandomPin",
    b"QuicheEntropySource",
    b"QuicheEntropy$Seeded",
    b"QuicheEntropy.Seeded",
    b"QuicheSimLibrary",
]
# G4: the simulation module and its natives, and the diagnostic module and its natives (never published either).
SIM_NAMES = ["quic-quiche-sim", "quiche_sim", "quic-quiche-diag", "quiche_diag"]

ARCHIVE_SUFFIXES = (".jar", ".aar", ".klib", ".zip", ".war")
NATIVE_SUFFIXES = (".so", ".dylib", ".dll", ".a", ".o")
NATIVE_MAGICS = (
    b"\x7fELF",
    b"\xcf\xfa\xed\xfe",
    b"\xce\xfa\xed\xfe",
    b"\xfe\xed\xfa\xcf",
    b"\xfe\xed\xfa\xce",
    b"!<arch>\n",
    b"MZ",
)
QUICHE_NATIVES = ("libquiche.", "libquiche_jni.", "quiche_jni.dll")


class Scan:
    def __init__(self):
        self.failures = []
        self.files = 0
        self.archives = 0
        self.natives = 0
        self.quiche_natives = 0

    def fail(self, message):
        self.failures.append(message)
        print("FAIL: " + message)

    def tool(self, name, path, label):
        """The output of `name` over the native at `path`, or b"" when it has nothing to list."""
        try:
            done = subprocess.run([name, path], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        except OSError as e:
            self.fail("G1 %s: %s could not run: %s" % (label, name, e))
            return b""
        # nm exits non-zero on a stripped image with no symbol table; strings must always succeed.
        if name == "strings" and done.returncode != 0:
            self.fail("G1 %s: strings could not read it (exit %d)" % (label, done.returncode))
        return done.stdout

    def data(self, data, label):
        self.files += 1
        name = label.replace("\\", "/")
        base = name.rsplit("!", 1)[-1].rsplit("/", 1)[-1]
        for sim in SIM_NAMES:
            if sim in name:
                self.fail("G4 %s: its name contains '%s', the simulation module's" % (label, sim))
        if base.endswith((".pom", ".module")):
            for sim in SIM_NAMES:
                if sim.encode() in data:
                    self.fail("G4 %s: names '%s', the simulation module's" % (label, sim))
        for needle in CLASS_NAMES:
            if needle in data:
                self.fail("G3 %s: contains '%s', the seeding API's" % (label, needle.decode()))

        native = base.endswith(NATIVE_SUFFIXES) or data.startswith(NATIVE_MAGICS)
        listed = b""
        if native:
            self.natives += 1
            if base.startswith(QUICHE_NATIVES):
                self.quiche_natives += 1
            with tempfile.NamedTemporaryFile(suffix="-" + base) as on_disk:
                on_disk.write(data)
                on_disk.flush()
                listed = self.tool("strings", on_disk.name, label) + self.tool("nm", on_disk.name, label)
        for needle in NATIVE_NAMES:
            if needle in data or needle in listed:
                self.fail("G1 %s: contains '%s'" % (label, needle.decode()))

        if base.endswith(ARCHIVE_SUFFIXES) or data.startswith(b"PK\x03\x04"):
            self.archives += 1
            try:
                with zipfile.ZipFile(io.BytesIO(data)) as archive:
                    for member in archive.infolist():
                        if not member.is_dir():
                            self.data(archive.read(member), "%s!%s" % (label, member.filename))
            except (zipfile.BadZipFile, OSError, RuntimeError, NotImplementedError) as e:
                self.fail("%s: is an archive that does not unpack: %s" % (label, e))

    def path(self, path):
        if os.path.isdir(path):
            for directory, _, names in sorted(os.walk(path)):
                for name in sorted(names):
                    self.file(os.path.join(directory, name))
        elif os.path.isfile(path):
            self.file(path)
        else:
            self.fail("%s: does not exist" % path)

    def file(self, path):
        try:
            with open(path, "rb") as f:
                data = f.read()
        except OSError as e:
            self.files += 1
            self.fail("%s: cannot be read: %s" % (path, e))
            return
        self.data(data, path)


def main(argv):
    natives_only = False
    paths = []
    for arg in argv[1:]:
        if arg == "--natives-only":
            natives_only = True
        elif arg.startswith("-"):
            print("release-entropy-guard: unknown argument " + arg, file=sys.stderr)
            return 2
        else:
            paths.append(arg)
    if not paths:
        print("usage: release-entropy-guard.py [--natives-only] <file-or-directory>...", file=sys.stderr)
        return 2
    scan = Scan()
    for tool in ("nm", "strings"):
        if shutil.which(tool) is None:
            scan.fail("required tool '%s' is not installed" % tool)
    for path in paths:
        scan.path(path)
    shown = " ".join(paths)
    if scan.files == 0:
        scan.fail("no file found under %s: refusing to pass an empty scan" % shown)
    if not natives_only and scan.archives == 0:
        scan.fail("no jar, aar or klib found under %s: refusing to pass a scan of no publication" % shown)
    if scan.quiche_natives == 0:
        scan.fail("no libquiche or JNI shim found under %s: refusing to pass a scan that read no quiche native" % shown)
    print(
        "release-entropy-guard: %d files, %d archives, %d natives (%d quiche), %d failures"
        % (scan.files, scan.archives, scan.natives, scan.quiche_natives, len(scan.failures))
    )
    return 1 if scan.failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
