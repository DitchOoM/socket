import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * No public entry point reaches the 4.x QUIC stack.
 *
 *     java scripts/EntryPointIsolationCheck.java <repository root>
 *     java scripts/EntryPointIsolationCheck.java --selftest
 *
 * The 4.x stack is every public top-level type of :socket-quic's engine (its main source sets but commonMain, which is
 * the API, and package `com.ditchoom.socket.quic.core`), plus the names of the removed engine interface (QuicEngine,
 * QuicEngineSpi, UnsupportedQuicEngine), which :socket-quic may not declare again. The entry points are :socket-quic's
 * own (ConnectQuic*.kt, and QuicStack*.kt, each platform's way into the core) and all of :socket-http3,
 * :socket-webtransport and :socket-testsuite; their main sources may not mention any of those names, and may not mention
 * package `quic.core` at all. Everything in package `quic.core` must be `internal` or `private`.
 *
 * Core production sources (package `quic.core`, every main source set of :socket-quic) may not mention the
 * 4.x declarations in CORE_FORBIDDEN_4X: the driver, its commands, the engine, the UDP channel seam, the send window,
 * the deadline timer and the 4.x connection setup, so those files can be deleted.
 *
 * Every violation fails; there is no allow-list.
 * Finding no source at all is a failure: a scan that matched nothing must not look like a clean one.
 */
public class EntryPointIsolationCheck {
    static final String QUIC = "socket-quic";
    /** The source set of :socket-quic every target has: the API, which is not the engine. */
    static final String API_DIR = QUIC + "/src/commonMain/";
    static final Pattern QUIC_ENTRY_FILE = Pattern.compile("(?:ConnectQuic|QuicStack)(?:\\.\\w+)?\\.kt");
    static final String CORE_DIR = "/com/ditchoom/socket/quic/core/";
    static final List<String> ENTRY_MODULES = List.of("socket-http3", "socket-webtransport", "socket-testsuite");
    static final List<String> QUIC_ENGINE_SURFACE = List.of("QuicEngine", "QuicEngineSpi", "UnsupportedQuicEngine");
    /** 4.x names package quic.core must never mention, whole-word: UdpSocketChannelFactory is not UdpChannelFactory. */
    static final Set<String> CORE_FORBIDDEN_4X = Set.of(
        "QuicheDriver", "QuicheCmd", "QuicheEngine", "UdpChannel", "SendWindow", "DeadlineTimer",
        "CommonJvmWithQuicConnection", "UdpChannelFactory");

    static final Pattern TYPE_DECL = Pattern.compile("^((?:[a-z]+\\s+)*)(?:class|object|interface|typealias)\\s+`?(\\w+)`?");
    static final Pattern CORE_PUBLIC = Pattern.compile(
        "^(?:public\\s+|open\\s+|abstract\\s+|sealed\\s+|data\\s+|enum\\s+|value\\s+|inline\\s+|const\\s+|expect\\s+|actual\\s+|annotation\\s+|suspend\\s+|tailrec\\s+|operator\\s+)*"
            + "(?:class|object|interface|typealias|fun|val|var)\\b");
    static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    static final Pattern CORE_REFERENCE = Pattern.compile("\\bquic\\s*\\.\\s*core\\b");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: EntryPointIsolationCheck <repository root> | --selftest");
            System.exit(2);
        }
        Path root = Path.of(args[0]);
        Result result = run(root);
        System.out.println("EntryPointIsolationCheck: " + result.scanned + " entry-point files, " + result.fourX + " 4.x names");
        for (String line : result.failures) System.err.println(line);
        if (!result.failures.isEmpty()) {
            System.err.println("EntryPointIsolationCheck: " + result.failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    record Result(int scanned, int fourX, List<String> failures) {}

    static Result run(Path root) throws IOException {
        List<String> failures = new ArrayList<>();
        Set<String> fourX = new TreeSet<>(QUIC_ENGINE_SURFACE);
        Set<String> declaredEngineSurface = new TreeSet<>();

        List<Path> quicFiles = mainSources(root, QUIC);
        if (quicFiles.isEmpty()) failures.add("no source found under " + QUIC + "; refusing to pass an empty scan");
        for (Path file : quicFiles) {
            String rel = rel(root, file);
            boolean inCore = rel.contains(CORE_DIR);
            String text = stripped(file);
            if (inCore) {
                Set<String> mentioned = new TreeSet<>();
                Matcher id = IDENTIFIER.matcher(text);
                while (id.find()) if (CORE_FORBIDDEN_4X.contains(id.group())) mentioned.add(id.group());
                for (String name : mentioned) failures.add(rel + ": core production source references 4.x declaration " + name);
            }
            for (String line : text.split("\n", -1)) {
                if (inCore) {
                    if (CORE_PUBLIC.matcher(line).find()) failures.add(rel + ": public declaration in package quic.core: " + line.strip());
                    continue;
                }
                if (rel.startsWith(API_DIR)) continue;
                Matcher m = TYPE_DECL.matcher(line);
                if (m.find() && !m.group(1).contains("internal") && !m.group(1).contains("private")) fourX.add(m.group(2));
            }
        }
        for (Path file : quicFiles) {
            for (String name : QUIC_ENGINE_SURFACE) {
                if (Pattern.compile("\\b(?:class|object|interface)\\s+" + name + "\\b").matcher(stripped(file)).find()) declaredEngineSurface.add(name);
            }
        }
        for (String name : declaredEngineSurface) {
            failures.add("socket-quic declares " + name + " again: the engine interface was removed");
        }

        List<Path> entries = new ArrayList<>();
        for (Path file : quicFiles) if (QUIC_ENTRY_FILE.matcher(file.getFileName().toString()).matches()) entries.add(file);
        if (entries.isEmpty()) failures.add("no entry point found in " + QUIC + "; refusing to pass an empty scan");
        for (String module : ENTRY_MODULES) entries.addAll(mainSources(root, module));
        for (Path file : entries) {
            String rel = rel(root, file);
            String text = stripped(file);
            if (CORE_REFERENCE.matcher(text).find()) failures.add(rel + ": mentions package quic.core");
            Set<String> names = new TreeSet<>();
            Matcher id = IDENTIFIER.matcher(text);
            while (id.find()) if (fourX.contains(id.group())) names.add(id.group());
            for (String name : names) failures.add(rel + ": references 4.x type " + name);
        }

        return new Result(entries.size(), fourX.size(), failures);
    }

    /** `<module>/src/<set>Main/kotlin` for every source set whose name ends in Main. */
    static List<Path> mainSources(Path root, String module) throws IOException {
        Path src = root.resolve(module).resolve("src");
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(src)) return out;
        try (Stream<Path> sets = Files.list(src)) {
            for (Path set : (Iterable<Path>) sets.filter(p -> p.getFileName().toString().endsWith("Main"))::iterator) {
                Path kotlin = set.resolve("kotlin");
                if (!Files.isDirectory(kotlin)) continue;
                try (Stream<Path> walk = Files.walk(kotlin)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    static String rel(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    static String stripped(Path file) throws IOException {
        return strip(Files.readString(file));
    }

    /** Blanks comments and string literals, keeping line structure. */
    static String strip(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (s.startsWith("//", i)) {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (s.startsWith("/*", i)) {
                int depth = 0;
                while (i < n) {
                    if (s.startsWith("/*", i)) { depth++; i += 2; }
                    else if (s.startsWith("*/", i)) { depth--; i += 2; if (depth == 0) break; }
                    else { if (s.charAt(i) == '\n') out.append('\n'); i++; }
                }
            } else if (s.startsWith("\"\"\"", i)) {
                i += 3;
                while (i < n && !s.startsWith("\"\"\"", i)) { if (s.charAt(i) == '\n') out.append('\n'); i++; }
                i += 3;
            } else if (c == '"') {
                i++;
                while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') i += s.charAt(i) == '\\' ? 2 : 1;
                i++;
            } else if (c == '\'' && i + 2 < n && (s.charAt(i + 2) == '\'' || s.charAt(i + 1) == '\\')) {
                i++;
                while (i < n && s.charAt(i) != '\'') i += s.charAt(i) == '\\' ? 2 : 1;
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path root = Files.createTempDirectory("entry-point-isolation");
        write(root, QUIC + "/src/quicheMain/kotlin/com/ditchoom/socket/quic/Engine.kt",
            "package com.ditchoom.socket.quic\nobject LegacyEngine\ninternal class HiddenThing\n");
        write(root, QUIC + "/src/quicheMain/kotlin/com/ditchoom/socket/quic/core/Core.kt",
            "package com.ditchoom.socket.quic.core\ninternal class CoreThing\n");
        write(root, "socket-quic/src/commonMain/kotlin/com/ditchoom/socket/quic/Api.kt",
            "interface QuicConnection\n");
        String clean = "package p\n// LegacyEngine in a comment\nval s = \"LegacyEngine\"\nclass Mine { val h = HiddenThing }\n";
        write(root, "socket-quic/src/commonMain/kotlin/ConnectQuic.kt", clean);
        expect(root, 0, "clean tree passes");

        write(root, "socket-quic/src/jvmMain/kotlin/QuicStack.jvm.kt", "package p\nval e = LegacyEngine\n");
        expect(root, 1, "new violation fails");
        Files.delete(root.resolve("socket-quic/src/jvmMain/kotlin/QuicStack.jvm.kt"));
        expect(root, 0, "a fixed violation passes");

        write(root, "socket-http3/src/jvmMain/kotlin/Core.kt", "import com.ditchoom.socket.quic.core.CoreThing\n");
        expect(root, 1, "import of package core fails");
        Files.delete(root.resolve("socket-http3/src/jvmMain/kotlin/Core.kt"));

        write(root, "socket-webtransport/src/commonMain/kotlin/Spi.kt", "@QuicEngineSpi\nval x = 1\n");
        expect(root, 1, "engine surface name fails");
        Files.delete(root.resolve("socket-webtransport/src/commonMain/kotlin/Spi.kt"));

        write(root, "socket-quic/src/commonMain/kotlin/com/ditchoom/socket/quic/Engine.kt", "interface QuicEngine\n");
        expect(root, 1, "declaring the removed engine interface again fails");
        Files.delete(root.resolve("socket-quic/src/commonMain/kotlin/com/ditchoom/socket/quic/Engine.kt"));

        write(root, QUIC + "/src/jvmMain/kotlin/com/ditchoom/socket/quic/core/Open.kt", "package x\nclass Leaky\n");
        expect(root, 1, "public declaration in core fails");
        write(root, QUIC + "/src/jvmMain/kotlin/com/ditchoom/socket/quic/core/Open.kt", "package x\nprivate fun ok() {}\n");
        expect(root, 0, "private declaration in core passes");

        String coreFile = QUIC + "/src/quicheMain/kotlin/com/ditchoom/socket/quic/core/Uses4x.kt";
        write(root, coreFile, "package x\ninternal val d = QuicheDriver.capabilities\n");
        expect(root, 1, "core reference to a 4.x declaration fails");
        write(root, coreFile, "package x\n// QuicheDriver in a comment\ninternal val d = UdpSocketChannelFactory\n");
        expect(root, 0, "comment mention and a different identifier pass");
        write(root, coreFile, "package x\ninternal val d = UdpChannelFactory\n");
        expect(root, 1, "core reference to UdpChannelFactory fails");
        write(root, QUIC + "/src/jvmTest/kotlin/com/ditchoom/socket/quic/core/T.kt", "val d = QuicheDriver\n");
        Files.delete(root.resolve(coreFile));
        expect(root, 0, "core test source sets are not scanned");

        write(root, "socket-quic/src/commonTest/kotlin/T.kt", "val e = LegacyEngine\n");
        expect(root, 0, "test source sets are not scanned");
        System.out.println("EntryPointIsolationCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    static void expect(Path root, int failures, String what) throws IOException {
        List<String> got = run(root).failures;
        if (got.size() != failures) {
            System.err.println("selftest FAILED: " + what + ": expected " + failures + " failure(s), got " + got);
            System.exit(1);
        }
    }
}
