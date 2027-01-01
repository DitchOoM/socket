"""A16 to A18 of migrate-alpha21.py: what alpha17 to alpha20 (and alpha22) renamed, so that code of alpha16 is moved in one run.

A16  `com.ditchoom.file.FilePath` is `com.ditchoom.file.path.FilePath` (alpha17)
A17  `Durability.None` is `Durability.InSystem`, `Durability.Flushed` is `Durability.OnDisk` (alpha20)
A18  `InsecureTlsApi` is in `com.ditchoom.transport.tls`, beside the other TLS types (alpha22)

And two reports for what text alone cannot move (C10, C11).
"""
import re

import alpha21_names as n
import kotlin_alpha21 as k

FILE = "com.ditchoom.file."
TLS = "com.ditchoom.transport.tls."


def a16_file_path(text, path, say):
    if "FilePath" not in text:
        return text
    text, _ = n.code_edits(text, path, r"(?<![\w$.])com\.ditchoom\.file\.FilePath(?![\w$])", lambda m: FILE + "path.FilePath")
    if not path.endswith(".kt"):
        return text
    text = n.import_line(text, FILE + "FilePath", FILE + "path.FilePath")
    s = k.view(text, path)
    body = re.sub(r"^import .*$", "", s, flags=re.M)
    needs = re.search(r"(?<![\w$.])FilePath(?![\w$])", body) is not None
    if needs and re.search(r"^import com\.ditchoom\.file\.path\.(FilePath|\*)\s*$", text, re.M) is None and re.search(r"^package com\.ditchoom\.file\.path\s*$", text, re.M) is None:
        if re.search(r"^import com\.ditchoom\.file\.\*\s*$", text, re.M) or "package com.ditchoom.file\n" in text:
            text = k.with_import(text, FILE + "path.FilePath")
    return text


def a17_durability(text, path, say):
    if "Durability" not in text:
        return text
    text, _ = n.code_edits(text, path, r"(?<![\w$.])Durability\.None(?![\w$])", lambda m: "Durability.InSystem")
    text, _ = n.code_edits(text, path, r"(?<![\w$.])Durability\.Flushed(?![\w$])", lambda m: "Durability.OnDisk")
    return text


def a18_insecure_tls_api(text, path, say):
    if "InsecureTlsApi" not in text:
        return text
    old = "com.ditchoom.transport.InsecureTlsApi"
    text, _ = n.code_edits(text, path, r"(?<![\w$.])com\.ditchoom\.transport\.InsecureTlsApi(?![\w$])", lambda m: TLS + "InsecureTlsApi")
    # the opt-in of a build script or a compiler argument names it in a string
    text = text.replace(f'"{old}"', f'"{TLS}InsecureTlsApi"')
    if path.endswith(".kt"):
        text = n.import_line(text, old, TLS + "InsecureTlsApi")
        body = re.sub(r"^import .*$", "", k.view(text, path), flags=re.M)
        if (
            re.search(r"(?<![\w$.])InsecureTlsApi(?![\w$])", body)
            and re.search(r"^package com\.ditchoom\.transport\s*$", text, re.M)
            and "package com.ditchoom.transport.tls" not in text
        ):
            text = k.with_import(text, TLS + "InsecureTlsApi")
    return text


def tls_of_two_files(text, path, say):
    s = k.view(text, path)
    for m in re.finditer(r"(?<![\w$])QuicTlsConfig\s*\.\s*of\s*\(([^()]*)\)", s):
        if "," in m.group(1):
            say(m.start(), "QuicTlsConfig.of(chain, key) of two files is QuicTlsConfig.of(TlsIdentity.pem(chain, key)): the identity takes the text, not the path")


def file_system_with_text_paths(text, path, say):
    if "FakeFileSystem" not in text:
        return
    s = k.view(text, path)
    for m in re.finditer(r"\.\s*(put|text)\s*\(\s*\"", s):
        say(m.start(), "FakeFileSystem.put/text/files take a FilePath now: FilePath.of(text) answers an Outcome")


k.register("A16", a16_file_path, False, "com.ditchoom.file.FilePath is com.ditchoom.file.path.FilePath")
k.register("A17", a17_durability, False, "Durability.None is InSystem, Durability.Flushed is OnDisk")
k.register("A18", a18_insecure_tls_api, False, "InsecureTlsApi is in com.ditchoom.transport.tls")
k.REPORTS["C10"] = tls_of_two_files
k.REPORT_ROWS["C10"] = "QuicTlsConfig.of(chain, key) of two file paths: QuicTlsConfig.of(TlsIdentity.pem(chain, key))"
k.REPORTS["C11"] = file_system_with_text_paths
k.REPORT_ROWS["C11"] = "FakeFileSystem.put(\"text\", ...), text(\"...\"): a FilePath now"
