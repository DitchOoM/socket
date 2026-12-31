import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What switches the check of a server's certificate off carries {@code @InsecureTlsApi}, and nobody takes the marker away for others.
 *
 * <pre>
 *     java scripts/InsecureTlsCheck.java &lt;repository root&gt;
 *     java scripts/InsecureTlsCheck.java --selftest
 * </pre>
 *
 * The compiler asks for the marker, or for an {@code @OptIn}, wherever such a value is named. So these four hold it:
 *  1. each value of [VALUES] is declared with the marker, as is any other public declaration whose name says the same ([SAYS_SO]);
 *  2. in the main sources of the modules an {@code @OptIn} stands on one function or property, never on a file or a class, and each file that
 *     has one is in {@code scripts/insecure-tls-allowed.txt} with its number and reason. A new line there is read by a reviewer: the function
 *     handles the case, or it hands an insecure value on and carries the marker itself;
 *  3. such a function at the top of a file is not public API: a public one carries the marker (of a member the reason in the list has to tell);
 *  4. no build file but those of [OPTS_TESTS_IN] opts a compilation in.
 */
public final class InsecureTlsCheck {
    private static final String MARKER = "InsecureTlsApi";
    private static final String ALLOWED = "scripts/insecure-tls-allowed.txt";

    private record Value(String file, Pattern declaration) {}

    private static final List<Value> VALUES = List.of(
        new Value("src/commonMain/kotlin/com/ditchoom/transport/tls/CertificateCheck.kt", Pattern.compile("^\\s*Skipped,")),
        new Value("src/commonMain/kotlin/com/ditchoom/transport/tls/CertificateCheck.kt", Pattern.compile("^\\s*data object Skipped\\b")),
        new Value("src/commonMain/kotlin/com/ditchoom/transport/tls/CertificateCheck.kt", Pattern.compile("^\\s*class VerifiersOnly\\b")),
        new Value("quic/src/commonMain/kotlin/com/ditchoom/quic/trust/QuicCertificateCheck.kt", Pattern.compile("^\\s*data object Skipped\\b")),
        new Value("tcp/src/commonMain/kotlin/com/ditchoom/tcp/TlsConfig.kt", Pattern.compile("^\\s*val Insecure\\b")));

    /** A declaration, not an override or a constructor's parameter, whose name says that nothing is checked. */
    private static final Pattern SAYS_SO = Pattern.compile(
        "^\\s*(?:public )?(?:data |suspend |inline |const )*(?:fun|val|var|object|class) (?:[\\w<>.]+\\.)?"
            + "((?:\\w*[a-z])?(?:(?<!Upgrade)Insecure(?!TlsApi)|TrustAll|TrustsAll|AcceptAny|WithoutCertificateCheck|NoCertificateCheck)\\w*"
            + "|(?:insecure|trustAll|acceptAny)\\w*)");
    private static final Pattern OPT_IN = Pattern.compile("@(file:)?OptIn\\([^)]*\\b" + MARKER + "\\b[^)]*\\)");
    private static final Pattern DECLARES = Pattern.compile("^\\s*(?:(\\w+) )*?(fun|val|var|class|interface|object)\\b");

    /** The root build, and the consumer that shows what the guide tells an app to write for its tests. */
    private static final List<String> OPTS_TESTS_IN = List.of("build.gradle.kts", ".ci/consumer-smoke/build.gradle.kts");

    /** Not API of ours: tests that ship as a module, and what is never published. */
    private static final Pattern NOT_PUBLISHED = Pattern.compile("(testsuite|benchmarks|js-slice|js-check|scripts|ios-probe|docs|tools|test-shared|build-logic|\\.ci|api-ksp|quic-quiche-(?:sim|diag|testfixture))/.*");

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("usage: InsecureTlsCheck <repository root> | --selftest");
            System.exit(2);
        }
        if (args[0].equals("--selftest")) {
            selftest();
            return;
        }
        List<String> found = check(Path.of(args[0]));
        found.forEach(System.out::println);
        System.out.println("InsecureTlsCheck: " + found.size() + " problems");
        System.exit(found.isEmpty() ? 0 : 1);
    }

    private static List<String> check(Path root) throws IOException {
        Map<String, String> main = new TreeMap<>();
        Map<String, String> builds = new TreeMap<>();
        try (Stream<Path> all = Files.walk(root)) {
            for (Path p : (Iterable<Path>) all.filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/.git"))::iterator) {
                String path = root.relativize(p).toString().replace('\\', '/');
                if (path.endsWith(".kts") || path.endsWith("Plugin.kt")) builds.put(path, Files.readString(p));
                else if (path.endsWith(".kt") && path.matches("(?:.*/)?src/(?!\\w*[tT]est\\w*/)\\w+/.*") && !NOT_PUBLISHED.matcher(path).matches())
                    main.put(path, Files.readString(p));
            }
        }
        Path list = root.resolve(ALLOWED);
        return problems(main, builds, Files.exists(list) ? Files.readAllLines(list) : List.of());
    }

    static List<String> problems(Map<String, String> main, Map<String, String> builds, List<String> allowed) {
        List<String> found = new ArrayList<>();
        for (Value value : VALUES) {
            String text = main.get(value.file);
            if (text == null) {
                found.add(value.file + ": not there, and it declares an insecure value (say where it is in VALUES)");
                continue;
            }
            String[] lines = text.split("\n");
            int at = -1;
            for (int i = 0; i < lines.length; i++) if (value.declaration.matcher(lines[i]).find()) at = i;
            if (at < 0) found.add(value.file + ": no " + value.declaration + " (say where it is in VALUES)");
            else if (!marked(lines, at)) found.add(value.file + ":" + (at + 1) + ": without @" + MARKER);
        }
        Map<String, Integer> optIns = new TreeMap<>();
        for (var file : main.entrySet()) {
            String[] lines = file.getValue().split("\n");
            for (int i = 0; i < lines.length; i++) {
                String at = file.getKey() + ":" + (i + 1) + ": ";
                if (lines[i].strip().startsWith("*") || lines[i].strip().startsWith("//")) continue;
                if (SAYS_SO.matcher(lines[i]).find() && !marked(lines, i)) found.add(at + "says that nothing is checked, without @" + MARKER);
                Matcher optIn = OPT_IN.matcher(lines[i]);
                if (!optIn.find()) continue;
                optIns.merge(file.getKey(), 1, Integer::sum);
                if (optIn.group(1) != null) {
                    found.add(at + "a whole file opts in; put it on the one function that handles the case");
                    continue;
                }
                int d = i;
                while (d < lines.length && (lines[d].isBlank() || lines[d].strip().startsWith("@") && !DECLARES.matcher(withoutAnnotations(lines[d])).find())) d++;
                String declared = d < lines.length ? withoutAnnotations(lines[d]) : "";
                Matcher kind = DECLARES.matcher(declared);
                if (!kind.find()) continue; // An expression of a function's body: narrower still.
                if (kind.group(2).matches("class|interface|object")) found.add(at + "a whole class opts in; put it on the one function that handles the case");
                else if (!declared.matches("\\s*(?:\\w+ )*(?:private|internal|override|actual) .*") && !marked(lines, d)
                    && lines[d].indexOf(lines[d].strip()) == 0)
                    found.add(at + "public API that takes the marker away; mark it with @" + MARKER + " too, or keep it internal");
            }
        }
        Map<String, Integer> listed = new TreeMap<>();
        for (String line : allowed) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\\|", 3);
            if (parts.length < 3 || parts[2].isBlank()) found.add(ALLOWED + ": <file>|<number>|<reason>, not: " + line);
            else listed.put(parts[0], Integer.parseInt(parts[1]));
        }
        for (var used : optIns.entrySet()) {
            int may = listed.getOrDefault(used.getKey(), 0);
            if (used.getValue() != may)
                found.add(used.getKey() + ": opts in to @" + MARKER + " " + used.getValue() + " times, " + ALLOWED + " says " + may);
        }
        for (String path : listed.keySet()) if (!optIns.containsKey(path)) found.add(ALLOWED + ": " + path + " opts in no more, delete the line");
        for (var build : builds.entrySet())
            if (!OPTS_TESTS_IN.contains(build.getKey()) && build.getValue().contains(MARKER))
                found.add(build.getKey() + ": opts a compilation in to @" + MARKER + "; the root build does that for tests, and only for them");
        return found;
    }

    private static String withoutAnnotations(String line) {
        return line.replaceAll("@(?:\\w+:)?[\\w.]+(?:\\([^)]*\\))?\\s*", "");
    }

    /** Whether the declaration at [at] has the marker, on its line or on the annotation lines over it. */
    private static boolean marked(String[] lines, int at) {
        Pattern marker = Pattern.compile("@" + MARKER + "\\b");
        if (marker.matcher(lines[at]).find()) return true;
        for (int i = at - 1; i >= 0 && lines[i].strip().startsWith("@"); i--) if (marker.matcher(lines[i]).find()) return true;
        return false;
    }

    private static void selftest() {
        Map<String, String> good = new TreeMap<>();
        String checks = "src/commonMain/kotlin/com/ditchoom/transport/tls/CertificateCheck.kt";
        String config = "tcp/src/commonMain/kotlin/com/ditchoom/tcp/TlsConfig.kt";
        good.put(checks, "enum class HostnameCheck {\n    @InsecureTlsApi\n    Skipped,\n}\n    @InsecureTlsApi\n    data object Skipped : C\n    @InsecureTlsApi\n    class VerifiersOnly : C\n");
        good.put("quic/src/commonMain/kotlin/com/ditchoom/quic/trust/QuicCertificateCheck.kt", "    @InsecureTlsApi\n    data object Skipped : C\n");
        good.put(config, "        @InsecureTlsApi\n        val Insecure: TlsConfig = x\n");
        good.put("a/src/commonMain/kotlin/A.kt", "@OptIn(InsecureTlsApi::class)\ninternal fun reads() = 1\n@OptIn(InsecureTlsApi::class)\n@InsecureTlsApi\nfun hands() = 1\n");
        List<String> list = List.of("# words", "a/src/commonMain/kotlin/A.kt|2|reads the case");
        Map<String, String> builds = Map.of("build.gradle.kts", "optIn(\"com.ditchoom.transport.InsecureTlsApi\")", "a/build.gradle.kts", "");
        expect("a tree that holds the rules", 0, problems(good, builds, list));
        expect("a value without the marker", 1, problems(with(good, config, "        val Insecure: TlsConfig = x\n"), builds, list).stream().filter(p -> p.contains("TlsConfig.kt:1: without")).toList());
        expect("verifiers alone without the marker", 1, problems(with(good, checks, good.get(checks).replace("    @InsecureTlsApi\n    class V", "    class V")), builds, list).stream().filter(p -> p.contains("CertificateCheck.kt:7: without")).toList());
        expect("a new name", 1, problems(with(good, "b/src/commonMain/kotlin/B.kt", "fun trustAllClient() = 1\n"), builds, list));
        expect("a new name, marked", 0, problems(with(good, "b/src/commonMain/kotlin/B.kt", "@InsecureTlsApi\nfun trustAllClient() = 1\n"), builds, list));
        expect("a header's name", 0, problems(with(good, "b/src/commonMain/kotlin/B.kt", "    val UpgradeInsecureRequests: FieldName = n\n"), builds, list));
        expect("a file that opts in", 2, problems(with(good, "b/src/commonMain/kotlin/B.kt", "@file:OptIn(InsecureTlsApi::class)\n"), builds, list));
        expect("a class that opts in", 2, problems(with(good, "b/src/commonMain/kotlin/B.kt", "@OptIn(InsecureTlsApi::class)\nclass B {\n"), builds, list));
        expect("a public function that takes the marker away", 2, problems(with(good, "b/src/commonMain/kotlin/B.kt", "@OptIn(InsecureTlsApi::class)\nfun open() = 1\n"), builds, list));
        expect("a build file that opts in", 1, problems(good, Map.of("a/build.gradle.kts", "optIn(\"com.ditchoom.transport.InsecureTlsApi\")"), list));
        expect("a line too many", 1, problems(good, builds, List.of(list.get(1), "b/src/commonMain/kotlin/B.kt|1|gone")));
        System.out.println("InsecureTlsCheck selftest: ok");
    }

    private static Map<String, String> with(Map<String, String> files, String path, String text) {
        Map<String, String> copy = new TreeMap<>(files);
        copy.put(path, text);
        return copy;
    }

    private static void expect(String what, int count, List<String> found) {
        if (found.size() == count) return;
        System.err.println("selftest: " + what + ": expected " + count + ", found " + found);
        System.exit(1);
    }
}
