#!/usr/bin/env python3
"""Every native library we ship for a 64-bit Android ABI loads on a device with 16 KB memory pages.

Google Play requires 16 KB support for apps that target Android 15 or later; a 64-bit library whose PT_LOAD segments are aligned to
less than 0x4000 cannot be mapped there, so System.loadLibrary throws and the feature (QUIC, qnet) is dead. NDK r27 links with a
4 KB max-page-size by default; the library must ask for 16 KB (-Wl,-z,max-page-size=16384).

Checked, for each *.so under jni/<abi>/ or lib/<abi>/ of every file given (an .aar, .apk, .jar or .zip, or a directory searched for them):
  * arm64-v8a and x86_64: every PT_LOAD has p_align >= 0x4000 and p_offset == p_vaddr (mod p_align), so the segments map at 16 KB;
  * armeabi-v7a and the other 32-bit ABIs: nothing is required (Google exempts them), only reported;
  * an .apk's stored (uncompressed) .so entries start at a multiple of 16384 (what `zipalign -P 16` produces and the loader needs
    to map them from the APK). An .aar is not aligned: the consumer's app build (AGP) does that.
Exit 1 on any finding. Usage: check-android-page-alignment.py <aar|apk|jar|zip|dir>...   Stdlib only."""
import os, struct, sys, zipfile

PAGE = 0x4000
BITS64 = {"arm64-v8a", "x86_64"}
PT_LOAD = 1


def load_segments(data):
    """-> list of (p_offset, p_vaddr, p_align) of an ELF64 little-endian file, or raises ValueError."""
    if data[:4] != b"\x7fELF":
        raise ValueError("not an ELF file")
    if data[4] != 2 or data[5] != 1:
        raise ValueError("not ELF64 little-endian")
    e_phoff, = struct.unpack_from("<Q", data, 0x20)
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 0x36)
    out = []
    for i in range(e_phnum):
        base = e_phoff + i * e_phentsize
        p_type, _flags, p_offset, p_vaddr, _paddr, _filesz, _memsz, p_align = struct.unpack_from("<IIQQQQQQ", data, base)
        if p_type == PT_LOAD:
            out.append((p_offset, p_vaddr, p_align))
    return out


def check_zip(path, problems, seen):
    with zipfile.ZipFile(path) as z:
        for info in z.infolist():
            parts = info.filename.split("/")
            if not info.filename.endswith(".so") or len(parts) < 3 or parts[0] not in ("jni", "lib"):
                continue
            abi = parts[1]
            where = "%s!%s" % (os.path.basename(path), info.filename)
            if abi not in BITS64:
                seen.append("%s: %s needs no 16 KB alignment" % (where, abi))
                continue
            try:
                segments = load_segments(z.read(info))
            except ValueError as e:
                problems.append("%s: %s" % (where, e))
                continue
            if not segments:
                problems.append("%s: no PT_LOAD segment" % where)
            for off, vaddr, align in segments:
                if align < PAGE:
                    problems.append("%s: PT_LOAD aligned to 0x%x, needs at least 0x%x (link with -Wl,-z,max-page-size=16384)" % (where, align, PAGE))
                elif off % align != vaddr % align:
                    problems.append("%s: PT_LOAD offset 0x%x and vaddr 0x%x differ modulo its alignment 0x%x" % (where, off, vaddr, align))
            seen.append("%s: %s %s" % (where, abi, " ".join("0x%x" % a for _, _, a in segments)))
            if path.endswith(".apk") and info.compress_type == zipfile.ZIP_STORED:
                with open(path, "rb") as f:
                    f.seek(info.header_offset + 26)
                    name_len, extra_len = struct.unpack("<HH", f.read(4))
                start = info.header_offset + 30 + name_len + extra_len
                if start % 16384:
                    problems.append("%s: stored .so starts at %d, not a multiple of 16384 (run zipalign -P 16)" % (where, start))


def main(args):
    if not args:
        print(__doc__)
        return 2
    files = []
    for a in args:
        if os.path.isdir(a):
            for root, _, names in os.walk(a):
                files += [os.path.join(root, n) for n in names if n.endswith((".aar", ".apk", ".jar", ".zip"))]
        else:
            files.append(a)
    problems, seen = [], []
    n_libs_64 = 0
    for f in sorted(files):
        before = len(seen)
        check_zip(f, problems, seen)
        n_libs_64 += sum(1 for s in seen[before:] if "needs no" not in s)
    for s in seen:
        print("  " + s)
    if not n_libs_64 and not problems:
        problems.append("no 64-bit Android native library found in %d file(s): the check would pass on nothing" % len(files))
    for p in problems:
        print("android-page-alignment: " + p)
    if not problems:
        print("android-page-alignment: ok, %d 64-bit librar%s at 16 KB" % (n_libs_64, "y" if n_libs_64 == 1 else "ies"))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
