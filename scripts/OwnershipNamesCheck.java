import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Every name of ours in build-logic/ownership/ownership.txt is declared in the production sources: a class with the functions that end it, a
 * function in its package or class. A rename that left the old name in the file would switch its check off without a word. Reads the sources
 * of every target, so it needs no build and says the same on every machine. The names of libraries are looked up by the checkers' own tests.
 *
 *   java scripts/OwnershipNamesCheck.java [root]      java scripts/OwnershipNamesCheck.java --selftest
 */
public class OwnershipNamesCheck {
    /** [from] to [to]: where its body stands in [source]; a type without a body ends where it begins. */
    record Type(String pkg, String body, Set<String> supers, String source, int from, int to) {}

    /** What the platform declares: ends that our types inherit. */
    static final Map<String, Set<String>> PLATFORM = Map.of("AutoCloseable", Set.of("close"), "Closeable", Set.of("close"));
    static final Set<String> LIBRARIES = Set.of("com/ditchoom/buffer/");
    static final Pattern TYPE = Pattern.compile("\\b(?:class|interface|object)\\s+(\\w+)");
    static final Pattern FUN = Pattern.compile("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.<>?, *]+\\.)?(\\w+)\\s*\\(");

    static final Pattern CONSTRUCTOR = Pattern.compile("(?:@[\\w.]+(?:\\([^)]*\\))?\\s+)*(?:(?:internal|private|protected|public)\\s+)?constructor\\b");

    final Map<String, List<Type>> types = new HashMap<>();
    final Map<String, Set<String>> functions = new HashMap<>();

    void read(String source) {
        String code = source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", " ");
        Matcher p = Pattern.compile("(?m)^package\\s+([\\w.]+)").matcher(code);
        String pkg = p.find() ? p.group(1).replace('.', '/') : "";
        Matcher f = FUN.matcher(code);
        while (f.find()) functions.computeIfAbsent(pkg, k -> new HashSet<>()).add(f.group(1));
        Matcher t = TYPE.matcher(code);
        while (t.find()) {
            int at = t.end(), depth = 0, colon = -1;
            // The header: to the body's brace, or to the line that ends it, outside every parenthesis.
            for (; at < code.length(); at++) {
                char c = code.charAt(at);
                if (c == '(' || c == '<') depth++;
                else if (c == ')' || c == '>' && code.charAt(at - 1) != '-') depth--;
                else if (depth == 0 && c == ':' && colon < 0) colon = at;
                else if (depth == 0 && c == '{') break;
                else if (depth == 0 && c == '\n' && !code.substring(0, at).stripTrailing().matches("(?s).*[,:(<]") && !nextIs(code, at, ":,{)")) break;
            }
            String body = "";
            int to = at;
            if (at < code.length() && code.charAt(at) == '{') {
                int open = 0, end = at;
                for (; end < code.length(); end++) {
                    if (code.charAt(end) == '{') open++;
                    else if (code.charAt(end) == '}' && --open == 0) break;
                }
                to = Math.min(end, code.length());
                body = code.substring(at, to);
            }
            Set<String> supers = new HashSet<>();
            if (colon >= 0) {
                Matcher s = Pattern.compile("\\b([A-Z]\\w*)").matcher(code.substring(colon, at));
                while (s.find()) supers.add(s.group(1));
            }
            // `val` parameters of the header are no ends; the functions of the body and of the types above it are.
            types.computeIfAbsent(t.group(1), k -> new ArrayList<>()).add(new Type(pkg, body, supers, code, t.start(), to));
        }
    }

    static boolean nextIs(String code, int from, String any) {
        int i = from;
        while (i < code.length() && Character.isWhitespace(code.charAt(i))) i++;
        return i < code.length() && any.indexOf(code.charAt(i)) >= 0 || CONSTRUCTOR.matcher(code).region(i, code.length()).lookingAt();
    }

    boolean has(Type type, String function, Set<Type> seen) {
        if (!seen.add(type)) return false;
        if (Pattern.compile("\\bfun\\s+(?:<[^>]*>\\s*)?" + function + "\\s*\\(").matcher(type.body).find()) return true;
        for (String above : type.supers) {
            if (PLATFORM.getOrDefault(above, Set.of()).contains(function)) return true;
            for (Type one : types.getOrDefault(above, List.of())) if (has(one, function, seen)) return true;
        }
        return false;
    }

    List<Type> declared(String id) {
        int slash = id.lastIndexOf('/');
        String name = id.substring(slash + 1);
        List<Type> found = types.getOrDefault(name.substring(name.lastIndexOf('.') + 1), List.of()).stream().filter(t -> t.pkg.equals(id.substring(0, slash))).toList();
        if (name.indexOf('.') < 0) return found;
        // A nested one is the one inside the class it is named with, not another of the same name in the package.
        List<Type> outer = declared(id.substring(0, id.lastIndexOf('.')));
        return found.stream().filter(t -> outer.stream().anyMatch(o -> o.source == t.source && o.from < t.from && t.from < o.to)).toList();
    }

    List<String> problems(List<String> rules) {
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            String line = rules.get(i).replaceAll("#.*", "").trim();
            if (line.isEmpty()) continue;
            String[] word = line.split("\\s+");
            String id = word.length > 1 ? word[1] : "";
            if (!id.startsWith("com/ditchoom/") || LIBRARIES.stream().anyMatch(id::startsWith)) continue;
            String at = "ownership.txt:" + (i + 1) + ": ";
            if (word[0].equals("owned")) {
                List<Type> found = declared(id);
                if (found.isEmpty()) bad.add(at + "no class " + id);
                if (word.length < 3) bad.add(at + "no function that ends " + id);
                for (int e = 2; e < word.length && !found.isEmpty(); e++) {
                    String end = word[e];
                    if (found.stream().noneMatch(t -> has(t, end, new HashSet<>()))) bad.add(at + id + " has no function " + end);
                }
            } else if (word[0].equals("carries")) {
                if (declared(id).isEmpty()) bad.add(at + "no class " + id);
            } else {
                String last = id.substring(id.lastIndexOf('/') + 1), pkg = id.substring(0, id.lastIndexOf('/'));
                int dot = last.lastIndexOf('.');
                boolean known = dot < 0
                    ? functions.getOrDefault(pkg, Set.of()).contains(last)
                    : declared(pkg + "/" + last.substring(0, dot)).stream().anyMatch(t -> has(t, last.substring(dot + 1), new HashSet<>()));
                if (!known) bad.add(at + "no function " + id);
            }
        }
        return bad;
    }

    static void selftest() {
        var c = new OwnershipNamesCheck();
        c.read("package com.ditchoom.a\ninterface Up<T> : AutoCloseable { fun drop() }\nclass Link(\n    val x: () -> Int,\n) : Up<Int>,\n    Other {\n    suspend fun end() { if (true) { } }\n}\nclass Bare\nclass Kept\n    @Internal\n    internal constructor(val x: Int) {\n    fun gone() {}\n}\nfun <T> held(x: T) {}\nfun Link.sent() {}\nclass Outer {\n    private class Step(val x: Int)\n    fun a() {}\n}\nclass Other2 { class Move }\nclass Later { fun step() {} }\n// class Gone { fun end() }\n");
        var good = List.of("# x", "owned com/ditchoom/a/Link end drop close", "makes com/ditchoom/a/held", "takes com/ditchoom/a/sent", "takes com/ditchoom/a/Link.drop", "owned com/ditchoom/a/Kept gone", "carries com/ditchoom/a/Bare", "carries com/ditchoom/a/Outer.Step",
            "owned com/ditchoom/buffer/Any x", "cancellable kotlinx/coroutines/withContext");
        if (!c.problems(good).isEmpty()) throw new AssertionError(c.problems(good));
        for (String bad : List.of("owned com/ditchoom/a/Lnk end", "owned com/ditchoom/a/Gone end", "owned com/ditchoom/b/Link end", "owned com/ditchoom/a/Link endd", "owned com/ditchoom/a/Link",
            "owned com/ditchoom/a/Bare end", "carries com/ditchoom/a/Bar", "carries com/ditchoom/a/Outer.Move", "carries com/ditchoom/a/Outr.Step", "makes com/ditchoom/a/helt", "takes com/ditchoom/a/Link.dropp"))
            if (c.problems(List.of(bad)).size() != 1) throw new AssertionError("not caught: " + bad + " " + c.problems(List.of(bad)));
        System.out.println("OwnershipNamesCheck selftest: ok");
    }

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("--selftest")) { selftest(); return; }
        Path root = Path.of(args.length > 0 ? args[0] : ".");
        var check = new OwnershipNamesCheck();
        int files = 0;
        var skipped = Set.of("build", ".git", ".gradle", ".claude", "node_modules", "build-logic", "benchmarks", "ios-probe", "scripts");
        var open = new ArrayList<Path>(List.of(root));
        while (!open.isEmpty()) {
            try (var in = Files.list(open.remove(open.size() - 1))) {
                for (Path p : in.toList()) {
                    String name = p.getFileName().toString();
                    if (Files.isSymbolicLink(p)) continue;
                    if (Files.isDirectory(p)) {
                        if (!skipped.contains(name) && !name.endsWith("Test")) open.add(p);
                    } else if (name.endsWith(".kt") && p.toString().contains("/src/")) {
                        check.read(Files.readString(p));
                        files++;
                    }
                }
            }
        }
        var problems = check.problems(Files.readAllLines(root.resolve("build-logic/ownership/ownership.txt")));
        problems.forEach(System.out::println);
        System.out.println("OwnershipNamesCheck: " + files + " files, " + problems.size() + " names that nothing declares");
        if (files == 0 || !problems.isEmpty()) System.exit(1);
    }
}
