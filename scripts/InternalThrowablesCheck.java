import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An exception class an application cannot name must not reach one as the outcome of a dial, a bind, an accept, a move or a read. Every internal or
 * private class of a published module that extends a throwable has a line in scripts/internal-throwables.txt which says what becomes of it:
 *
 *   <module>/<File.kt>:<Class> caught <File.kt>    that file names the class in a `catch` or an `is` and makes a typed answer of it
 *   <module>/<File.kt>:<Class> carried <File.kt>   nobody throws it: that file puts it into a typed failure, or adds it to one as suppressed
 *   <module>/<File.kt>:<Class> defect              it is thrown at the caller on purpose: a broken promise of ours, or a call the caller may not make
 *
 * and ends with a reason. A new class without a line fails, and so does a line whose class or whose catch is gone. A leaf of a
 * sealed one goes with it. A line names the file that declares the class, since two private classes of a module may share a name. `defect` is no place for what a network, a phone or a peer can cause: that is an answer.
 *
 *   java scripts/InternalThrowablesCheck.java [root]      java scripts/InternalThrowablesCheck.java --selftest
 */
public class InternalThrowablesCheck {
    static final Pattern CLASS = Pattern.compile("(?m)^[ \\t]*((?:(?:public|internal|private|protected|open|abstract|sealed|data|final|actual|expect|inner)[ \\t]+)*)(?:class|object)[ \\t]+(\\w+)");
    static final Pattern THROWABLE = Pattern.compile("\\b(?:\\w*Exception|\\w*Error|Throwable)\\b");
    /** Test support, and programs that are no library. */
    static final Pattern NOT_PUBLISHED = Pattern.compile("(?:.*-)?testkit|testsuite|test-harness|test-shared|benchmarks|ios-probe|build-logic|buildSrc|tools|device-probe|quic-quiche-(?:sim|diag|testfixture)");

    record Source(String module, String file, String code) {}

    final List<Source> sources = new ArrayList<>();

    void read(String module, String file, String text) {
        sources.add(new Source(module, file, text.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", " ")));
    }

    /** The supertypes named in the header that starts at [at], their arguments left out. */
    static String supertypes(String code, int at) {
        int depth = 0, colon = -1;
        StringBuilder above = new StringBuilder();
        for (int i = at; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(' || c == '<') depth++;
            else if (c == ')' || c == '>' && code.charAt(i - 1) != '-') depth--;
            else if (depth == 0) {
                if (c == '{') break;
                if (c == ':') { colon = i; continue; }
                if (c == '\n' && !code.substring(at, i).stripTrailing().matches("(?s).*[,:(]") && !code.substring(i).stripLeading().matches("(?s)[:,({].*|(?:internal |private )?constructor\\b.*")) break;
                if (colon >= 0) above.append(c);
            }
        }
        return above.toString();
    }

    /** Every internal throwable by `module/File.kt:Class`; the leaves of a sealed one are left to that one's line. */
    Map<String, Source> found() {
        Map<String, Source> found = new TreeMap<>();
        Set<String> sealed = new HashSet<>();
        for (int before = -1; before != found.size(); ) {
            before = found.size();
            for (Source s : sources) {
                Matcher m = CLASS.matcher(s.code);
                while (m.find()) {
                    String id = s.module + "/" + s.file + ":" + m.group(2);
                    if (found.containsKey(id) || !m.group(1).contains("internal") && !m.group(1).contains("private")) continue;
                    String above = supertypes(s.code, m.end());
                    var parents = found.keySet().stream().filter(p -> p.startsWith(s.module + "/") && above.matches("(?s).*\\b" + p.substring(p.indexOf(':') + 1) + "\\b.*")).toList();
                    if (parents.stream().anyMatch(sealed::contains) || parents.isEmpty() && !THROWABLE.matcher(above).find()) continue;
                    found.put(id, s);
                    if (m.group(1).contains("sealed")) sealed.add(id);
                }
            }
        }
        return found;
    }

    List<String> problems(List<String> lines) {
        List<String> bad = new ArrayList<>();
        Map<String, Source> found = found();
        Set<String> listed = new HashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String at = "internal-throwables.txt:" + (i + 1) + ": ";
            String[] word = line.split("\\s+");
            String id = word[0], verdict = word.length > 1 ? word[1] : "";
            if (!found.containsKey(id)) { bad.add(at + "no internal throwable " + id); continue; }
            if (!listed.add(id)) bad.add(at + id + " is listed twice");
            String name = id.substring(id.indexOf(':') + 1);
            boolean needsFile = verdict.equals("caught") || verdict.equals("carried");
            if (!needsFile && !verdict.equals("defect")) { bad.add(at + "neither caught, carried nor defect: " + line); continue; }
            if (word.length < (needsFile ? 4 : 3)) bad.add(at + id + " has no reason");
            if (!needsFile || word.length < 3) continue;
            String how = verdict.equals("caught") ? "(?:catch\\s*\\(\\s*\\w+\\s*:\\s*|\\b(?:is|as\\?)\\s+)(?:\\w+\\.)*" + name + "\\b" : "\\b" + name + "\\(";
            Pattern use = Pattern.compile(how);
            // Where the class is declared `Name(` is its constructor, not a use.
            Pattern declared = Pattern.compile("\\b(?:class|object)\\s+" + name + "\\b");
            if (sources.stream().filter(s -> s.file.equals(word[2])).noneMatch(s -> use.matcher(declared.matcher(s.code).replaceAll("")).find()))
                bad.add(at + word[2] + (verdict.equals("caught") ? " catches no " : " makes no ") + name);
        }
        for (var e : found.entrySet())
            if (!listed.contains(e.getKey())) bad.add(e.getValue().file + ": " + e.getKey() + " is a throwable no application can name, with no line in scripts/internal-throwables.txt");
        return bad;
    }

    static void selftest() {
        var c = new InternalThrowablesCheck();
        c.read("a", "A.kt", "internal class Gone(\n    val why: Int,\n) : IllegalStateException(why.toString())\nclass Told : Exception()\ninternal sealed class Up : Exception {\n    constructor() : super()\n}\ninternal class Down : Up()\ninternal class Plain(val e: Exception)\nprivate object Cut : RuntimeException()\n// internal class Old : Exception()\ninternal class Next\ninternal class Late : CancellationException()\ninternal open class Bare : Throwable()\ninternal class Leaf : Bare()\n");
        c.read("a", "B.kt", "fun f() = try { } catch (gone: Gone) { }\nval x = Failure(Cut())\n");
        var good = List.of("# x", "a/A.kt:Gone caught B.kt it is an answer", "a/A.kt:Up defect a rule of ours", "a/A.kt:Cut carried B.kt in the failure", "a/A.kt:Late defect cancels a job", "a/A.kt:Bare defect a base", "a/A.kt:Leaf defect a rule of ours");
        if (!c.found().keySet().equals(Set.of("a/A.kt:Gone", "a/A.kt:Up", "a/A.kt:Cut", "a/A.kt:Late", "a/A.kt:Bare", "a/A.kt:Leaf"))) throw new AssertionError(c.found().keySet());
        if (!c.problems(good).isEmpty()) throw new AssertionError(c.problems(good));
        for (int i = 1; i < good.size(); i++) {
            var less = new ArrayList<>(good);
            less.remove(i);
            if (c.problems(less).size() != 1) throw new AssertionError("a class without a line passes: " + good.get(i));
        }
        for (String wrong : List.of("a/A.kt:Gone caught A.kt declared there only", "a/A.kt:Gone defect", "a/A.kt:Gone caught B.kt", "a/A.kt:Gone maybe so", "a/A.kt:Gone carried A.kt declared there only")) {
            var lines = new ArrayList<>(good);
            lines.set(1, wrong);
            if (c.problems(lines).size() != 1) throw new AssertionError("not caught: " + wrong + " " + c.problems(lines));
        }
        var more = new ArrayList<>(good);
        more.add("a/A.kt:Told defect public");
        if (c.problems(more).size() != 1) throw new AssertionError("a line without its class passes");
        // Two private classes of one name in two files are two throwables, each with its own line.
        var twin = new InternalThrowablesCheck();
        twin.read("t", "One.kt", "private class Failed : CancellationException()\n");
        twin.read("t", "Two.kt", "private class Failed : CancellationException()\n");
        if (twin.problems(List.of("t/One.kt:Failed defect first", "t/Two.kt:Failed defect second")).size() != 0) throw new AssertionError("twins");
        if (twin.problems(List.of("t/One.kt:Failed defect first")).size() != 1) throw new AssertionError("a twin without a line passes");
        System.out.println("InternalThrowablesCheck selftest: ok");
    }

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("--selftest")) { selftest(); return; }
        boolean list = args.length > 0 && args[0].equals("--list");
        if (list) args = java.util.Arrays.copyOfRange(args, 1, args.length);
        Path root = Path.of(args.length > 0 ? args[0] : ".");
        var check = new InternalThrowablesCheck();
        var skipped = Set.of("build", ".git", ".gradle", ".claude", "node_modules", "scripts", "docs", "commonTestSupport", "scopedIoModel", "sharedQuicheTestSuites");
        var open = new ArrayList<Path>(List.of(root));
        while (!open.isEmpty()) {
            try (var in = Files.list(open.remove(open.size() - 1))) {
                for (Path p : in.toList()) {
                    String name = p.getFileName().toString();
                    if (Files.isSymbolicLink(p)) continue;
                    if (Files.isDirectory(p)) {
                        if (!skipped.contains(name) && !name.endsWith("Test") && !NOT_PUBLISHED.matcher(name).matches()) open.add(p);
                    } else if (name.endsWith(".kt") && p.toString().contains("/src/")) {
                        String at = root.relativize(p).toString();
                        check.read(at.startsWith("src/") ? "root" : at.substring(0, at.indexOf("/src/")), name, Files.readString(p));
                    }
                }
            }
        }
        if (list) { check.found().keySet().forEach(System.out::println); return; }
        var problems = check.problems(Files.readAllLines(root.resolve("scripts/internal-throwables.txt")));
        problems.forEach(System.out::println);
        System.out.println("InternalThrowablesCheck: " + check.sources.size() + " files, " + check.found().size() + " internal throwables, " + problems.size() + " problems");
        if (check.sources.isEmpty() || !problems.isEmpty()) System.exit(1);
    }
}
