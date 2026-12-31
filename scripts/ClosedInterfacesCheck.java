import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * No public interface of a module's API is open to implementers by accident.
 *
 *     java scripts/ClosedInterfacesCheck.java <repository root>
 *     java scripts/ClosedInterfacesCheck.java --selftest
 *
 * An interface an app may implement can never get a member without breaking that app. So every public interface in the production source sets of
 * the modules in MODULES that is neither `sealed` nor `fun` must say how it is closed or why it is open:
 * `@SubclassOptInRequired(...)`, or an `@Internal...` marker on it, or `@EngineApi` (its implementers are authors of protocols and engines, who
 * opted in), or a line `Name reason` in scripts/open-interfaces.txt (an app is meant to implement it; the reason says so). An entry that names no open interface any more fails too, so the list cannot rot.
 * Finding no interface at all is a failure: a scan that matched nothing must not look like a clean one.
 */
public class ClosedInterfacesCheck {
    static final List<String> MODULES = List.of("quic", "http3", "webtransport", "tcp", "udp", "http", "http-core", "http1", "http2", "io", "sans-io", "websocket");
    static final String ALLOW = "scripts/open-interfaces.txt";
    static final Pattern DECL = Pattern.compile("^(\\s*)((?:[a-z]+\\s+)*)interface\\s+`?(\\w+)`?");
    static final Pattern CLOSING_MARKER = Pattern.compile("@(Internal\\w*|EngineApi\\b)");
    static final Pattern CONTAINER = Pattern.compile("^(\\s*)((?:[a-z]+\\s+)*)(?:class|object|interface)\\s+`?(\\w+)`?");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: ClosedInterfacesCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int seen = run(Path.of(args[0]), failures);
        System.out.println("ClosedInterfacesCheck: " + seen + " public interfaces looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("ClosedInterfacesCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int run(Path root, List<String> failures) throws IOException {
        Map<String, String> allow = new TreeMap<>();
        Path allowFile = root.resolve(ALLOW);
        if (Files.isRegularFile(allowFile)) {
            for (String line : Files.readAllLines(allowFile)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] parts = t.split("\\s+", 2);
                if (parts.length < 2 || parts[1].isBlank()) failures.add(ALLOW + ": " + parts[0] + " has no reason");
                else allow.put(parts[0], parts[1]);
            }
        }
        TreeSet<String> openNames = new TreeSet<>();
        int seen = 0;
        for (String module : MODULES) {
            Path srcDir = root.resolve(module).resolve("src");
            if (!Files.isDirectory(root.resolve(module).resolve("src/commonMain/kotlin"))) {
                failures.add("no commonMain sources under " + module + "; refusing to pass an empty scan");
                continue;
            }
            List<Path> files = new ArrayList<>();
            // commonMain and every platform main set (androidMain, jvmMain, appleMain, ...): a public interface there is as open as one in common
            try (Stream<Path> walk = Files.walk(srcDir)) {
                walk.filter(p -> p.toString().endsWith(".kt") && mainSetFile(srcDir.relativize(p).toString())).sorted().forEach(files::add);
            }
            for (Path file : files) {
                String rel = root.relativize(file).toString();
                String[] lines = Files.readString(file).split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    Matcher m = DECL.matcher(lines[i]);
                    if (!m.find()) continue;
                    String mods = m.group(2);
                    if (hidden(mods) || mods.contains("external") || mods.contains("sealed") || mods.contains("fun")) continue;
                    if (enclosingHidden(lines, i, m.group(1).length())) continue;
                    seen++;
                    String name = m.group(3);
                    String notes = annotations(lines, i);
                    if (notes.contains("@SubclassOptInRequired") || CLOSING_MARKER.matcher(notes).find()) continue;
                    openNames.add(name);
                    if (!allow.containsKey(name)) {
                        failures.add(rel + ":" + (i + 1) + ": public interface " + name
                            + " is open to implementers: add @SubclassOptInRequired, or a line `" + name + " <why an app implements it>` to " + ALLOW);
                    }
                }
            }
        }
        if (seen == 0) failures.add("no public interface found; refusing to pass an empty scan");
        for (String name : allow.keySet()) {
            if (!openNames.contains(name)) failures.add(ALLOW + ": " + name + " is not an open public interface any more: drop the line");
        }
        return seen;
    }

    /** True for a source file of a production set: `src/<name>Main/...` or a shared `*Impl`/`wholeResponse`-style set that is not a test set. */
    static boolean mainSetFile(String rel) {
        String set = rel.split("/")[0];
        return set.endsWith("Main") || set.endsWith("Impl") || set.equals("seatShared") || set.equals("acceptedSocketScope")
            || set.equals("appleDelayTimer") || set.equals("appleLoopTimer");
    }

    static boolean hidden(String mods) {
        return mods.contains("internal") || mods.contains("private") || mods.contains("protected");
    }

    /** True when a declaration the line is nested in (by indentation) is not public. */
    static boolean enclosingHidden(String[] lines, int at, int indent) {
        int want = indent;
        for (int i = at - 1; i >= 0 && want > 0; i--) {
            Matcher m = CONTAINER.matcher(lines[i]);
            if (m.find() && m.group(1).length() < want) {
                if (hidden(m.group(2)) || CLOSING_MARKER.matcher(annotations(lines, i)).find()) return true;
                want = m.group(1).length();
            }
        }
        return false;
    }

    /** The annotation text above a declaration: up to the blank line, the end of the previous declaration or the end of its KDoc. */
    static String annotations(String[] lines, int at) {
        StringBuilder out = new StringBuilder(lines[at]);
        for (int i = at - 1; i >= 0; i--) {
            String t = lines[i].strip();
            if (t.isEmpty() || t.endsWith("*/") || t.endsWith("}") || t.startsWith("package ") || t.startsWith("import ")) break;
            out.append('\n').append(t);
        }
        return out.toString();
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path tmp = Files.createTempDirectory("closed-interfaces");
        String closed = "package b\n\n@SubclassOptInRequired(X::class)\ninterface Closed3\n";
        write(tmp, "quic/src/commonMain/kotlin/A.kt",
            "package a\n\n@SubclassOptInRequired(InternalSocketApi::class)\ninterface Closed\n\n@IoDsl\n@SubclassOptInRequired(X::class)\npublic interface ClosedToo {\n}\n\n"
                + "sealed interface S\n\nfun interface F { fun f() }\n\ninternal interface Hidden\n\n@InternalQuicApi\ninterface Marked\n\n@EngineApi\ninterface ForAuthors\n\n"
                + "internal class Inner {\n    interface NestedHidden\n}\n\n@InternalQuicApi\nclass Marked2 {\n    interface NestedBehindMarker\n}\n\n/** doc */\ninterface Allowed\n");
        write(tmp, "http3/src/commonMain/kotlin/B.kt", closed);
        write(tmp, "webtransport/src/commonMain/kotlin/C.kt", "package c\n\n@SubclassOptInRequired(X::class)\ninterface Closed4\n");
        write(tmp, ALLOW, "# open on purpose\nAllowed an app implements it\n");
        for (String module : MODULES) {
            if (!List.of("quic", "http3", "webtransport").contains(module)) {
                write(tmp, module + "/src/commonMain/kotlin/M.kt", "package m\n\n@SubclassOptInRequired(X::class)\ninterface Closed_" + module.replace('-', '_') + "\n");
            }
        }
        write(tmp, "tcp/src/commonTest/kotlin/T.kt", "package t\n\ninterface OnlyInATest\n");
        write(tmp, "tcp/src/jvmMain/kotlin/J.kt", "package j\n\nexternal interface JsShape\n\n@SubclassOptInRequired(X::class)\ninterface ClosedInJvm\n");
        expect(tmp, "clean tree", 0, "");
        write(tmp, "io/src/androidMain/kotlin/P.kt", "package p\n\npublic interface PlatformOnly\n");
        expect(tmp, "a planted open interface in a platform main set", 1, "public interface PlatformOnly is open to implementers");
        Files.delete(tmp.resolve("io/src/androidMain/kotlin/P.kt"));
        write(tmp, "http3/src/commonMain/kotlin/B.kt", closed + "\nclass Holder {\n    interface Nested\n}\n");
        expect(tmp, "a nested open interface", 1, "public interface Nested is open to implementers");
        write(tmp, "http3/src/commonMain/kotlin/B.kt", closed + "\n@EngineApiLike\ninterface AlmostMarked\n");
        expect(tmp, "a marker that only begins like @EngineApi", 1, "public interface AlmostMarked is open to implementers");
        write(tmp, "http3/src/commonMain/kotlin/B.kt", closed + "\ninterface Planted {\n    fun f()\n}\n");
        expect(tmp, "a planted open interface", 1, "public interface Planted is open to implementers");
        write(tmp, "http3/src/commonMain/kotlin/B.kt", closed);
        write(tmp, ALLOW, "Allowed an app implements it\nGone x\n");
        expect(tmp, "a stale allow entry", 1, "Gone is not an open public interface");
        write(tmp, ALLOW, "Allowed\n");
        expect(tmp, "an allow entry without a reason", 2, "Allowed has no reason");
        expect(Files.createTempDirectory("closed-interfaces-empty"), "no sources", MODULES.size() + 1, "refusing to pass an empty scan");
        System.out.println("ClosedInterfacesCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void write(Path root, String rel, String text) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    static void expect(Path root, String what, int failures, String mention) throws IOException {
        List<String> got = new ArrayList<>();
        run(root, got);
        if (got.size() != failures || (!mention.isEmpty() && got.stream().noneMatch(s -> s.contains(mention)))) {
            System.err.println("selftest FAILED: " + what + ": expected " + failures + " failure(s) mentioning '" + mention + "', got " + got);
            System.exit(1);
        }
    }
}
