#!/usr/bin/env python3
"""A1 / DS9 (owner 12-19): ONE `Ecn` and ONE `HopLimit`, both in `io` (package com.ditchoom.io.datagram).

  udp `Ecn` + `HopLimit`  ->  io `Ecn` + `HopLimit`      (cut from udp/.../Datagram.kt, written as io files)
  io `EcnMark`            ->  `Ecn`   (entry CongestionExperienced -> Ce, the udp name)
  io `ArrivedHopLimit`    ->  `HopLimit`   (Absent -> Unknown, the udp name)

Mechanical part only: the cut, the renames and the imports. The `isKnown`-style Booleans become `fold` by hand afterwards.
Re-run on a newer base from a clean checkout; run ktlintFormat after (imports are appended, not sorted).
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)
IO = "io/src/commonMain/kotlin/com/ditchoom/io/datagram"
DG = "udp/src/commonMain/kotlin/com/ditchoom/udp/Datagram.kt"
LINK = f"{IO}/DatagramLink.kt"
FROZEN = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|\.api$|/build/|/resources/|\.trace$")


def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


def write(p, s):
    with open(p, "w", encoding="utf-8") as f:
        f.write(s)


def cut(src, start, end):
    i = src.index(start)
    j = src.index(end, i)
    return src[:i] + src[j:], src[i:j]


# 1. cut the udp declarations
d = read(DG)
d, ecn_block = cut(d, "// File-level so the [Ecn] entry constructors", "/**\n * The send-side ECN request")
d, hop_block = cut(d, "/**\n * A received TTL / hop limit", "/**\n * The send-side DiffServ request")
# Datagram.kt keeps HOP_LIMIT_MAX (HopLimitPreference) and drops the consts that only the moved types used.
d = d.replace('/** Read-side absent-state raw encoding for [HopLimit] (kept private; the type is the contract). */\nprivate const val HOP_LIMIT_UNKNOWN_RAW = -1\n\n', "")
# HopLimitPreference (which stays in udp) still checks the octet bound.
d = d.replace("private const val DSCP_MAX = 63\n", "private const val DSCP_MAX = 63\n\n/** Largest value of a TTL / Hop Limit octet. */\nprivate const val HOP_LIMIT_MAX = 255\n", 1)
write(DG, d)

# the consts that went with the Ecn block (they sit at its top) stay with it; HOP_LIMIT_MAX is duplicated for HopLimit.
ecn_block = ecn_block.replace("@ExperimentalDatagramApi\n", "")
hop_block = hop_block.replace("@ExperimentalDatagramApi\n", "")
ecn_block = re.sub(r"/\*\* Largest value of a TTL / Hop Limit octet\. \*/\nprivate const val HOP_LIMIT_MAX = 255\n\n?", "", ecn_block)
ecn_block = re.sub(r"/\*\* Read-side absent-state raw encoding for \[HopLimit\][^\n]*\nprivate const val HOP_LIMIT_UNKNOWN_RAW = -1\n\n?", "", ecn_block)
write(f"{IO}/Ecn.kt", "package com.ditchoom.io.datagram\n\n" + ecn_block.rstrip() + "\n")
write(
    f"{IO}/HopLimit.kt",
    "package com.ditchoom.io.datagram\n\nimport kotlin.jvm.JvmInline\n\n"
    "/** Read-side absent-state raw encoding for [HopLimit] (kept private; the type is the contract). */\n"
    "private const val HOP_LIMIT_UNKNOWN_RAW = -1\n\n/** Largest value of a TTL / Hop Limit octet. */\nprivate const val HOP_LIMIT_MAX = 255\n\n"
    + hop_block.rstrip() + "\n",
)

# 2. cut the io declarations
l = read(LINK)
l, _ = cut(l, "/**\n * The explicit congestion notification bits of a datagram.", "/** How much payload one datagram carries")
l, _ = cut(l, "/**\n * The TTL or hop limit a datagram arrived with", "/** What happened to one record of a send pass")
write(LINK, l)

# 3. rename everywhere, then fix imports
files = subprocess.check_output(["git", "ls-files", "*.kt", "*.kts", "*.md"], text=True).split("\n")
PKG = re.compile(r"^package ([\w.]+)", re.M)
touched = []
for p in files:
    if not p or FROZEN.search(p) or not os.path.exists(p):
        continue
    s = read(p)
    o = s
    s = re.sub(r"\bArrivedHopLimit\.Absent\b", "HopLimit.Unknown", s)
    s = re.sub(r"\bArrivedHopLimit\b", "HopLimit", s)
    s = re.sub(r"\bEcnMark\.CongestionExperienced\b", "Ecn.Ce", s)
    s = re.sub(r"\bEcnMark\b", "Ecn", s)
    s = s.replace("com.ditchoom.udp.Ecn", "com.ditchoom.io.datagram.Ecn").replace("com.ditchoom.udp.HopLimit\n", "com.ditchoom.io.datagram.HopLimit\n")
    s = re.sub(r"\bcom\.ditchoom\.udp\.HopLimit\b(?!Preference)", "com.ditchoom.io.datagram.HopLimit", s)
    if p.endswith(".kt"):
        m = PKG.search(s)
        pkg = m.group(1) if m else ""
        body = s
        for name in ("Ecn", "HopLimit"):
            imp = f"import com.ditchoom.io.datagram.{name}\n"
            used = re.search(rf"(?<![\w.]){name}\b", re.sub(r"^import .*$", "", re.sub(r"/\*.*?\*/|//[^\n]*", "", body, flags=re.S), flags=re.M))
            # KDoc-only uses still need the import to link; count them too when the name is bracketed.
            used = used or re.search(rf"\[{name}[\].]", body)
            if used and pkg != "com.ditchoom.io.datagram" and imp not in s and not re.search(rf"^import [\w.]+\.{name}$", s, re.M):
                im = list(re.finditer(r"^import .*\n", s, re.M))
                s = s[: im[-1].end()] + imp + s[im[-1].end():] if im else (re.sub(r"(^package [^\n]*\n\n?)", lambda mm: mm.group(1) + imp + "\n", s, count=1, flags=re.M))
        # one import of each name only
        seen = set()
        out = []
        for line in s.split("\n"):
            if line.startswith("import "):
                if line in seen:
                    continue
                seen.add(line)
            out.append(line)
        s = "\n".join(out)
    if s != o:
        write(p, s)
        touched.append(p)
print(len(touched), "files rewritten")
