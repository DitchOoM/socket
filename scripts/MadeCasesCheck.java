import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A public failure or delivery that an app can handle is one that something answers.
 *
 *     java scripts/MadeCasesCheck.java <repository root>
 *     java scripts/MadeCasesCheck.java --selftest
 *
 * `Timeout.StreamOpen`, `TlsIdentityFault.ClientIdentityUnsupported` and the whole of `TcpDelivery` were public and nothing made one: whoever wrote a
 * `when` handled what cannot happen. Two rules, on the production sources:
 *
 *  - Every case of the socket failures (the sealed groups in TransportFailure.kt and SocketFaults.kt, and the entries of `TlsIdentityFault`) is made in another
 *    file: it stands there as `Group.Case`, and not only behind `is` or as the label of a branch.
 *  - Every sealed type whose name ends in `Delivery` is named in another file.
 *
 * A run that found no case or no delivery fails.
 */
public class MadeCasesCheck {
    static final List<String> FAILURES =
        List.of(
            "src/commonMain/kotlin/com/ditchoom/transport/TransportFailure.kt",
            "src/commonMain/kotlin/com/ditchoom/transport/SocketFaults.kt");
    static final Pattern SOURCE = Pattern.compile("(^|/)src/([A-Za-z0-9]*Main|appleNativeImpl|seatShared|loopShared)/.*\\.kt$");
    static final Pattern SKIPPED = Pattern.compile("(^|/)(build|\\.git|\\.gradle|node_modules|benchmarks|testsuite|[a-z0-9-]*testkit)/");
    static final Pattern GROUP = Pattern.compile("^( *)(?:public )?sealed interface (\\w+)");
    static final Pattern CASE = Pattern.compile("^( *)(?:public )?(?:data object|class) (\\w+)");
    static final Pattern ENTRY = Pattern.compile("^    ([A-Z]\\w*)\\(\"");
    static final Pattern DELIVERY = Pattern.compile("(?m)^(?:public )?sealed interface (\\w*Delivery)\\b");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: MadeCasesCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int[] seen = run(Path.of(args[0]), failures);
        System.out.println("MadeCasesCheck: " + seen[0] + " cases, " + seen[1] + " delivery types");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("MadeCasesCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int[] run(Path root, List<String> failures) throws IOException {
        TreeMap<String, String> texts = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (SOURCE.matcher(rel).find() && !SKIPPED.matcher(rel).find()) texts.put(rel, Code.stripped(Files.readString(p, StandardCharsets.UTF_8)));
            }
        }
        StringBuilder elsewhere = new StringBuilder();
        for (var e : texts.entrySet()) if (!FAILURES.contains(e.getKey())) elsewhere.append(made(e.getValue()));
        int cases = 0;
        for (String file : FAILURES) {
            Path p = root.resolve(file);
            if (!Files.isRegularFile(p)) continue;
            String group = "";
            int indent = 0;
            boolean faults = false;
            for (String line : Files.readAllLines(p)) {
                Matcher g = GROUP.matcher(line);
                if (g.find()) {
                    group = g.group(2);
                    indent = g.group(1).length();
                    faults = false;
                    continue;
                }
                if (line.startsWith("enum class ")) {
                    faults = line.startsWith("enum class TlsIdentityFault");
                    group = "";
                    continue;
                }
                if (line.equals("}")) group = "";
                Matcher c = faults ? ENTRY.matcher(line) : CASE.matcher(line);
                if (!c.find()) continue;
                String owner = faults ? "TlsIdentityFault" : group;
                String name = faults ? c.group(1) : c.group(2);
                if (owner.isEmpty() || owner.equals("PlatformDetail") || (!faults && c.group(1).length() != indent + 4)) continue;
                cases++;
                if (!Pattern.compile("\\b" + owner + "\\." + name + "\\b").matcher(elsewhere).find()) {
                    failures.add(file + ": " + owner + "." + name + " is public and nothing makes one");
                }
            }
        }
        int deliveries = 0;
        for (var e : texts.entrySet()) {
            Matcher d = DELIVERY.matcher(e.getValue());
            while (d.find()) {
                deliveries++;
                Pattern named = Pattern.compile("\\b" + d.group(1) + "\\b");
                if (texts.entrySet().stream().noneMatch(o -> !o.getKey().equals(e.getKey()) && named.matcher(o.getValue()).find())) {
                    failures.add(e.getKey() + ": " + d.group(1) + " is public and nothing answers one");
                }
            }
        }
        if (cases == 0) failures.add("no failure case was found under " + root);
        if (deliveries == 0) failures.add("no delivery type was found under " + root);
        return new int[] {cases, deliveries};
    }

    /** [code] without what only reads a case: imports, `is Group.Case`, and the labels of the branches of a `when`. */
    static String made(String code) {
        StringBuilder b = new StringBuilder();
        for (String line : code.split("\n")) {
            if (line.startsWith("import ")) continue;
            String kept = line.replaceAll("\\bis\\s+[\\w.]+", "");
            kept = kept.replaceFirst("^\\s*[\\w.]+(\\s*,\\s*[\\w.]*)*\\s*->", "");
            if (kept.matches("\\s*[\\w.]+,\\s*")) continue;
            b.append(kept).append('\n');
        }
        return b.toString();
    }

    /** Kotlin without its comments and strings. */
    static class Code {
        static String stripped(String s) {
            StringBuilder b = new StringBuilder(s.length());
            int i = 0, n = s.length();
            while (i < n) {
                if (s.startsWith("//", i)) {
                    while (i < n && s.charAt(i) != '\n') i++;
                } else if (s.startsWith("/*", i)) {
                    int end = s.indexOf("*/", i + 2);
                    i = end < 0 ? n : end + 2;
                } else if (s.startsWith("\"\"\"", i)) {
                    int end = s.indexOf("\"\"\"", i + 3);
                    i = end < 0 ? n : end + 3;
                } else if (s.charAt(i) == '"') {
                    i++;
                    while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') i += s.charAt(i) == '\\' ? 2 : 1;
                    i++;
                } else {
                    b.append(s.charAt(i++));
                }
            }
            return b.toString();
        }
    }

    // ---- self test

    static int bad;

    static void selftest() throws IOException {
        Path dir = Files.createTempDirectory("made-cases-check");
        String failure = FAILURES.get(0);
        String use = "tcp/src/jsMain/kotlin/A.kt";
        write(dir, failure, "sealed interface TransportFailure {\n    sealed interface Timeout : TransportFailure {\n        class Read(\n        ) : Timeout\n\n        data object StreamOpen : Timeout\n    }\n}\n");
        write(dir, "quic/src/commonMain/kotlin/D.kt", "sealed interface QuicDelivery\n");
        write(dir, use, "fun a(d: QuicDelivery) = TransportFailure.Timeout.Read()\nfun b(t: Timeout) = when (t) {\n    is Timeout.Read -> 1\n    Timeout.StreamOpen -> 2\n}\n// Timeout.StreamOpen\n");
        tree("a case that is only read", dir, List.of(failure + ": Timeout.StreamOpen is public and nothing makes one"));
        write(dir, use, "fun a(d: QuicDelivery) = if (x) TransportFailure.Timeout.Read() else Timeout.StreamOpen\n");
        tree("cases that are made", dir, List.of());
        write(dir, use, "fun a() = if (x) TransportFailure.Timeout.Read() else Timeout.StreamOpen\n");
        tree("a delivery nobody answers", dir, List.of("quic/src/commonMain/kotlin/D.kt: QuicDelivery is public and nothing answers one"));
        write(dir, use, "fun a(d: QuicDelivery) = 1\n");
        write(dir, failure, "enum class TlsIdentityFault(\n) {\n    Unreadable(\"x\"),\n}\n");
        tree("an entry nobody makes", dir, List.of(failure + ": TlsIdentityFault.Unreadable is public and nothing makes one"));
        System.out.println(bad == 0 ? "selftest ok" : "selftest FAILED: " + bad);
        if (bad > 0) System.exit(1);
    }

    static void write(Path root, String file, String text) throws IOException {
        Files.createDirectories(root.resolve(file).getParent());
        Files.write(root.resolve(file), text.getBytes(StandardCharsets.UTF_8));
    }

    static void tree(String what, Path root, List<String> want) throws IOException {
        List<String> got = new ArrayList<>();
        run(root, got);
        boolean ok = got.toString().equals(want.toString());
        if (!ok) bad++;
        System.out.println((ok ? "ok    " : "FAIL  ") + what + (ok ? "" : ": got " + got + ", want " + want));
    }
}
