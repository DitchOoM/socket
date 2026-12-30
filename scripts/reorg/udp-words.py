#!/usr/bin/env python3
"""The words of an opening, in the sources: `connectUdp` is `openUdp`, `com.ditchoom.transport.Unreachable` is `NotOpened`.

  udp-words.py [FILE...]      (no files: every tracked .kt, .java and .md)

Only the transport's own `Unreachable` is renamed: a file has to import it, name it in full or be of its package, and must not declare one of its
own. `DatagramSendError.Unreachable`, `UdpConnectError.Unreachable`, `PeerRefusal.Unreachable` and every other nested one stay. Release notes, the
migration page of one release and the dumps of old releases stay as they are. What the script leaves is a compile error, for a hand edit.
"""
import re, subprocess, sys

SKIP = re.compile(r"^(docs/release-notes/|docs/reorg/|docs/docs/migration/|.*/api/|api/)")
files = sys.argv[1:] or subprocess.check_output(["git", "ls-files", "*.kt", "*.java", "*.md"], text=True).split("\n")[:-1]

for path in files:
    if SKIP.match(path):
        continue
    text = old = open(path, encoding="utf-8").read()
    md = path.endswith(".md")
    package = re.search(r"^package ([\w.]+)", text, re.M)
    package = package.group(1) if package else ""
    if md or package == "com.ditchoom.udp" or "com.ditchoom.udp.connectUdp" in text or re.search(r"\.connectUdp\(", text):
        text = re.sub(r"\bconnectUdp\b", "openUdp", text)
    ours = md or package == "com.ditchoom.transport" or re.search(r"com\.ditchoom\.transport\.(Unreachable\b|\*)", text)
    if ours and not re.search(r"\b(class|object|interface) Unreachable\b(?!\s*\n\s*@InternalSocketApi)", text):
        text = text.replace("com.ditchoom.transport.Unreachable", "com.ditchoom.transport.NotOpened")
        text = re.sub(r"(?<![\w.])Unreachable\b(?!:)", "NotOpened", text)
        text = text.replace("Failure/Socket/Unreachable", "Failure/Socket/NotOpened")
    if text != old:
        open(path, "w", encoding="utf-8").write(text)
        print(path)
