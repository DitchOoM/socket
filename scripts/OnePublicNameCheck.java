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
 * One public top-level type name lives in one module only.
 *
 *     java scripts/OnePublicNameCheck.java <repository root>
 *     java scripts/OnePublicNameCheck.java --selftest
 *
 * An app that imports `Name` from two modules, or reads "Name" in two stack traces, cannot tell which idea is meant. The same word for
 * the same idea twice is a copy that drifts; the same word for two ideas is a trap. Either way a public top-level class, interface or
 * object may not carry a simple name that another module's public surface carries too.
 *
 * The check reads every committed Kotlin/Native ABI dump (`<module>/api/macos/*.klib.api`, and `api/macos/` of the root module; a dump is
 * the public surface, so a hidden or internal type never shows). Two packages of one module may share a name. A nested type is not a
 * top-level one and is not looked at. A name stays in two modules only on a line `Name module,module reason` in
 * scripts/one-public-name-allowed.txt: the modules are the complete list (a third one fails), and the reason says why the two are
 * different ideas, or what removes the double. An entry whose name is no longer public in two modules fails too, so a removed double
 * takes its line with it. Finding no dump is a failure: a scan that matched nothing must not look like a clean one.
 */
public class OnePublicNameCheck {
    static final String ALLOW = "scripts/one-public-name-allowed.txt";
    static final String ROOT = "(root)";
    static final Pattern CLASS = Pattern.compile("^(?:(?:final|open|abstract|sealed|data|value|enum|annotation|fun|inner)\\s+)*(?:class|object|interface)\\s+(?:<.*?>\\s+)?([^\\s<{:]+)");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: OnePublicNameCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int dumps = run(Path.of(args[0]), failures);
        System.out.println("OnePublicNameCheck: " + dumps + " ABI dumps looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("OnePublicNameCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int run(Path root, List<String> failures) throws IOException {
        Map<String, TreeSet<String>> allow = new TreeMap<>();
        Path allowFile = root.resolve(ALLOW);
        if (Files.isRegularFile(allowFile)) {
            for (String line : Files.readAllLines(allowFile)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] parts = t.split("\\s+", 3);
                if (parts.length < 3 || parts[2].isBlank()) {
                    failures.add(ALLOW + ": " + parts[0] + " needs `Name module,module reason`");
                    continue;
                }
                TreeSet<String> modules = new TreeSet<>(List.of(parts[1].split(",")));
                if (modules.size() < 2) failures.add(ALLOW + ": " + parts[0] + " names fewer than two modules");
                if (allow.put(parts[0], modules) != null) failures.add(ALLOW + ": " + parts[0] + " is listed twice");
            }
        }
        List<Path> dumps = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 4)) {
            walk.filter(p -> p.toString().endsWith(".klib.api")).filter(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                return !rel.startsWith("docs/") && (rel.startsWith("api/macos/") || rel.matches("[^/]+/api/macos/[^/]+"));
            }).sorted().forEach(dumps::add);
        }
        Map<String, Map<String, TreeSet<String>>> byName = new TreeMap<>();
        for (Path dump : dumps) {
            String rel = root.relativize(dump).toString().replace('\\', '/');
            String module = rel.startsWith("api/") ? ROOT : rel.substring(0, rel.indexOf('/'));
            for (String line : Files.readAllLines(dump)) {
                if (line.isEmpty() || line.charAt(0) == ' ' || line.charAt(0) == '/' || line.charAt(0) == '}') continue;
                Matcher c = CLASS.matcher(line);
                if (!c.find()) continue;
                String full = c.group(1);
                int slash = full.lastIndexOf('/');
                if (slash < 0) continue;
                String name = full.substring(slash + 1);
                if (name.indexOf('.') >= 0) continue;
                byName.computeIfAbsent(name, k -> new TreeMap<>()).computeIfAbsent(module, k -> new TreeSet<>()).add(full.substring(0, slash));
            }
        }
        for (Map.Entry<String, Map<String, TreeSet<String>>> e : byName.entrySet()) {
            String name = e.getKey();
            TreeSet<String> modules = new TreeSet<>(e.getValue().keySet());
            if (modules.size() < 2) continue;
            TreeSet<String> listed = allow.get(name);
            if (listed == null) {
                failures.add(name + " is a public top-level name in " + modules.size() + " modules (" + where(e.getValue())
                    + "): rename one, remove one, or add a line `" + name + " " + String.join(",", modules) + " <why they are two ideas>` to " + ALLOW);
            } else if (!listed.equals(modules)) {
                failures.add(ALLOW + ": " + name + " is public in " + modules + " but the line names " + listed + ": a new double, or one gone: fix the line");
            }
        }
        for (String name : allow.keySet()) {
            Map<String, TreeSet<String>> found = byName.get(name);
            if (found == null || found.size() < 2) failures.add(ALLOW + ": " + name + " is no longer public in two modules: drop the line");
        }
        if (dumps.isEmpty()) failures.add("no ABI dump found; refusing to pass an empty scan");
        return dumps.size();
    }

    static String where(Map<String, TreeSet<String>> modules) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, TreeSet<String>> m : modules.entrySet()) parts.add(m.getKey() + " " + String.join("+", m.getValue()));
        return String.join("; ", parts);
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path tmp = Files.createTempDirectory("one-public-name");
        String a = "// Rendering options: []\nfinal class com.a/Alpha : kotlin/Any { // x\n    final fun toString(): kotlin/String // x\n}\n"
            + "final class com.a.inner/Alpha { // x\n}\n"
            + "final class com.a/Outer { // x\n    final class Alpha { // nested: not top-level\n    }\n}\n";
        String b = "final class com.b/Beta : kotlin/Any { // x\n}\n";
        write(tmp, "a/api/macos/a.klib.api", a);
        write(tmp, "b/api/macos/b.klib.api", b);
        write(tmp, "api/macos/socket.klib.api", "final class com.r/Gamma { // x\n}\n");
        write(tmp, "docs/old/api/macos/old.klib.api", "final class com.x/Alpha { // an old dump is not looked at\n}\n");
        write(tmp, ALLOW, "# two ideas on purpose\n");
        expect(tmp, "a clean tree: one package of one module may repeat a name, a nested type is not top-level", 0, "");
        write(tmp, "b/api/macos/b.klib.api", b + "final class com.b/Alpha { // x\n}\n");
        expect(tmp, "a planted double", 1, "Alpha is a public top-level name in 2 modules");
        write(tmp, "b/api/macos/b.klib.api", b + "sealed interface <#A: kotlin/Any?> com.b/Alpha { // x\n}\n");
        expect(tmp, "a generic sealed interface is a name too", 1, "Alpha is a public top-level name");
        write(tmp, ALLOW, "Alpha a,b the first is a value, the second a state\n");
        expect(tmp, "an allowed double", 0, "");
        write(tmp, "api/macos/socket.klib.api", "final class com.r/Gamma { // x\n}\nfinal object com.r/Alpha { // x\n}\n");
        expect(tmp, "a third module on an allowed name", 1, "a new double, or one gone");
        write(tmp, ALLOW, "Alpha (root),a,b the first is a value, the second a state, the third an object\n");
        expect(tmp, "an allowed double of three", 0, "");
        write(tmp, "api/macos/socket.klib.api", "final class com.r/Gamma { // x\n}\n");
        write(tmp, ALLOW, "Alpha a,b why\nGone a,b the double is gone\n");
        expect(tmp, "a stale allow entry", 1, "Gone is no longer public in two modules");
        write(tmp, ALLOW, "Alpha a,b\n");
        expect(tmp, "an allow entry without a reason", 2, "needs `Name module,module reason`");
        write(tmp, ALLOW, "Alpha a why\n");
        expect(tmp, "an allow entry naming one module", 2, "names fewer than two modules");
        write(tmp, ALLOW, "Alpha a,b why\nAlpha a,b again\n");
        expect(tmp, "an allow entry listed twice", 1, "is listed twice");
        expect(Files.createTempDirectory("one-public-name-empty"), "no dumps", 1, "refusing to pass an empty scan");
        System.out.println("OnePublicNameCheck selftest: every rule catches its planted violation, clean tree passes");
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
