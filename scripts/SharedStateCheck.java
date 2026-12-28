import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * State that several threads see has a Lincheck model, or a reason why not. Every class of a published module that holds an atomic, a lock, a
 * concurrent collection or a `@Volatile` field has a line in scripts/shared-state.txt:
 *
 *   <module>/<File.kt>:<Class> modelled <Test.kt>                 a Lincheck test whose code names the class, from its package or an import
 *   <module>/<File.kt>:<Class> modelled <Test.kt> via <File.kt>   one that names a class of that file, which in turn names this one
 *   <module>/<File.kt>:<Class> reason <words>                     why no order of threads can go wrong there, or what else shows it
 *   <module>/<File.kt>:<Class> owed                               nobody has written the model yet, nor found a reason
 *
 * A new class without a line fails, and so does a line whose class, state or test is gone. The first line of the file says how many are owed: that
 * number has to be right, and a change that raises it shows in the review. That a test names a class does not say that it tries every order of
 * it: this is a list to read, and no proof. `<File.kt>` stands for the class where a file holds the state itself.
 *
 *   java scripts/SharedStateCheck.java [root]    java scripts/SharedStateCheck.java --missing [root]    java scripts/SharedStateCheck.java --selftest
 */
public class SharedStateCheck {
    /** Test support, and programs that are no library. */
    static final Pattern NOT_PUBLISHED = Pattern.compile("(?:.*-)?testkit|testsuite|test-harness|test-shared|benchmarks|ios-probe|build-logic|buildSrc|tools|device-probe|docs|js-check|js-slice|quic-quiche-(?:sim|diag|testfixture)");
    static final Pattern MARK =
        Pattern.compile("(?<cell>\\b(?:Atomic(?:Int|Long|Boolean|Reference|Array|IntArray|LongArray|Integer|IntegerArray|ReferenceArray|(?:Int|Long|Integer|Reference)FieldUpdater)|(?:Mutex|ReentrantLock|Semaphore)(?=\\()|Concurrent(?:HashMap|Linked\\w+)|CopyOnWrite\\w+)\\b)"
            + "|(?<volatile>@(?:kotlin\\.(?:concurrent|jvm)\\.)?Volatile\\b)|(?<monitor>\\bsynchronized\\s*\\(|@Synchronized\\b)"
            + "|(?<declares>(?<![.:\\w])(?:class|interface|object|fun|init|constructor|get|set|val|var)\\b)");
    static final Pattern NAME = Pattern.compile("\\G\\w+\\s+(\\w+)");
    static final Pattern LINCHECK = Pattern.compile("(?m)^import org\\.jetbrains\\.(?:kotlinx\\.)?lincheck");

    /** Every class that holds shared state, as `module/File.kt:Class`, and a word for what it holds. */
    final Map<String, Set<String>> holders = new TreeMap<>();
    /** The Lincheck tests by file name. */
    final Map<String, List<String>> tests = new TreeMap<>();
    /** Every source by file name, without comments. */
    final Map<String, List<String>> sources = new TreeMap<>();
    int files = 0;

    static final Pattern NO_CODE = Pattern.compile("(?s)\"\"\".*?\"\"\"|\"(?:[^\"\\\\\n]++|\\\\.)*+\"|'(?:\\\\.[0-9a-fA-F]*|[^'\\\\\n])'|/\\*.*?\\*/|//[^\n]*");

    /** [text] without its comments, strings and characters. */
    static String code(String text) {
        return NO_CODE.matcher(text).replaceAll(" ");
    }

    void readTest(String file, String text) {
        sources.computeIfAbsent(file, k -> new ArrayList<>()).add(code(text));
        if (LINCHECK.matcher(text).find()) tests.computeIfAbsent(file, k -> new ArrayList<>()).add(code(text));
    }

    static final Pattern PACKAGE = Pattern.compile("(?m)^package ([\\w.]+)");
    static final Pattern DECLARED = Pattern.compile("(?:class|object|interface)\\s+(\\w+)");

    static String packageOf(String code) {
        Matcher m = PACKAGE.matcher(code);
        return m.find() ? m.group(1) : "";
    }

    /** Whether [code] uses [type], declared in the file [from], by a name it can see. */
    boolean uses(String code, String type, String from) {
        String body = code.replaceAll("(?m)^(?:import|package) .*$", "");
        if (!Pattern.compile("\\b" + type + "\\b").matcher(body).find()) return false;
        for (String source : sources.getOrDefault(from, List.of())) {
            String home = packageOf(source);
            if (home.equals(packageOf(code)) || Pattern.compile("(?m)^import " + Pattern.quote(home) + "\\.").matcher(code).find()) return true;
        }
        return false;
    }

    /** What is wrong with `<Test.kt>` or `<Test.kt> via <File.kt>` as the model of [type] in [file]; empty when nothing is. */
    String modelled(String type, String file, String rest) {
        String[] word = rest.split("\\s+");
        if (word.length != 1 && !(word.length == 3 && word[1].equals("via"))) return "write `modelled <Test.kt>` or `modelled <Test.kt> via <File.kt>`";
        var codes = tests.get(word[0]);
        if (codes == null) return word[0] + " is no Lincheck test";
        if (word.length == 1) return type.isEmpty() || codes.stream().anyMatch(c -> uses(c, type, file)) ? "" : word[0] + " does not name " + type;
        var between = sources.getOrDefault(word[2], List.of());
        for (String step : between) {
            if (!type.isEmpty() && !uses(step, type, file)) continue;
            Matcher declared = DECLARED.matcher(step);
            while (declared.find()) {
                String helper = declared.group(1);
                if (codes.stream().anyMatch(c -> uses(c, helper, word[2]))) return "";
            }
        }
        return word[0] + " does not reach " + type + " through " + word[2];
    }

    enum Kind { TYPE, CODE, VALUE, OTHER }

    /** One brace or parenthesis that is open; [says] is what was declared last in it, whose body the next brace opens. */
    static final class Open {
        final Kind kind;
        final String name;
        Kind says = Kind.OTHER;
        String saysName = "";

        Open(Kind kind, String name) { this.kind = kind; this.name = name; }
    }

    void read(String module, String file, String text) {
        files++;
        sources.computeIfAbsent(file, k -> new ArrayList<>()).add(code(text));
        String code = code(text).replaceAll("(?m)^(?:import|package) .*$", "");
        var open = new ArrayDeque<Open>();
        open.push(new Open(Kind.TYPE, file));
        Matcher mark = MARK.matcher(code);
        boolean more = mark.find();
        for (int i = 0; i < code.length(); i++) {
            Open top = open.peek();
            if (more && mark.start() == i) {
                if (mark.group("declares") != null) {
                    String word = mark.group("declares");
                    boolean type = word.equals("class") || word.equals("interface") || word.equals("object");
                    // A header's `val` belongs to the class whose header it is, and so does its constructor.
                    if (word.equals("constructor") && top.says == Kind.TYPE) { more = mark.find(); i--; continue; }
                    if (top.kind != Kind.OTHER || top.name.isEmpty()) {
                        Matcher name = NAME.matcher(code);
                        top.says = type ? Kind.TYPE : word.equals("val") || word.equals("var") ? Kind.VALUE : Kind.CODE;
                        top.saysName = type && name.find(i) && !name.group(1).equals("companion") ? name.group(1) : "";
                    }
                } else {
                    String what = mark.group("cell") != null ? "cell" : mark.group("volatile") != null ? "volatile" : "monitor";
                    holder(open, what.equals("monitor")).ifPresent(owner -> holders.computeIfAbsent(module + "/" + file + ":" + owner, k -> new TreeSet<>()).add(what));
                }
                more = mark.find();
            }
            char c = code.charAt(i);
            if (c == '(') {
                open.push(new Open(Kind.OTHER, "("));
            } else if (c == '{') {
                open.push(top.name.equals("(") || top.says == Kind.VALUE || top.says == Kind.OTHER ? new Open(Kind.OTHER, "") : new Open(top.says, top.saysName));
                if (top.says != Kind.VALUE) top.says = Kind.OTHER;
            } else if ((c == ')' || c == '}') && open.size() > 1) {
                open.pop();
            }
        }
    }

    /** The class whose field stands here: none for a local value of a function, whose [monitor] is its class's all the same. */
    static java.util.Optional<String> holder(ArrayDeque<Open> open, boolean monitor) {
        boolean first = true;
        for (Open at : open) {
            if (!monitor && (at.kind == Kind.CODE || at.says == Kind.CODE)) return java.util.Optional.empty();
            // In the header of a class, whose body is not open yet.
            if (at.says == Kind.TYPE && !at.saysName.isEmpty() && !first) return java.util.Optional.of(at.saysName);
            if (at.kind == Kind.TYPE && !at.name.isEmpty()) return java.util.Optional.of(at.name);
            first = false;
        }
        return java.util.Optional.empty();
    }

    List<String> problems(List<String> lines) {
        var problems = new ArrayList<String>();
        var seen = new TreeSet<String>();
        int owed = 0, says = -1;
        for (String raw : lines) {
            Matcher count = Pattern.compile("# owed: (\\d+)").matcher(raw);
            if (count.matches()) says = Integer.parseInt(count.group(1));
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] part = line.split("\\s+", 3);
            String name = part[0], kind = part.length > 1 ? part[1] : "", rest = part.length > 2 ? part[2] : "";
            if (!seen.add(name)) problems.add(name + ": two lines");
            if (!holders.containsKey(name)) { problems.add(name + ": holds no shared state any more, or is gone; take its line out"); continue; }
            switch (kind) {
                case "modelled" -> {
                    String type = name.substring(name.indexOf(':') + 1), file = name.substring(name.indexOf('/') + 1, name.indexOf(':'));
                    String wrong = modelled(type.endsWith(".kt") ? "" : type, file, rest);
                    if (!wrong.isEmpty()) problems.add(name + ": " + wrong);
                }
                case "reason" -> { if (rest.split("\\s+").length < 3) problems.add(name + ": a reason in words is missing"); }
                case "owed" -> owed++;
                default -> problems.add(name + ": says neither modelled, reason nor owed");
            }
        }
        for (String name : holders.keySet())
            if (!seen.contains(name)) problems.add(name + ": holds state that several threads see (" + String.join(", ", holders.get(name)) + ") and has no line in scripts/shared-state.txt. Write its Lincheck model, or the reason why it needs none");
        if (says != owed) problems.add("scripts/shared-state.txt begins with `# owed: " + says + "`, and " + owed + " are owed");
        return problems;
    }

    static void expect(boolean that, String what) {
        if (!that) throw new AssertionError("selftest: " + what);
    }

    static void selftest() {
        var c = new SharedStateCheck();
        c.read("m", "A.kt", """
            class A(private val given: AtomicInt = AtomicInt(0)) {
                private val x = AtomicReference<State>(State.No)
                class Inner { @Volatile var y = 0 }
                fun local() { val z = AtomicInt(0) }
                /** val doc = AtomicInt(0) */
                fun f() = synchronized(x) { 1 }
                class Headed internal constructor(val a: () -> Int = { 1 }) : Base({ 2 }, "//(", '(') { private val h = AtomicInt(0) }
                private object Once { val m = kotlinx.coroutines.sync.Mutex() }
            }
            class None { val s = "val x = AtomicInt(0)"; fun g() { val w = AtomicInt(0) } }
            private val top = AtomicInt(0)
            class Locked { @Synchronized fun g() = 1 }
            """);
        expect(c.holders.keySet().equals(Set.of("m/A.kt:A", "m/A.kt:Inner", "m/A.kt:Headed", "m/A.kt:Once", "m/A.kt:A.kt", "m/A.kt:Locked")), "found " + c.holders);
        c.readTest("ALincheckTest.kt", "import org.jetbrains.lincheck.datastructures.Operation\nclass ALincheckTest { val a = A() } // Inner");
        c.readTest("PlainTest.kt", "class PlainTest { val a = Inner() }");
        c.read("m", "B.kt", "package far\nclass B { fun f() = A() }");
        c.readTest("FarLincheckTest.kt", "package far\nimport org.jetbrains.lincheck.datastructures.Operation\nclass FarLincheckTest { val a = A(); val b = B() }");
        var good = List.of("# owed: 1", "m/A.kt:A modelled ALincheckTest.kt", "m/A.kt:Inner owed", "m/A.kt:Once reason one thread makes it", "m/A.kt:Headed reason one thread makes it", "m/A.kt:A.kt modelled ALincheckTest.kt", "m/A.kt:Locked reason a lock is held throughout");
        expect(c.problems(good).isEmpty(), "good lines: " + c.problems(good));
        for (var bad : Map.of(
            "m/A.kt:Inner modelled ALincheckTest.kt", "does not name",
            "m/A.kt:Inner modelled PlainTest.kt", "no Lincheck test",
            "m/A.kt:Inner modelled FarLincheckTest.kt via B.kt", "does not reach",
            "m/A.kt:Inner modelled ALincheckTest.kt or so", "write `modelled",
            "m/A.kt:Inner reason because", "in words",
            "m/A.kt:Gone owed", "or is gone",
            "m/A.kt:Inner", "neither").entrySet()) {
            var lines = new ArrayList<>(good);
            lines.set(2, bad.getKey());
            expect(c.problems(lines).stream().anyMatch(p -> p.contains(bad.getValue())), bad + " is not told: " + c.problems(lines));
        }
        var near = new SharedStateCheck();
        near.read("m", "A.kt", "package near\nclass A { val x = AtomicInt(0) }");
        near.read("m", "B.kt", "package far\nimport near.A\nclass B { fun f() = A() }");
        near.readTest("FarLincheckTest.kt", "package far\nimport org.jetbrains.lincheck.datastructures.Operation\nclass FarLincheckTest { val a = A(); val b = B() }");
        expect(near.problems(List.of("# owed: 0", "m/A.kt:A modelled FarLincheckTest.kt")).stream().anyMatch(p -> p.contains("does not name")), "another A");
        expect(near.problems(List.of("# owed: 0", "m/A.kt:A modelled FarLincheckTest.kt via B.kt")).isEmpty(), "through B");
        expect(c.problems(good.subList(0, 5)).stream().filter(p -> p.contains("has no line")).count() == 2, "a missing line");
        var more = new ArrayList<>(good);
        more.set(3, "m/A.kt:Once owed");
        expect(c.problems(more).stream().anyMatch(p -> p.contains("2 are owed")), "a second one owed");
        System.out.println("SharedStateCheck selftest: ok");
    }

    public static void main(String[] args) throws IOException {
        var words = new ArrayList<>(List.of(args));
        if (words.remove("--selftest")) { selftest(); return; }
        boolean missing = words.remove("--missing");
        Path root = Path.of(words.isEmpty() ? "." : words.get(0));
        var check = new SharedStateCheck();
        try (var modules = Files.newDirectoryStream(root)) {
            for (Path module : modules) {
                String name = module.getFileName().toString();
                Path src = name.equals("src") ? module : module.resolve("src");
                if (name.startsWith(".") || !Files.isDirectory(src)) continue;
                try (var tree = Files.walk(src)) {
                    for (Path file : (Iterable<Path>) tree.filter(p -> p.toString().endsWith(".kt"))::iterator) {
                        String set = src.relativize(file).getName(0).toString();
                        if (set.endsWith("Test")) check.readTest(file.getFileName().toString(), Files.readString(file));
                        else if (!NOT_PUBLISHED.matcher(name).matches() && !set.matches(".*(?:[tT]est|Fixture|Tool).*|wholeResponse|loopbackShared|stackShared")) check.read(name.equals("src") ? "socket" : name, file.getFileName().toString(), Files.readString(file));
                    }
                }
            }
        }
        if (missing) { check.holders.forEach((k, v) -> System.out.println(k + " " + String.join(",", v))); return; }
        var problems = check.problems(Files.readAllLines(root.resolve("scripts/shared-state.txt")));
        problems.forEach(System.out::println);
        System.out.println("SharedStateCheck: " + check.files + " files, " + check.holders.size() + " classes with shared state, " + problems.size() + " problems");
        if (!problems.isEmpty()) System.exit(1);
    }
}
