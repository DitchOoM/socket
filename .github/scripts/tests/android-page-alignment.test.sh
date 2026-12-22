#!/usr/bin/env bash
#
# check-android-page-alignment.py: green on an AAR whose 64-bit libraries are 16 KB aligned (and a 32-bit one at 4 KB), red on a
# 4 KB-aligned arm64 or x86_64 library, on a misaligned offset/vaddr pair, on an APK whose stored .so is not at a 16 KB boundary,
# and on a directory with nothing to check.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
check="$root/.github/scripts/check-android-page-alignment.py"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fail=0
python3 -I - "$work" <<'PY'
import struct, sys, zipfile, os
w = sys.argv[1]
def elf(align, off=0x4000, vaddr=0x4000):
    h = bytearray(64 + 56 * 2)
    h[0:4] = b"\x7fELF"; h[4] = 2; h[5] = 1
    struct.pack_into("<Q", h, 0x20, 64)          # e_phoff
    struct.pack_into("<HH", h, 0x36, 56, 2)      # e_phentsize, e_phnum
    for i, (o, v) in enumerate([(0, 0), (off, vaddr)]):
        struct.pack_into("<IIQQQQQQ", h, 64 + 56 * i, 1, 5, o, v, v, 0x100, 0x100, align)
    return bytes(h)
def aar(name, entries):
    with zipfile.ZipFile(os.path.join(w, name), "w", zipfile.ZIP_DEFLATED) as z:
        for n, b in entries.items():
            z.writestr(n, b)
os.makedirs(w + "/good"); os.makedirs(w + "/bad4k"); os.makedirs(w + "/badx86"); os.makedirs(w + "/badmod"); os.makedirs(w + "/empty"); os.makedirs(w + "/apk")
good = {"jni/arm64-v8a/libq.so": elf(0x4000), "jni/x86_64/libq.so": elf(0x10000, 0x10000, 0x10000), "jni/armeabi-v7a/libq.so": elf(0x1000, 0x1000, 0x1000)}
aar("good/a.aar", good)
aar("bad4k/a.aar", {**good, "jni/arm64-v8a/libq_jni.so": elf(0x1000, 0x1000, 0x1000)})
aar("badx86/a.aar", {**good, "jni/x86_64/libq_jni.so": elf(0x1000, 0x1000, 0x1000)})
aar("badmod/a.aar", {**good, "jni/arm64-v8a/libq_jni.so": elf(0x4000, 0x1000, 0x2000)})
aar("empty/a.aar", {"jni/armeabi-v7a/libq.so": elf(0x1000, 0x1000, 0x1000), "classes.jar": b"x"})
# an APK with the arm64 library stored right after a short name, so its data does not start at a 16 KB boundary
with zipfile.ZipFile(os.path.join(w, "apk/a.apk"), "w", zipfile.ZIP_STORED) as z:
    z.writestr("lib/arm64-v8a/libq.so", elf(0x4000))
PY
expect() { # <name> <want rc> <args...>
  local name=$1 want=$2; shift 2
  python3 -I "$check" "$@" > "$work/out" 2>&1; local rc=$?
  if [ "$rc" = "$want" ]; then echo "ok   $name"; else echo "FAIL $name: rc=$rc, wanted $want"; cat "$work/out"; fail=1; fi
}
expect "16 KB arm64 and x86_64, 4 KB armeabi-v7a: green" 0 "$work/good"
expect "a 4 KB-aligned arm64-v8a library: red" 1 "$work/bad4k"
grep -q "libq_jni.so: PT_LOAD aligned to 0x1000" "$work/out" && echo "ok   ... and it names the library and the alignment" || { echo "FAIL the finding does not name the library"; fail=1; }
expect "a 4 KB-aligned x86_64 library: red" 1 "$work/badx86"
expect "offset and vaddr differing modulo the alignment: red" 1 "$work/badmod"
expect "nothing 64-bit to check: red, not a silent pass" 1 "$work/empty"
expect "an APK whose stored .so is not at a 16 KB boundary: red" 1 "$work/apk"
[ "$fail" -eq 0 ] && echo "android-page-alignment: ok"
exit "$fail"
