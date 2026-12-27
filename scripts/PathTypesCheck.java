import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The public API of a published module names no file with a String: a path is a `FilePath` (:file-path).
 *
 *     java scripts/PathTypesCheck.java <repository root>
 *     java scripts/PathTypesCheck.java --selftest
 *
 * A String called `path` takes an empty text, one with a NUL and half a surrogate pair, and the mistake shows where the file is opened, on
 * another thread and often only in a log. A `FilePath` was checked when it was made.
 *
 * Read are the Kotlin sources of every `*Main` source set of the modules in socket-bom/published-artifacts.txt. Reported is a public
 * parameter of a function or constructor, a public property, and a public function that answers, whose name's last word is `path`, `file`,
 * `dir`, `directory`, `folder` or `filename` (or the plural) and whose type is String or a collection of Strings. An `override` is not
 * reported: what it overrides is. Private and internal declarations are not looked at, nor anything inside a function.
 *
 * What is no file (the path of an HTTP target, a failure's place in the tree of failures) stands in scripts/path-types-allowed.txt, a line
 * `<source file, * for any text>|<Type.name, * likewise>|reason`. A line that excuses nothing fails, and so does a scan that read no source.
 */
public class PathTypesCheck {
    static final String ALLOW = "scripts/path-types-allowed.txt";
    static final Set<String> WORDS =
        Set.of("path", "paths", "file", "files", "dir", "dirs", "directory", "directories", "folder", "folders", "filename", "filenames");
    static final Pattern STRINGS =
        Pattern.compile("(?:(?:kotlin\\.)?(?:collections\\.)?(?:List|Set|Collection|Iterable|Sequence|Array|MutableList|Outcome|Flow)<(?:out)?)?(?:kotlin\\.)?String\\??>?\\??");

    record Finding(String file, int line, String name, String what) {}

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: PathTypesCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int files = run(Path.of(args[0]), failures);
        System.out.println("PathTypesCheck: " + files + " source files of published modules looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("PathTypesCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int run(Path root, List<String> failures) throws IOException {
        List<Path> modules = published(root, failures);
        List<Finding> found = new ArrayList<>();
        int files = 0;
        for (Path module : modules) {
            Path src = module.resolve("src");
            if (!Files.isDirectory(src)) continue;
            List<Path> sources;
            try (Stream<Path> walk = Files.walk(src)) {
                sources = walk.filter(p -> p.toString().endsWith(".kt")).filter(p -> isMain(src.relativize(p).getName(0).toString())).sorted().toList();
            }
            for (Path source : sources) {
                files++;
                String rel = root.relativize(source).toString().replace('\\', '/');
                found.addAll(new Scan(rel, Files.readString(source)).findings());
            }
        }
        if (files == 0) failures.add("no source of a published module was found under " + root);
        judge(root, found, failures);
        return files;
    }

    static boolean isMain(String set) {
        return set.equals("main") || set.endsWith("Main") || set.endsWith("Impl");
    }

    /** The folders whose gradle.properties name a published artifact. */
    static List<Path> published(Path root, List<String> failures) throws IOException {
        Set<String> artifacts = new TreeSet<>(Files.readAllLines(root.resolve("socket-bom/published-artifacts.txt")));
        artifacts.removeIf(String::isBlank);
        List<Path> modules = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 3)) {
            for (Path p : walk.filter(p -> p.endsWith("gradle.properties")).sorted().toList()) {
                for (String line : Files.readAllLines(p)) {
                    if (line.startsWith("artifactName=") && artifacts.remove(line.substring("artifactName=".length()).strip())) modules.add(p.getParent());
                }
            }
        }
        // The natives' host modules share their parent's build file and carry no Kotlin source.
        artifacts.removeIf(a -> a.contains("-natives-"));
        for (String a : artifacts) failures.add("socket-bom/published-artifacts.txt: no module has artifactName=" + a);
        return modules;
    }

    static void judge(Path root, List<Finding> found, List<String> failures) throws IOException {
        Map<String, Pattern[]> allowed = new TreeMap<>();
        Path list = root.resolve(ALLOW);
        if (Files.isRegularFile(list)) {
            for (String line : Files.readAllLines(list)) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] parts = line.split("\\|", 3);
                if (parts.length < 3 || parts[2].isBlank()) {
                    failures.add(ALLOW + ": needs `file|Type.name|reason`: " + line);
                    continue;
                }
                allowed.put(line, new Pattern[] {glob(parts[0]), glob(parts[1])});
            }
        }
        Set<String> used = new HashSet<>();
        for (Finding f : found) {
            boolean excused = false;
            for (Map.Entry<String, Pattern[]> e : allowed.entrySet()) {
                if (e.getValue()[0].matcher(f.file).matches() && e.getValue()[1].matcher(f.name).matches()) {
                    used.add(e.getKey());
                    excused = true;
                }
            }
            if (!excused) failures.add(f.file + ":" + f.line + ": " + f.what + " " + f.name + " is a String: a file is named by a FilePath (:file-path)");
        }
        for (String line : allowed.keySet()) if (!used.contains(line)) failures.add(ALLOW + ": excuses nothing any more: " + line);
    }

    static Pattern glob(String s) {
        return Pattern.compile(Stream.of(s.split("\\*", -1)).map(Pattern::quote).reduce((a, b) -> a + ".*" + b).orElse(""));
    }

    static boolean namesAFile(String name) {
        String n = name.replace("`", "");
        String[] words = n.split("(?<=[a-z0-9])(?=[A-Z])|_");
        return WORDS.contains(words[words.length - 1].toLowerCase());
    }

    /** One file: tokens, and a walk over the scopes in which a declaration is somebody else's to see. */
    static final class Scan {
        final String file;
        final List<String> tok = new ArrayList<>();
        final List<Integer> line = new ArrayList<>();
        /** Whether a line ended before the token. */
        final List<Boolean> fresh = new ArrayList<>();
        final List<Finding> out = new ArrayList<>();

        Scan(String file, String text) {
            this.file = file;
            tokens(text);
        }

        List<Finding> findings() {
            scope(0, tok.size(), "", true);
            return out;
        }

        void tokens(String s) {
            int i = 0, ln = 1, n = s.length();
            boolean nl = true;
            while (i < n) {
                char c = s.charAt(i);
                if (c == '\n') {
                    ln++;
                    nl = true;
                    i++;
                } else if (Character.isWhitespace(c)) {
                    i++;
                } else if (s.startsWith("//", i)) {
                    while (i < n && s.charAt(i) != '\n') i++;
                } else if (s.startsWith("/*", i)) {
                    int depth = 1;
                    i += 2;
                    while (i < n && depth > 0) {
                        if (s.startsWith("/*", i)) { depth++; i += 2; }
                        else if (s.startsWith("*/", i)) { depth--; i += 2; }
                        else { if (s.charAt(i) == '\n') { ln++; nl = true; } i++; }
                    }
                } else {
                    int start = i, at = ln;
                    String t;
                    if (c == '"') {
                        i = string(s, i);
                        for (int k = start; k < i; k++) if (s.charAt(k) == '\n') ln++;
                        t = "\"\"";
                    } else if (c == '\'') {
                        i++;
                        while (i < n && s.charAt(i) != '\'') i += s.charAt(i) == '\\' ? 2 : 1;
                        i++;
                        t = "''";
                    } else if (c == '`') {
                        i = s.indexOf('`', i + 1) + 1;
                        t = s.substring(start, i);
                    } else if (Character.isJavaIdentifierPart(c)) {
                        while (i < n && Character.isJavaIdentifierPart(s.charAt(i))) i++;
                        t = s.substring(start, i);
                    } else {
                        i += s.startsWith("->", i) ? 2 : 1;
                        t = s.substring(start, i);
                    }
                    tok.add(t);
                    line.add(at);
                    fresh.add(nl);
                    nl = false;
                }
            }
        }

        /** The end of the string literal at [i], the code in its templates included. */
        static int string(String s, int i) {
            int n = s.length();
            boolean raw = s.startsWith("\"\"\"", i);
            i += raw ? 3 : 1;
            while (i < n) {
                if (raw && s.startsWith("\"\"\"", i)) {
                    i += 3;
                    while (i < n && s.charAt(i) == '"') i++;
                    return i;
                }
                char c = s.charAt(i);
                if (!raw && c == '"') return i + 1;
                if (!raw && c == '\\') { i += 2; continue; }
                if (c == '$' && i + 1 < n && s.charAt(i + 1) == '{') {
                    int depth = 1;
                    i += 2;
                    while (i < n && depth > 0) {
                        char d = s.charAt(i);
                        if (d == '"') { i = string(s, i); continue; }
                        if (d == '{') depth++;
                        if (d == '}') depth--;
                        i++;
                    }
                    continue;
                }
                i++;
            }
            return n;
        }

        String at(int i) {
            return i >= 0 && i < tok.size() ? tok.get(i) : "";
        }

        /** The index behind the bracket that closes the one at [i]. */
        int close(int i) {
            int depth = 0;
            for (int k = i; k < tok.size(); k++) {
                String t = tok.get(k);
                if (t.equals("(") || t.equals("{") || t.equals("[")) depth++;
                if (t.equals(")") || t.equals("}") || t.equals("]")) if (--depth == 0) return k + 1;
            }
            return tok.size();
        }

        int generics(int i) {
            if (!at(i).equals("<")) return i;
            int depth = 0;
            for (int k = i; k < tok.size(); k++) {
                if (tok.get(k).equals("<")) depth++;
                if (tok.get(k).equals(">") && --depth == 0) return k + 1;
            }
            return tok.size();
        }

        /** The type that starts at [i], without spaces; ends at a `,`, `=`, `{`, `)`, `by`, `where` or the end of its line. */
        String type(int i, int end) {
            StringBuilder b = new StringBuilder();
            int depth = 0;
            for (int k = i; k < end; k++) {
                String t = tok.get(k);
                if (depth == 0 && k > i && (t.equals(",") || t.equals("=") || t.equals("{") || t.equals(")") || t.equals("by") || t.equals("where") || t.equals("get") || t.equals("set"))) break;
                if (depth == 0 && k > i && fresh.get(k) && !t.equals("->") && !t.equals(".")) break;
                if (t.equals("<") || t.equals("(")) depth++;
                if (t.equals(">") || t.equals(")")) depth--;
                b.append(t);
            }
            return b.toString();
        }

        void report(int i, String owner, String name, String type, String what) {
            if (!namesAFile(name) || !STRINGS.matcher(type).matches()) return;
            out.add(new Finding(file, line.get(i), owner + name.replace("`", ""), what));
        }

        /** The declarations of [from, to), whose owner everybody sees. */
        void scope(int from, int to, String owner, boolean unused) {
            Set<String> mods = new HashSet<>();
            int i = from;
            while (i < to) {
                String t = tok.get(i);
                switch (t) {
                    case "@" -> {
                        i++;
                        if (at(i + 1).equals(":")) i += 2;
                        while (i < to && (Character.isJavaIdentifierStart(at(i).charAt(0)) && at(i + 1).equals("."))) i += 2;
                        i = generics(i + 1);
                        if (at(i).equals("(") && !fresh.get(i)) i = close(i);
                        continue;
                    }
                    case "private", "internal", "protected", "public", "override", "companion", "enum", "annotation" -> mods.add(t);
                    case "class", "interface", "object" -> {
                        i = type(i, to, owner, mods);
                        mods.clear();
                        continue;
                    }
                    case "fun" -> {
                        if (at(i + 1).equals("interface")) break;
                        i = function(i, to, owner, mods);
                        mods.clear();
                        continue;
                    }
                    case "constructor" -> {
                        if (at(i + 1).equals("(")) {
                            int end = close(i + 1);
                            if (open(mods)) parameters(i + 2, end - 1, owner, false, true);
                            i = end;
                            mods.clear();
                            continue;
                        }
                    }
                    case "val", "var" -> {
                        i = property(i, to, owner, mods);
                        mods.clear();
                        continue;
                    }
                    case "{", "(", "[" -> {
                        i = close(i);
                        mods.clear();
                        continue;
                    }
                    case "typealias", "import", "package" -> mods.clear();
                    default -> { }
                }
                i++;
            }
        }

        static boolean open(Set<String> mods) {
            return !mods.contains("private") && !mods.contains("internal");
        }

        int type(int i, int to, String owner, Set<String> mods) {
            String name = at(i + 1);
            boolean named = !name.isEmpty() && (Character.isJavaIdentifierStart(name.charAt(0)) || name.startsWith("`"));
            if (!named && !mods.contains("companion")) {
                // An object expression: nobody outside sees its members.
                int k = i + 1;
                while (k < to && !at(k).equals("{") && !(fresh.get(k) && !at(k).equals(":"))) k = at(k).equals("(") ? close(k) : k + 1;
                return at(k).equals("{") ? close(k) : k;
            }
            boolean visible = open(mods);
            int k = named ? i + 2 : i + 1;
            String inner = named ? owner + name + "." : owner;
            k = generics(k);
            Set<String> ctor = new HashSet<>();
            while (k < to && (at(k).equals("@") || at(k).equals("private") || at(k).equals("internal") || at(k).equals("protected") || at(k).equals("public") || at(k).equals("constructor"))) {
                if (at(k).equals("@")) {
                    // An annotation of the constructor, or of the next declaration when no constructor follows.
                    int a = k + 2;
                    while (at(a).equals(".")) a += 2;
                    if (at(a).equals("(")) a = close(a);
                    int b = a;
                    while (at(b).equals("private") || at(b).equals("internal") || at(b).equals("protected") || at(b).equals("public")) b++;
                    if (!at(b).equals("constructor") && !at(b).equals("@")) break;
                    k = a;
                } else if (!at(k).equals("constructor") && !leadsToConstructor(k)) {
                    break;
                } else {
                    ctor.add(at(k));
                    k++;
                }
            }
            if (at(k).equals("(")) {
                int end = close(k);
                if (visible) parameters(k + 1, end - 1, inner, true, open(ctor));
                k = end;
            }
            if (at(k).equals(":")) {
                k++;
                boolean more = true;
                while (k < to && !at(k).equals("{") && more) {
                    int before = k;
                    k = at(k).equals("(") ? close(k) : at(k).equals("<") ? generics(k) : k + 1;
                    if (k < to && fresh.get(k) && !at(k).equals("{")) more = at(before).equals(",") || at(k).equals(",") || at(before).equals(":");
                }
            }
            if (at(k).equals("{") ) {
                int end = close(k);
                if (visible) scope(k + 1, end - 1, inner, true);
                return end;
            }
            return k;
        }

        boolean leadsToConstructor(int k) {
            while (at(k).equals("private") || at(k).equals("internal") || at(k).equals("protected") || at(k).equals("public")) k++;
            return at(k).equals("constructor");
        }

        /** Parameters in [from, to): a `val` among a class's is a property too, seen even where the constructor is not. */
        void parameters(int from, int to, String owner, boolean ofClass, boolean ctorOpen) {
            int i = from;
            while (i < to) {
                Set<String> mods = new HashSet<>();
                boolean property = false;
                int name = -1;
                while (i < to && !at(i).equals(":")) {
                    if (at(i).equals("@")) {
                        i++;
                        if (at(i + 1).equals(":")) i += 2;
                        while (at(i + 1).equals(".")) i += 2;
                        i++;
                        if (at(i).equals("(")) i = close(i);
                        continue;
                    }
                    if (at(i).equals("val") || at(i).equals("var")) property = true;
                    mods.add(at(i));
                    name = i++;
                }
                if (name >= 0 && i < to) {
                    boolean seen = property && open(mods) && !mods.contains("override");
                    if ((seen || ctorOpen) && !mods.contains("override")) report(name, owner, at(name), type(i + 1, to), seen ? "property" : "parameter");
                }
                int depth = 0;
                while (i < to) {
                    String t = at(i);
                    if (t.equals("(") || t.equals("{") || t.equals("[")) { i = close(i); continue; }
                    if (t.equals("<")) depth++;
                    if (t.equals(">")) depth--;
                    i++;
                    if (t.equals(",") && depth <= 0) break;
                }
            }
        }

        int function(int i, int to, String owner, Set<String> mods) {
            int k = generics(i + 1);
            int name = k;
            while (k < to && !at(k).equals("(")) {
                if (at(k).equals("<")) { k = generics(k); continue; }
                name = k++;
            }
            int end = close(k);
            boolean visible = open(mods) && !mods.contains("override");
            if (visible) parameters(k + 1, end - 1, owner + at(name) + ".", false, true);
            if (at(end).equals(":")) {
                if (visible) report(name, owner, at(name), type(end + 1, to), "function");
                end++;
                while (end < to && !at(end).equals("=") && !at(end).equals("{") && !fresh.get(end)) end = at(end).equals("(") ? close(end) : end + 1;
            }
            return end;
        }

        int property(int i, int to, String owner, Set<String> mods) {
            int k = generics(i + 1);
            int name = k;
            while (k < to && !at(k).equals(":") && !at(k).equals("=") && !at(k).equals("by") && !(k > name && fresh.get(k))) {
                if (at(k).equals("<")) { k = generics(k); continue; }
                name = k++;
            }
            if (at(k).equals(":")) {
                if (open(mods) && !mods.contains("override")) report(name, owner, at(name), type(k + 1, to), "property");
                k++;
                while (k < to && !at(k).equals("=") && !fresh.get(k)) k = at(k).equals("(") ? close(k) : k + 1;
            } else if (at(k).equals("=") && at(k + 1).equals("\"\"") && fresh(k + 2) && open(mods) && !mods.contains("override")) {
                report(name, owner, at(name), "String", "property");
            }
            return Math.max(k, i + 1);
        }

        boolean fresh(int k) {
            return k >= tok.size() || fresh.get(k);
        }
    }

    // ---- self test

    static int bad;

    static void selftest() throws IOException {
        expect("a constructor's property", "class A(val path: String)", "A.path");
        expect("a constructor's parameter", "class A(dir: String)", "A.dir");
        expect("a parameter of a private constructor, and its property", "class A private constructor(file: String, val logFile: String)", "A.logFile");
        expect("a constructor with an annotation", "class A\n  @InternalApi\n  constructor(\n    val path: String,\n  )", "A.path");
        expect("a secondary constructor", "class A {\n constructor(folder: String) : this()\n}", "A.folder");
        expect("a function's parameter", "suspend fun save(bytes: Int, logDirectory: String = \"/tmp\"): Int = 1", "save.logDirectory");
        expect("a function's answer", "interface A { fun outputPath(): String }", "A.outputPath");
        expect("an extension", "fun <T> List<T>.write(fileName: String?) = Unit", "");
        expect("a file name", "fun write(filename: String?) = Unit", "write.filename");
        expect("a list", "val caFiles: List<String> = listOf()", "caFiles");
        expect("a lateinit property", "object O {\n  lateinit var dir: String\n}", "O.dir");
        expect("a constant", "object O {\n  const val LOG_DIR = \"x\"\n}", "O.LOG_DIR");
        expect("a companion", "class A { companion object { fun of(path: String): A = A() } }", "A.of.path");
        expect("behind a body and a supertype", "class A : B(1), C {\n  init { val path: String = \"\" }\n  val dir: String get() = \"${x { \"}\" }}\"\n}\nfun f(path: String) {}", "A.dir f.path");
        expect("after a class with no body", "class A(val x: Int) : B\nsealed interface S : T\nval path: String = \"\"", "path");
        expect("a typed path", "class A(val path: FilePath, val files: List<FilePath>, val profile: String)", "");
        expect("not everybody's", "internal class A(val path: String)\nprivate fun f(path: String) {}\nclass B(private val path: Int, internal val dir: Int)", "");
        expect("a private property's parameter is the constructor's", "class B(private val path: String)", "B.path");
        expect("inside a function", "fun f() {\n  fun g(path: String) {}\n  val dir: String = \"\"\n}\nval o = object : A {\n  val path: String = \"\"\n}", "");
        expect("an override", "class A : B {\n  override val path: String get() = \"\"\n  override fun f(path: String) {}\n}", "");
        expect("comments and strings", "/* val path: String /* */ */ // val path: String\nval a = \"val path: String\"", "");

        Path dir = Files.createTempDirectory("path-types-check");
        write(dir, "socket-bom/published-artifacts.txt", "a\n");
        write(dir, "a/gradle.properties", "artifactName=a\n");
        write(dir, "b/gradle.properties", "artifactName=b\n");
        write(dir, "a/src/commonMain/kotlin/A.kt", "class A(val path: String)\nclass Url(val path: String)\n");
        write(dir, "a/src/commonTest/kotlin/T.kt", "class T(val path: String)\n");
        write(dir, "b/src/commonMain/kotlin/B.kt", "class B(val path: String)\n");
        write(dir, ALLOW, "a/src/commonMain/*|Url.path|the path of a URL\n");
        tree("only what is published, main and not excused", dir, List.of("a/src/commonMain/kotlin/A.kt:1: property A.path is a String: a file is named by a FilePath (:file-path)"));
        write(dir, "a/src/commonMain/kotlin/A.kt", "class A\n");
        tree("a line that excuses nothing", dir, List.of(ALLOW + ": excuses nothing any more: a/src/commonMain/*|Url.path|the path of a URL"));
        write(dir, ALLOW, "a/src/commonMain/*|Url.path\n");
        tree("a line without a reason", dir, List.of(ALLOW + ": needs `file|Type.name|reason`: a/src/commonMain/*|Url.path"));
        write(dir, ALLOW, "");
        Files.delete(dir.resolve("a/src/commonMain/kotlin/A.kt"));
        tree("no source", dir, List.of("no source of a published module was found under " + dir));
        write(dir, "socket-bom/published-artifacts.txt", "c\n");
        write(dir, "c/gradle.properties", "artifactName=other\n");
        tree("an artifact nobody makes", dir, List.of("socket-bom/published-artifacts.txt: no module has artifactName=c", "no source of a published module was found under " + dir));
        System.out.println(bad == 0 ? "selftest ok" : "selftest FAILED: " + bad);
        if (bad > 0) System.exit(1);
    }

    static void write(Path root, String file, String text) throws IOException {
        Files.createDirectories(root.resolve(file).getParent());
        Files.write(root.resolve(file), text.getBytes(StandardCharsets.UTF_8));
    }

    static void expect(String what, String source, String names) {
        List<String> got = new ArrayList<>();
        for (Finding f : new Scan("x.kt", source).findings()) got.add(f.name);
        say(what, String.join(" ", got), names);
    }

    static void tree(String what, Path root, List<String> want) throws IOException {
        List<String> got = new ArrayList<>();
        run(root, got);
        say(what, got.toString(), want.toString());
    }

    static void say(String what, String got, String want) {
        boolean ok = got.equals(want);
        if (!ok) bad++;
        System.out.println((ok ? "ok    " : "FAIL  ") + what + (ok ? "" : ": got [" + got + "], want [" + want + "]"));
    }
}
