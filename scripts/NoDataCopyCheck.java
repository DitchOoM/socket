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
 * No published class has a generated `copy`.
 *
 *     java scripts/NoDataCopyCheck.java <repository root>
 *     java scripts/NoDataCopyCheck.java --selftest
 *
 * A `data class` publishes `copy` and `componentN`: adding a field later changes both, so a compiled caller breaks, and a reordered
 * `componentN` is silent. A public class with fields is a `@Value` class (generated equals, hashCode and toString, nothing else).
 *
 * The check reads every committed Kotlin/Native ABI dump (`<module>/api/macos/*.klib.api`, and `api/macos/` of the root module; a dump is
 * the public surface, so a hidden or internal type never shows) and fails on a class that has `final fun copy(a = ..., ...): <that class>`:
 * parameters all with defaults, the class itself returned. A method that is named `copy` and does something else (no parameters, or another
 * return type: a buffer copy) is not a data-class copy. A class stays a data class only on a line `pkg/Outer.Name reason` in
 * scripts/data-copy-allowed.txt: a pair that can never grow and that people take apart on purpose. An entry that names no such class any more
 * fails too. Finding no dump is a failure: a scan that matched nothing must not look like a clean one.
 */
public class NoDataCopyCheck {
    static final String ALLOW = "scripts/data-copy-allowed.txt";
    static final Pattern CLASS = Pattern.compile("^(\\s*)(?:(?:final|open|abstract|sealed|data|value|enum|annotation|fun|inner)\\s+)*(?:class|object|interface)\\s+(?:<.*>\\s+)?([^\\s<{:]+)");
    static final Pattern COPY = Pattern.compile("^\\s*final fun copy\\((.*)\\):\\s*([^\\s/]+/[^\\s<]+|\\S+)");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: NoDataCopyCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int dumps = run(Path.of(args[0]), failures);
        System.out.println("NoDataCopyCheck: " + dumps + " ABI dumps looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("NoDataCopyCheck: " + failures.size() + " failure(s)");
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
        List<Path> dumps = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 4)) {
            walk.filter(p -> p.toString().endsWith(".klib.api")).filter(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                return !rel.startsWith("docs/") && (rel.startsWith("api/macos/") || rel.matches("[^/]+/api/macos/[^/]+"));
            }).sorted().forEach(dumps::add);
        }
        TreeSet<String> copied = new TreeSet<>();
        for (Path dump : dumps) {
            String rel = root.relativize(dump).toString().replace('\\', '/');
            List<String> lines = Files.readAllLines(dump);
            List<int[]> indents = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                Matcher c = CLASS.matcher(line);
                if (c.find()) {
                    int indent = c.group(1).length();
                    while (!indents.isEmpty() && indents.get(indents.size() - 1)[0] >= indent) {
                        indents.remove(indents.size() - 1);
                        names.remove(names.size() - 1);
                    }
                    indents.add(new int[] {indent});
                    names.add(c.group(2));
                    continue;
                }
                Matcher m = COPY.matcher(line);
                if (!m.find() || names.isEmpty()) continue;
                String params = m.group(1).strip();
                if (params.isEmpty() || !allDefaulted(params)) continue;
                String cls = String.join(".", names.subList(0, 1)) + (names.size() > 1 ? "." + String.join(".", names.subList(1, names.size())) : "");
                if (!sameClass(m.group(2), cls)) continue;
                copied.add(cls);
                if (!allow.containsKey(cls)) {
                    failures.add(rel + ":" + (i + 1) + ": " + cls + " has a public copy: make it a @Value class (no copy, no componentN), or add a line `"
                        + cls + " <why it stays a data class>` to " + ALLOW);
                }
            }
        }
        if (dumps.isEmpty()) failures.add("no ABI dump found; refusing to pass an empty scan");
        for (String name : allow.keySet()) {
            if (!copied.contains(name)) failures.add(ALLOW + ": " + name + " has no public copy any more: drop the line");
        }
        return dumps.size();
    }

    /** Every parameter of the dumped signature has a default: `T = ..., U = ...` (a type may contain commas inside `<...>`). */
    static boolean allDefaulted(String params) {
        int depth = 0;
        int parts = 1;
        for (char ch : params.toCharArray()) {
            if (ch == '<' || ch == '(') depth++;
            else if (ch == '>' || ch == ')') depth--;
            else if (ch == ',' && depth == 0) parts++;
        }
        int defaults = params.split(" = \\.\\.\\.", -1).length - 1;
        return defaults == parts;
    }

    /** The return type is the class itself (generic arguments ignored): `pkg/Outer.Inner<...>` against `pkg/Outer.Inner`. */
    static boolean sameClass(String returned, String cls) {
        int lt = returned.indexOf('<');
        String r = lt < 0 ? returned : returned.substring(0, lt);
        return r.endsWith(cls) && (r.length() == cls.length() || r.charAt(r.length() - cls.length() - 1) == '.' || r.charAt(r.length() - cls.length() - 1) == '/');
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path tmp = Files.createTempDirectory("no-data-copy");
        String clean = "// Rendering options: []\nfinal class com.x/Value : kotlin/Any { // com.x/Value|null[0]\n"
            + "    final fun toString(): kotlin/String // com.x/Value.toString|toString(){}[0]\n}\n"
            + "final class com.x/Buf { // com.x/Buf|null[0]\n    final fun copy(com.ditchoom.buffer/BufferFactory = ...): com.ditchoom.buffer/PlatformBuffer // c\n"
            + "    final fun copy(): com.x/Buf // c\n}\n";
        write(tmp, "mod/api/macos/mod.klib.api", clean);
        write(tmp, "api/macos/socket.klib.api", clean);
        write(tmp, "docs/old/api/macos/old.klib.api", "final class com.x/Old { final fun copy(kotlin/Int = ...): com.x/Old }\n");
        write(tmp, ALLOW, "# a pair that is taken apart on purpose\n");
        expect(tmp, "clean tree", 0, "");
        String planted = clean + "final class com.x/Pair : kotlin/Any { // com.x/Pair|null[0]\n    final fun copy(kotlin/Int = ..., kotlin/Int = ...): com.x/Pair // c\n}\n";
        write(tmp, "mod/api/macos/mod.klib.api", planted);
        expect(tmp, "a planted data-class copy", 1, "com.x/Pair has a public copy");
        write(tmp, "mod/api/macos/mod.klib.api", clean + "final class com.x/Outer { // o\n    final class Inner { // i\n"
            + "        final fun copy(kotlin.collections/List<kotlin/Int> = ..., kotlin/Int = ...): com.x/Outer.Inner // c\n    }\n}\n");
        expect(tmp, "a nested copy with a generic parameter", 1, "com.x/Outer.Inner has a public copy");
        write(tmp, "mod/api/macos/mod.klib.api", clean + "final class <#A: kotlin/Any?> com.x/Gen { // g\n    final fun copy(#A = ..., kotlin/Int = ...): com.x/Gen<#A> // c\n}\n");
        expect(tmp, "a generic class's copy", 1, "com.x/Gen has a public copy");
        write(tmp, "mod/api/macos/mod.klib.api", planted);
        write(tmp, ALLOW, "com.x/Pair a pair of two numbers that can never grow and is taken apart on purpose\n");
        expect(tmp, "an allowed pair", 0, "");
        write(tmp, ALLOW, "com.x/Pair x\ncom.x/Gone y\n");
        expect(tmp, "a stale allow entry", 1, "com.x/Gone has no public copy any more");
        write(tmp, ALLOW, "com.x/Pair\n");
        expect(tmp, "an allow entry without a reason", 2, "com.x/Pair has no reason");
        expect(Files.createTempDirectory("no-data-copy-empty"), "no dumps", 1, "refusing to pass an empty scan");
        System.out.println("NoDataCopyCheck selftest: every rule catches its planted violation, clean tree passes");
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
