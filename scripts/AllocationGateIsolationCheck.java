import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * No test that asserts allocation runs under an instrumented task.
 *
 *     java scripts/AllocationGateIsolationCheck.java <repository root>
 *     java scripts/AllocationGateIsolationCheck.java --selftest
 *
 * A gate reads a thread's allocated bytes (`getThreadAllocatedBytes`, `currentThreadAllocatedBytes`, `totalThreadAllocatedBytes`
 * on com.sun.management.ThreadMXBean). Anything that allocates on that thread moves the reading: CI's JFR recording
 * (`-PjfrEvidence`; jdk.SocketRead's throttler allocates on the reading thread, +112 B a round in CI 49319127710), a
 * profiler, the coroutine probes. So a gate runs only in its allocation task, which the instrumented tasks are not.
 *
 * The build (root build.gradle.kts) keeps every class named *AllocationTest / *AllocationTests, and every pattern listed in
 * gradle/allocation-gate-classes.txt, out of jvmTest and runs them in jvmAllocationTest (or :quic-quiche's coreAllocationTest,
 * :http3's http3AllocationTest). This check fails when:
 *   1. a test class reads the counters, directly or through a helper or base class of its module, and is neither named
 *      *AllocationTest(s) nor listed in the registry (so jvmTest, hence JFR, would run it);
 *   2. a registry entry names no class;
 *   3. the build no longer wires the isolation: the registry is not read, jvmTest does not exclude the patterns, the allocation
 *      task is not left out of the JFR block, or the JFR block stopped excluding tasks named *Allocation*.
 * Finding no gate at all is a failure: a scan that matched nothing must not look like a clean one.
 *
 * Source sets that cannot run on the JVM (Android instrumented, Kotlin/Native, JS) are not scanned: JFR is a JVM tool.
 */
public class AllocationGateIsolationCheck {
    /**
     * What reaches the counters: the counters themselves, and the helpers of OTHER modules that end at them (a name here is a promise
     * that using it reads a thread's allocated bytes): `AllocationWindows` (test-shared, compiled into every module's jvmTest) and
     * io's `threadAllocatedBytes()`. A helper inside the same module is found by step 2 below, which follows its declarations.
     */
    static final Pattern COUNTER = Pattern.compile(
        "\\b(?:get|current|total)?[Tt]hreadAllocatedBytes\\b|com\\.sun\\.management\\.ThreadMXBean|\\bAllocationWindows\\b");
    static final Pattern TEST_ANNOTATION = Pattern.compile("(?m)^\\s*@(?:Test|JupiterTest|ParameterizedTest|RepeatedTest|org\\.junit\\.[\\w.]*Test)\\b");
    static final Pattern PACKAGE = Pattern.compile("(?m)^package\\s+([\\w.]+)");
    /** A top-level class at column 0; private ones are helpers of their file. */
    static final Pattern TOP_CLASS = Pattern.compile("(?m)^((?:(?:internal|public|abstract|open|final|sealed|data)\\s+)*)class\\s+(\\w+)([^{\\n]*)");
    static final Pattern TOP_NAME = Pattern.compile(
        "(?m)^(?:(?:internal|public|abstract|open|final|data|enum|expect|actual|suspend|inline|value|tailrec|operator|infix)\\s+)*"
            + "(?:class|object|interface|fun)\\s+(?:<[^>]*>\\s*)?(?:[\\w.<>?, ]+\\.)?(\\w+)");
    static final Pattern DECLARATION = Pattern.compile(
        "(?m)^(?: {0,4}|\\t)((?:(?:private|internal|public|protected|override|open|abstract|suspend|inline|actual|expect|operator|const|lateinit)\\s+)*)"
            + "(?:fun|val|var)\\s+(?:<[^>]*>\\s*)?(?:[\\w.<>?, ]+\\.)?(\\w+)");
    static final Pattern SKIPPED_SET = Pattern.compile("(?i)android|native|apple|ios|macos|linux|mingw|\\bjs|wasm|instrumented");
    static final Set<String> SKIPPED_DIRS = Set.of("build", ".git", ".gradle", ".kotlin", "node_modules", ".claude", ".ci");

    record Source(Path path, String module, String set, String pkg, String text) {
        String rel(Path root) { return root.relativize(path).toString().replace('\\', '/'); }
    }

    record TestClass(Source source, String name, String fqcn, String header, String body) {
        boolean hasTests() { return TEST_ANNOTATION.matcher(body).find(); }
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            System.exit(selftest());
        }
        if (args.length != 1) {
            System.err.println("usage: AllocationGateIsolationCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> findings = check(Path.of(args[0]));
        findings.forEach(System.err::println);
        if (!findings.isEmpty()) {
            System.err.println("AllocationGateIsolationCheck: " + findings.size() + " violation(s)");
            System.exit(1);
        }
        System.out.println("AllocationGateIsolationCheck: every allocation gate is outside the instrumented tasks");
    }

    static List<String> check(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        List<Source> sources = scan(root);
        List<String> registry = registry(root, out);
        Map<String, TestClass> classes = new HashMap<>();
        List<TestClass> all = new ArrayList<>();
        for (Source s : sources) {
            for (TestClass c : classesOf(s)) {
                all.add(c);
                classes.put(c.fqcn(), c);
            }
        }

        // Step 1: files that read the counters. A file with tests answers for its classes; one without is a provider.
        Set<TestClass> gates = new HashSet<>();
        Map<String, Set<String>> providerNames = new HashMap<>(); // module -> top-level names a counter-reading helper declares
        int direct = 0;
        for (Source s : sources) {
            if (!COUNTER.matcher(s.text()).find()) continue;
            direct++;
            if (!TEST_ANNOTATION.matcher(s.text()).find()) {
                providerNames.computeIfAbsent(s.module(), k -> new HashSet<>()).addAll(readers(s.text()));
            } else {
                for (TestClass c : classesOf(s)) if (c.hasTests()) gates.add(c);
            }
        }
        // Step 2: a test class of the same module that names a provider's declaration reads the counters through it.
        Set<String> gateBases = new HashSet<>();
        for (TestClass c : all) {
            Set<String> names = providerNames.getOrDefault(c.source().module(), Set.of());
            if (!c.hasTests() || gates.contains(c)) continue;
            for (String key : names) {
                String owner = key.substring(0, key.indexOf('#'));
                String name = key.substring(key.indexOf('#') + 1);
                boolean ownerNamed = owner.isEmpty() || Pattern.compile("\\b" + Pattern.quote(owner) + "\\b").matcher(c.body()).find();
                if (ownerNamed && Pattern.compile("\\b" + Pattern.quote(name) + "\\s*\\(").matcher(c.body()).find()) {
                    gates.add(c);
                    break;
                }
            }
        }
        // Step 3: a concrete class that extends a gate-bearing base class (the loop contract) inherits its gates.
        for (TestClass c : gates) if (c.header().contains("abstract")) gateBases.add(c.name());
        boolean grew = true;
        while (grew) {
            grew = false;
            for (TestClass c : all) {
                if (gates.contains(c)) continue;
                for (String base : gateBases) {
                    if (Pattern.compile(":\\s*(?:[\\w.]+\\s*,\\s*)*" + Pattern.quote(base) + "\\s*\\(").matcher(c.header()).find()) {
                        gates.add(c);
                        if (c.header().contains("abstract")) gateBases.add(c.name());
                        grew = true;
                        break;
                    }
                }
            }
        }
        if (gates.isEmpty()) {
            out.add("AllocationGateIsolationCheck: found no test class that reads the allocation counters; refusing to pass an empty scan");
        }
        for (TestClass c : gates) {
            if (c.header().contains("abstract")) continue; // the concrete subclasses answer
            if (!isRegisteredGate(c, registry)) {
                out.add(c.source().rel(root) + ": " + c.fqcn() + " reads the allocation counters but is neither named *AllocationTest(s) nor listed in "
                    + "gradle/allocation-gate-classes.txt, so jvmTest runs it under CI's JFR recording");
            }
        }
        for (String entry : registry) {
            if (entry.contains("*")) continue;
            if (!classes.containsKey(entry)) out.add("gradle/allocation-gate-classes.txt: " + entry + " is no test class");
        }
        wiring(root, out);
        return out;
    }

    /** The non-private functions (top level or a class's own) whose lines read the counters: what a consumer calls to read them too. */
    static Set<String> readers(String text) {
        Matcher decl = DECLARATION.matcher(text);
        List<int[]> at = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<Boolean> hidden = new ArrayList<>();
        List<Boolean> funs = new ArrayList<>();
        while (decl.find()) {
            at.add(new int[] {decl.start()});
            names.add(decl.group(2));
            hidden.add(decl.group(1).contains("private"));
            funs.add(decl.group(0).contains("fun "));
        }
        Set<String> out = new TreeSet<>();
        for (int i = 0; i < at.size(); i++) {
            if (hidden.get(i) || !funs.get(i)) continue;
            int next = i + 1 < at.size() ? at.get(i + 1)[0] : text.length();
            int end = Math.min(next, bodyEnd(text, at.get(i)[0]));
            if (COUNTER.matcher(text.substring(at.get(i)[0], end)).find()) out.add(enclosing(text, at.get(i)[0]) + "#" + names.get(i));
        }
        return out;
    }

    static final Pattern TOP_DECLARATION = Pattern.compile("(?m)^(?:(?:internal|public|abstract|open|final|sealed|data|enum|value|inline|private)\\s+)*(?:class|object|interface)\\s+(\\w+)");

    /** The top-level class or object a member declared at [at] belongs to; empty for a top-level function. */
    static String enclosing(String text, int at) {
        String found = "";
        Matcher m = TOP_DECLARATION.matcher(text);
        while (m.find() && m.start() < at) found = m.group(1);
        // A column-0 function after the class is not its member.
        int line = text.lastIndexOf('\n', at) + 1;
        return at == line && !text.startsWith(" ", at) ? "" : found;
    }

    /** Where a function declared at [from] ends: its closing brace, or (expression body) the end of the text. */
    static int bodyEnd(String text, int from) {
        int paren = text.indexOf('(', from);
        if (paren < 0) return text.length();
        int depth = 0, i = paren;
        for (; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            if (c == ')' && --depth == 0) break;
        }
        for (i++; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '=') return text.length();
            if (c == '{') break;
        }
        depth = 0;
        for (; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return i + 1;
        }
        return text.length();
    }

    static boolean isRegisteredGate(TestClass c, List<String> registry) {
        if (c.name().endsWith("AllocationTest") || c.name().endsWith("AllocationTests")) return true;
        for (String pattern : registry) if (glob(pattern).matcher(c.fqcn()).matches()) return true;
        return false;
    }

    static Pattern glob(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (String piece : pattern.split("\\*", -1)) {
            if (regex.length() > 0) regex.append(".*");
            regex.append(Pattern.quote(piece));
        }
        return Pattern.compile(regex.toString());
    }

    static List<String> registry(Path root, List<String> out) throws IOException {
        Path file = root.resolve("gradle/allocation-gate-classes.txt");
        if (!Files.isRegularFile(file)) {
            out.add("gradle/allocation-gate-classes.txt is missing");
            return List.of();
        }
        List<String> entries = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            int hash = line.indexOf('#');
            String entry = (hash >= 0 ? line.substring(0, hash) : line).trim();
            if (!entry.isEmpty()) entries.add(entry);
        }
        return entries;
    }

    static void wiring(Path root, List<String> out) throws IOException {
        Path build = root.resolve("build.gradle.kts");
        if (!Files.isRegularFile(build)) {
            out.add("build.gradle.kts is missing");
            return;
        }
        String text = Files.readString(build);
        String[][] needed = {
            {"gradle/allocation-gate-classes.txt", "the root build does not read gradle/allocation-gate-classes.txt"},
            {"jvmTestTask.filter {\n            allocationGatePatterns.forEach(::excludeTestsMatching)",
                "jvmTest does not exclude the allocation gate patterns"},
            {"register<Test>(\"jvmAllocationTest\")", "no jvmAllocationTest task runs the gates"},
            {"name.contains(\"Allocation\")", "the -PjfrEvidence block no longer leaves out tasks named *Allocation*"},
            {"\"jvmAllocationTest\")", "jvmAllocationTest is not among the probe-free tasks"},
        };
        for (String[] n : needed) if (!text.contains(n[0])) out.add("build.gradle.kts: " + n[1]);
        Matcher jfr = Pattern.compile("(?s)if \\((?:oom|jfr)Evidence\\) \\{.*?StartFlightRecording").matcher(text);
        if (jfr.find() && !jfr.group().contains("name.contains(\"Allocation\")")) {
            out.add("build.gradle.kts: the -PjfrEvidence block starts JFR on tasks named *Allocation*");
        }
    }

    static List<Source> scan(Path root) throws IOException {
        List<Source> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".kt") && !name.endsWith(".java")) continue;
                Path rel = root.relativize(p);
                boolean skipped = false;
                for (Path part : rel) if (SKIPPED_DIRS.contains(part.toString())) skipped = true;
                if (skipped) continue;
                String r = rel.toString().replace('\\', '/');
                int src = r.indexOf("/src/");
                if (src < 0) continue;
                String module = r.substring(0, src);
                String rest = r.substring(src + 5);
                String set = rest.substring(0, Math.max(0, rest.indexOf('/')));
                boolean testSet = set.endsWith("Test") || set.endsWith("Tests") || set.contains("Test");
                boolean kit = module.endsWith("-testkit") && (set.equals("commonMain") || set.equals("jvmMain") || set.equals("commonJvmMain"));
                if (!testSet && !kit) continue;
                if (SKIPPED_SET.matcher(set).find()) continue;
                String text = Files.readString(p);
                Matcher pkg = PACKAGE.matcher(text);
                out.add(new Source(p, module, set, pkg.find() ? pkg.group(1) : "", text));
            }
        }
        return out;
    }

    static List<TestClass> classesOf(Source s) {
        List<TestClass> out = new ArrayList<>();
        Matcher m = TOP_CLASS.matcher(s.text());
        List<int[]> spans = new ArrayList<>();
        List<String[]> heads = new ArrayList<>();
        while (m.find()) {
            if (m.group(1).contains("private")) continue;
            spans.add(new int[] {m.start()});
            heads.add(new String[] {m.group(2), m.group(1) + m.group(3)});
        }
        // Every column-0 declaration ends the class before it, so a private helper's body is not charged to its neighbour.
        Matcher any = Pattern.compile("(?m)^(?:(?:private|internal|public|abstract|open|final|sealed|data|enum|value|inline)\\s+)*(?:class|object|interface|fun|val|var|typealias)\\b").matcher(s.text());
        List<Integer> starts = new ArrayList<>();
        while (any.find()) starts.add(any.start());
        for (int i = 0; i < spans.size(); i++) {
            int begin = spans.get(i)[0];
            int end = s.text().length();
            for (int st : starts) if (st > begin) { end = st; break; }
            String name = heads.get(i)[0];
            out.add(new TestClass(s, name, s.pkg().isEmpty() ? name : s.pkg() + "." + name, heads.get(i)[1], s.text().substring(begin, end)));
        }
        return out;
    }

    // ---- selftest ---------------------------------------------------------------------------------------------------

    static int failures = 0;

    static void write(Path root, String rel, String text) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    static final String WIRED =
        "val jfrEvidence = true\nif (jfrEvidence) {\n  tasks.configureEach {\n    if (name in x || name.contains(\"Allocation\")) return@configureEach\n"
            + "    StartFlightRecording\n  }\n}\n"
            + "file(\"gradle/allocation-gate-classes.txt\")\nregister<Test>(\"jvmAllocationTest\")\n"
            + "        jvmTestTask.filter {\n            allocationGatePatterns.forEach(::excludeTestsMatching)\n        }\n"
            + "val probeFreeTasks = setOf(\"a\", \"jvmAllocationTest\")\n";

    static final String GATE_READER =
        "package p\nclass %s {\n    private val t = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean\n"
            + "    @Test\n    fun g() { t.getThreadAllocatedBytes(1) }\n}\n";

    static Path tree(String registry, String wiring, String... fileAndText) throws IOException {
        Path root = Files.createTempDirectory("allocgate");
        write(root, "build.gradle.kts", wiring);
        write(root, "gradle/allocation-gate-classes.txt", registry);
        for (int i = 0; i < fileAndText.length; i += 2) write(root, fileAndText[i], fileAndText[i + 1]);
        return root;
    }

    static void expect(String label, boolean fires, Path root, String mention) throws IOException {
        List<String> found = check(root);
        boolean hit = mention == null ? !found.isEmpty() : found.stream().anyMatch(f -> f.contains(mention));
        if (fires && !hit) {
            failures++;
            System.err.println("SELFTEST: missed " + label + " " + found);
        } else if (!fires && !found.isEmpty()) {
            failures++;
            System.err.println("SELFTEST: flagged the clean case " + label + " " + found);
        }
    }

    static int selftest() {
        try {
            String reader = GATE_READER;
            // planted
            expect("an unregistered test that reads the counters", true,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/FooTest.kt", reader.formatted("FooTest")), "p.FooTest");
            expect("an unregistered test that reads the counters through AllocationWindows", true,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/WinTest.kt",
                    "package p\nimport com.ditchoom.testshared.AllocationWindows\nclass WinTest {\n    @Test\n    fun g() { AllocationWindows.bytesOf { } }\n}\n"),
                "p.WinTest");
            expect("a registry entry that names no class", true,
                tree("p.Ghost\n", WIRED, "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest")), "p.Ghost is no test class");
            expect("a test that reads the counters through a helper of its module", true,
                tree("", WIRED,
                    "m/src/jvmTest/kotlin/p/Kit.kt", "package p\nobject Kit {\n    val t = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean\n    fun used() = t.getThreadAllocatedBytes(1)\n}\n",
                    "m/src/jvmTest/kotlin/p/BarTest.kt", "package p\nclass BarTest {\n    @Test\n    fun g() { Kit.used() }\n}\n"),
                "p.BarTest");
            String base = "package q\nabstract class Contract {\n    @Test\n    fun g() { measured() }\n}\n";
            String kit = "package q\ninternal fun measured() = java.lang.management.ManagementFactory.getThreadMXBean().let { (it as com.sun.management.ThreadMXBean).getThreadAllocatedBytes(1) }\n";
            expect("a concrete suite that inherits a gate-bearing base", true,
                tree("", WIRED, "k-testkit/src/commonMain/kotlin/q/Contract.kt", base, "k-testkit/src/jvmMain/kotlin/q/Kit.kt", kit,
                    "m/src/jvmTest/kotlin/q/SuiteTests.kt", "package q\nclass SuiteTests : Contract() {\n}\n"),
                "q.SuiteTests");
            expect("a build that no longer excludes the gates from jvmTest", true,
                tree("", WIRED.replace("allocationGatePatterns.forEach(::excludeTestsMatching)", ""),
                    "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest")),
                "jvmTest does not exclude");
            expect("a JFR block that starts recording on every task", true,
                tree("", WIRED.replace("name.contains(\"Allocation\")", "false"),
                    "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest")),
                "*Allocation*");
            expect("a scan that found no gate", true, tree("", WIRED, "m/src/jvmTest/kotlin/p/Plain.kt", "package p\nclass PlainTest {\n    @Test\n    fun g() {}\n}\n"), "empty scan");
            // clean
            expect("a class named *AllocationTest", false,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest")), null);
            expect("a class named *AllocationTests", false,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/FooAllocationTests.kt", reader.formatted("FooAllocationTests")), null);
            expect("a class named *AllocationTest that reads through AllocationWindows", false,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/WinAllocationTest.kt",
                    "package p\nimport com.ditchoom.testshared.AllocationWindows\nclass WinAllocationTest {\n    @Test\n    fun g() { AllocationWindows.bytesOf { } }\n}\n"), null);
            expect("a registered class", false,
                tree("# why\np.FooTest  # comment\n", WIRED, "m/src/jvmTest/kotlin/p/FooTest.kt", reader.formatted("FooTest")), null);
            expect("a registered pattern", false,
                tree("p.*Suite\n", WIRED, "m/src/jvmTest/kotlin/p/FooSuite.kt", reader.formatted("FooSuite")), null);
            expect("a gate in an Android instrumented source set", false,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest"),
                    "m/src/androidInstrumentedTest/kotlin/p/DeviceTest.kt", reader.formatted("DeviceTest")), null);
            expect("a helper without tests", false,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest"),
                    "m/src/jvmTest/kotlin/p/Probe.kt", "package p\nclass Probe {\n    val t = com.sun.management.ThreadMXBean::class\n}\n"), null);
            expect("a registered concrete suite of a gate-bearing base", false,
                tree("q.SuiteTests\n", WIRED, "k-testkit/src/commonMain/kotlin/q/Contract.kt", base, "k-testkit/src/jvmMain/kotlin/q/Kit.kt", kit,
                    "m/src/jvmTest/kotlin/q/SuiteTests.kt", "package q\nclass SuiteTests : Contract() {\n}\n"), null);
            expect("a test of another module that shares a helper's name", false,
                tree("", WIRED, "m/src/jvmTest/kotlin/p/FooAllocationTest.kt", reader.formatted("FooAllocationTest"),
                    "m/src/jvmTest/kotlin/p/Kit.kt", "package p\nobject Kit {\n    val t = com.sun.management.ThreadMXBean::class\n}\n",
                    "n/src/jvmTest/kotlin/p/OtherTest.kt", "package p\nclass OtherTest {\n    @Test\n    fun g() { Kit.toString() }\n}\n"), null);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        if (failures == 0) System.out.println("AllocationGateIsolationCheck selftest: planted 8/8, clean 9/9");
        return failures == 0 ? 0 : 1;
    }
}
