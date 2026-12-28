import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The library's own work names its threads in one place, `ownWork` in `:io`.
 *
 *     java scripts/OwnWorkCheck.java <repository root>
 *     java scripts/OwnWorkCheck.java --selftest
 *
 * kotlinx.coroutines 1.11.0 can leave what is dispatched to `Dispatchers.Default` asleep on the JVM and Android (#4528), and a server or a
 * connection must not wait for that. So the production source sets that the JVM or Android compiles may not
 * - name `Dispatchers.Default`, or import it, or `Dispatchers`, under another name;
 * - make a `CoroutineScope(...)` of nothing but jobs, a name and an exception handler: what it launches runs on `Dispatchers.Default`;
 * - use `GlobalScope`, which is such a scope.
 * What may, stands in scripts/own-work-allowed.txt as `path count reason`: the number of places in that file, so one more is found too. An
 * entry whose count is not the file's any more fails, and so does a scan that finds no source.
 *
 * Source sets of the other platforms are not looked at: their `Dispatchers.Default` is another scheduler. Nor are the test kits, the
 * benchmarks and the tools.
 */
public class OwnWorkCheck {
    static final String ALLOW = "scripts/own-work-allowed.txt";
    static final Pattern NOT_THE_LIBRARY = Pattern.compile("benchmarks|testkit|testsuite|test-shared|test-harness|tools|ios-probe|build-logic|quic-trace-tools|js-check|js-slice"
        + "|quic-quiche-testfixture|quic-quiche-sim|api-ksp|http-ksp|build|.*-testkit");
    static final Pattern OTHER_PLATFORM = Pattern.compile("(apple|ios|macos|tvos|watchos|linux|js|wasm|web|browser|native|nonJvm|posixNative|quicheNative|quicheApple|qnetNative)\\w*");
    static final Set<String> SHARED = Set.of("seatShared", "loopShared");
    static final Pattern DEFAULT = Pattern.compile("\\bDispatchers\\s*\\.\\s*Default\\b|\\bimport\\s+kotlinx\\.coroutines\\.Dispatchers\\s*(?:\\.|as\\b)");
    static final Pattern GLOBAL = Pattern.compile("(?<!import kotlinx\\.coroutines\\.)\\bGlobalScope\\b");
    static final Pattern SCOPE = Pattern.compile("(?<![\\w.])CoroutineScope\\s*\\(");
    /** What a context is made of that says nothing of its threads. */
    static final Pattern NO_THREADS = Pattern.compile("SupervisorJob|Job|CoroutineName|CoroutineExceptionHandler|EmptyCoroutineContext|NonCancellable");

    record Found(int line, String what) {}

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: OwnWorkCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int seen = run(Path.of(args[0]), failures);
        System.out.println("OwnWorkCheck: " + seen + " production sources looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("OwnWorkCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int run(Path root, List<String> failures) throws IOException {
        Map<String, Integer> allow = new TreeMap<>();
        Path allowFile = root.resolve(ALLOW);
        if (Files.isRegularFile(allowFile)) {
            for (String line : Files.readAllLines(allowFile)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] parts = t.split("\\s+", 3);
                if (parts.length < 3 || !parts[1].matches("[1-9]\\d*")) failures.add(ALLOW + ": `" + t + "` is not `path count reason`");
                else allow.put(parts[0], Integer.parseInt(parts[1]));
            }
        }
        int seen = 0;
        for (Path file : sources(root)) {
            seen++;
            String rel = root.relativize(file).toString().replace('\\', '/');
            List<Found> found = look(code(Files.readString(file)));
            Integer may = allow.remove(rel);
            if (may != null && may == found.size()) continue;
            if (may != null && found.size() < may) {
                failures.add(ALLOW + ": " + rel + " has " + found.size() + " such places and not " + may + ": correct the line");
                continue;
            }
            for (Found f : found) {
                failures.add(rel + ":" + f.line + ": " + f.what + ": work of the library runs on `ownWork` (com.ditchoom.io)"
                    + (may == null ? "" : "; " + ALLOW + " allows " + may + " here, there are " + found.size()));
            }
        }
        for (String gone : allow.keySet()) failures.add(ALLOW + ": " + gone + " is no production source: drop the line");
        if (seen == 0) failures.add("no production source found; refusing to pass an empty scan");
        return seen;
    }

    static List<Path> sources(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> modules = new ArrayList<>();
        modules.add(root);
        try (Stream<Path> top = Files.list(root)) {
            top.filter(Files::isDirectory).filter(p -> !NOT_THE_LIBRARY.matcher(p.getFileName().toString()).matches()).sorted().forEach(modules::add);
        }
        for (Path module : modules) {
            Path src = module.resolve("src");
            if (!Files.isDirectory(src)) continue;
            List<Path> sets = new ArrayList<>();
            try (Stream<Path> s = Files.list(src)) {
                s.filter(Files::isDirectory).filter(p -> onTheJvm(p.getFileName().toString())).sorted().forEach(sets::add);
            }
            for (Path set : sets) {
                try (Stream<Path> walk = Files.walk(set)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    static boolean onTheJvm(String set) {
        return (set.endsWith("Main") || set.endsWith("Impl") || SHARED.contains(set)) && !OTHER_PLATFORM.matcher(set).matches();
    }

    static List<Found> look(String code) {
        List<Found> out = new ArrayList<>();
        for (Matcher m = DEFAULT.matcher(code); m.find();) out.add(new Found(lineOf(code, m.start()), "names Dispatchers.Default"));
        for (Matcher m = GLOBAL.matcher(code); m.find();) out.add(new Found(lineOf(code, m.start()), "uses GlobalScope"));
        for (Matcher m = SCOPE.matcher(code); m.find();) {
            if (code.substring(0, m.start()).matches("(?s).*\\b(fun|class|interface)\\s+")) continue;
            if (namesNoThreads(inside(code, m.end()))) out.add(new Found(lineOf(code, m.start()), "makes a CoroutineScope with no dispatcher"));
        }
        out.sort((a, b) -> Integer.compare(a.line, b.line));
        return out;
    }

    /** Whether the context [argument] is a sum of jobs, names and handlers alone. What is passed in under a name of its own is its giver's to say. */
    static boolean namesNoThreads(String argument) {
        for (String part : parts(argument)) {
            Matcher head = Pattern.compile("^\\s*([\\w.]+)").matcher(part);
            if (!head.find()) return false;
            String name = head.group(1).substring(head.group(1).lastIndexOf('.') + 1);
            if (!NO_THREADS.matcher(name).matches()) return false;
        }
        return true;
    }

    /** [argument] cut at each `+` outside brackets. */
    static List<String> parts(String argument) {
        List<String> out = new ArrayList<>();
        int depth = 0, from = 0;
        for (int i = 0; i < argument.length(); i++) {
            char c = argument.charAt(i);
            if ("([{".indexOf(c) >= 0) depth++;
            if (")]}".indexOf(c) >= 0) depth--;
            if (c == '+' && depth == 0) {
                out.add(argument.substring(from, i));
                from = i + 1;
            }
        }
        String last = argument.substring(from);
        if (!last.isBlank()) out.add(last.strip().endsWith(",") ? last.strip().substring(0, last.strip().length() - 1) : last);
        return out;
    }

    /** The text from [at], just past an opening bracket, to the one that closes it. */
    static String inside(String code, int at) {
        int depth = 1;
        for (int i = at; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') depth++;
            if (c == ')' && --depth == 0) return code.substring(at, i);
        }
        return code.substring(at);
    }

    static int lineOf(String code, int at) {
        int line = 1;
        for (int i = 0; i < at; i++) if (code.charAt(i) == '\n') line++;
        return line;
    }

    /** [text] with its comments and the insides of its strings blanked, line for line. */
    static String code(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0, n = text.length();
        while (i < n) {
            int end;
            if (text.startsWith("//", i)) {
                end = text.indexOf('\n', i);
                if (end < 0) end = n;
            } else if (text.startsWith("/*", i)) {
                int depth = 1;
                end = i + 2;
                while (end < n && depth > 0) {
                    if (text.startsWith("/*", end)) { depth++; end += 2; }
                    else if (text.startsWith("*/", end)) { depth--; end += 2; }
                    else end++;
                }
            } else if (text.startsWith("\"\"\"", i)) {
                int close = text.indexOf("\"\"\"", i + 3);
                end = close < 0 ? n : close + 3;
            } else if (text.charAt(i) == '"') {
                end = i + 1;
                while (end < n && text.charAt(end) != '"' && text.charAt(end) != '\n') end += text.charAt(end) == '\\' ? 2 : 1;
                end = Math.min(n, end + 1);
            } else if (text.charAt(i) == '\'' && i + 2 < n && (text.charAt(i + 1) == '\\' || text.charAt(i + 2) == '\'')) {
                end = text.indexOf('\'', i + 2);
                end = end < 0 ? n : end + 1;
            } else {
                out.append(text.charAt(i++));
                continue;
            }
            for (int k = i; k < end; k++) out.append(text.charAt(k) == '\n' ? '\n' : ' ');
            i = end;
        }
        return out.toString();
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path tmp = Files.createTempDirectory("own-work");
        String clean = "package a\n\n/** On [Dispatchers.Default]? No. */\n// GlobalScope\nval s = \"Dispatchers.Default\"\nval a = CoroutineScope(SupervisorJob() + ownWork)\n"
            + "val b = CoroutineScope(context + Job())\nfun CoroutineScope(x: Int) = x\nval d = Http2Options.Default\n";
        String kept = "tcp/src/commonMain/kotlin/Kept.kt";
        write(tmp, "tcp/src/commonMain/kotlin/A.kt", clean);
        write(tmp, kept, "val k = CoroutineScope(Dispatchers.Default)\n");
        write(tmp, ALLOW, "# why\n" + kept + " 1 it only watches\n");
        write(tmp, "tcp/src/appleMain/kotlin/P.kt", "val p = Dispatchers.Default\n");
        write(tmp, "tcp/src/commonTest/kotlin/T.kt", "val t = Dispatchers.Default\n");
        write(tmp, "tcp-testkit/src/commonMain/kotlin/K.kt", "val t = Dispatchers.Default\n");
        expect(tmp, "clean tree", 0, "");
        String[][] planted = {
            {"src/commonMain", "val x = Dispatchers.Default\n", "names Dispatchers.Default"},
            {"tcp/src/commonJvmMain", "fun f() = kotlinx.coroutines.Dispatchers\n    .Default\n", "names Dispatchers.Default"},
            {"tcp/src/seatShared", "import kotlinx.coroutines.Dispatchers as D\n", "names Dispatchers.Default"},
            {"quic-quiche/src/quicheMain", "val c = 'a'\nval x = CoroutineScope(SupervisorJob())\n", ":2: makes a CoroutineScope with no dispatcher"},
            {"tcp/src/androidMain", "val x = CoroutineScope(\n    Job() + CoroutineName(\"a+b\") + CoroutineExceptionHandler { _, _ -> },\n)\n", "makes a CoroutineScope with no dispatcher"},
            {"tcp/src/jvm21Main", "fun f() = GlobalScope.launch { }\n", "uses GlobalScope"},
        };
        for (String[] p : planted) {
            Path at = tmp.resolve(p[0] + "/kotlin/Planted.kt");
            write(tmp, p[0] + "/kotlin/Planted.kt", p[1]);
            expect(tmp, "planted in " + p[0], 1, p[2]);
            Files.delete(at);
        }
        write(tmp, kept, "val k = CoroutineScope(Dispatchers.Default)\nval l = Dispatchers.Default\n");
        expect(tmp, "one more in an allowed file", 2, "allows 1 here, there are 2");
        write(tmp, kept, "val k = 1\n");
        expect(tmp, "a stale count", 1, "has 0 such places and not 1");
        Files.delete(tmp.resolve(kept));
        expect(tmp, "an entry for no file", 1, "is no production source");
        write(tmp, ALLOW, kept + " 1\n");
        expect(tmp, "an entry without a reason", 1, "is not `path count reason`");
        expect(Files.createTempDirectory("own-work-empty"), "no sources", 1, "refusing to pass an empty scan");
        System.out.println("OwnWorkCheck selftest: every rule catches its planted violation, clean tree passes");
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
