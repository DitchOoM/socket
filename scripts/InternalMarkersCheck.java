import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The internal opt-in markers in production sources only go down.
 *
 *     java scripts/InternalMarkersCheck.java <repository root>
 *     java scripts/InternalMarkersCheck.java --selftest
 *     java scripts/InternalMarkersCheck.java --print <repository root>     (the lines for scripts/internal-markers-baseline.txt)
 *
 * A published module needs no `Internal...Api` of another one: what two modules share is either public, or one of them owns it, or it is
 * a piece of an engine (`@EngineApi`). Every use of such a marker in a production source (`*Main/`, `main/`) is counted by module and marker: the
 * annotation on a declaration, `@SubclassOptInRequired(...)`, `@OptIn(...)` and `@file:OptIn(...)` alike. A module's `build.gradle.kts` is read too, for the markers it opts in to (counted as `module[build]`). Imports, comments, and the
 * declaration of the marker itself are not counted. scripts/internal-markers-baseline.txt holds a line `module marker count` for each
 * pair that still has some. A count above its line fails, so does a pair that has no line. A count below its line fails too, until the line
 * is lowered (or removed at zero): the list only shrinks, and a shrink shows in the diff that made it.
 */
public class InternalMarkersCheck {
    static final String BASELINE = "scripts/internal-markers-baseline.txt";
    static final Pattern MARKER = Pattern.compile("\\bInternal[A-Z][A-Za-z]*Api\\b");
    static final Pattern DECLARES = Pattern.compile("\\bannotation\\s+class\\s+(Internal[A-Z][A-Za-z]*Api)\\b");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        boolean print = args.length == 2 && args[0].equals("--print");
        if (!print && args.length != 1) {
            System.err.println("usage: InternalMarkersCheck <repository root> | --print <repository root> | --selftest");
            System.exit(2);
        }
        Path root = Path.of(args[print ? 1 : 0]);
        Map<String, Integer> counts = count(root);
        if (print) {
            for (Map.Entry<String, Integer> e : counts.entrySet()) System.out.println(e.getKey() + " " + e.getValue());
            return;
        }
        List<String> failures = new ArrayList<>();
        compare(counts, baseline(root), failures);
        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        System.out.println("InternalMarkersCheck: " + total + " uses of an internal marker in production sources");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("InternalMarkersCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static boolean production(String rel) {
        if (!rel.endsWith(".kt")) return false;
        if (rel.startsWith("build/") || rel.contains("/build/") || rel.startsWith(".")) return false;
        return rel.contains("/src/") && (rel.matches(".*/src/[A-Za-z0-9]*[Mm]ain/.*") || rel.contains("/src/main/") || rel.matches(".*/src/[A-Za-z0-9]*NativeImpl/.*"));
    }

    /** A module's own build script: a marker it opts in to for the whole module is a use, counted as `<module>[build]`. */
    static boolean buildScript(String rel) {
        return rel.equals("build.gradle.kts") || (rel.endsWith("/build.gradle.kts") && !rel.startsWith(".") && !rel.contains("/build/") && !rel.startsWith("build-logic/"));
    }

    static String module(String rel) {
        int at = rel.indexOf("/src/");
        return at < 0 ? "root" : rel.substring(0, at);
    }

    /** `module marker` to the number of uses. */
    static Map<String, Integer> count(Path root) throws IOException {
        Map<String, Integer> out = new TreeMap<>();
        Set<String> ours = declared(root);
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                boolean build = buildScript(rel);
                if (!production(rel) && !build) continue;
                String mod = build ? (rel.equals("build.gradle.kts") ? "root" : rel.substring(0, rel.length() - "/build.gradle.kts".length())) + "[build]" : module(rel);
                for (String line : Files.readAllLines(p)) {
                    String t = line.strip();
                    if (t.startsWith("import ") || t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) continue;
                    if (DECLARES.matcher(line).find()) continue;
                    Matcher m = MARKER.matcher(line);
                    while (m.find()) if (ours.contains(m.group())) out.merge(mod + " " + m.group(), 1, Integer::sum);
                }
            }
        }
        return out;
    }

    /** The markers this repository declares: an `Internal...Api` of another library (buffer's, the coroutines') is not ours to count. */
    static Set<String> declared(Path root) throws IOException {
        Set<String> out = new TreeSet<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!rel.endsWith(".kt") || rel.startsWith("build/") || rel.contains("/build/") || rel.startsWith(".")) continue;
                for (String line : Files.readAllLines(p)) {
                    Matcher m = DECLARES.matcher(line);
                    if (m.find()) out.add(m.group(1));
                }
            }
        }
        return out;
    }

    static Map<String, Integer> baseline(Path root) throws IOException {
        Map<String, Integer> out = new TreeMap<>();
        Path file = root.resolve(BASELINE);
        if (!Files.isRegularFile(file)) return out;
        for (String line : Files.readAllLines(file)) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] f = t.split("\\s+");
            out.put(f[0] + " " + f[1], Integer.parseInt(f[2]));
        }
        return out;
    }

    static void compare(Map<String, Integer> counts, Map<String, Integer> base, List<String> failures) {
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            Integer allowed = base.get(e.getKey());
            if (allowed == null) failures.add(e.getKey() + ": " + e.getValue() + " use(s) and no line in " + BASELINE + ": a new use of an internal marker in a production source");
            else if (e.getValue() > allowed) failures.add(e.getKey() + ": " + e.getValue() + " uses, " + BASELINE + " allows " + allowed);
            else if (e.getValue() < allowed) failures.add(e.getKey() + ": " + e.getValue() + " uses, fewer than the " + allowed + " in " + BASELINE + ": lower the line");
        }
        for (Map.Entry<String, Integer> e : base.entrySet()) {
            if (!counts.containsKey(e.getKey())) failures.add(BASELINE + ": `" + e.getKey() + "` has no use any more: remove the line");
        }
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path dir = Files.createTempDirectory("internalmarkers");
        Path src = dir.resolve("m/src/commonMain/kotlin/A.kt");
        Files.createDirectories(src.getParent());
        Files.createDirectories(dir.resolve("scripts"));
        Path test = dir.resolve("m/src/commonTest/kotlin/B.kt");
        Files.createDirectories(test.getParent());
        Files.writeString(dir.resolve("m/src/commonMain/kotlin/S.kt"), "annotation class InternalSocketApi\n");
        Files.writeString(test, "@InternalIoApi\nclass T\n@OptIn(InternalIoApi::class)\nval x = 1\n");
        Files.writeString(src,
            "import com.ditchoom.io.InternalIoApi\n// @InternalIoApi\n/** [InternalIoApi] */\n@InternalIoApi\nclass A\n"
                + "@OptIn(InternalIoApi::class, InternalSocketApi::class)\nval y = 1\n@SubclassOptInRequired(InternalIoApi::class)\ninterface I\n"
                + "public annotation class InternalIoApi\n@OptIn(InternalBufferApi::class)\nval w = 1\n");
        expect(dir, "m InternalIoApi 3\nm InternalSocketApi 1\n", 0, "");
        expect(dir, "m InternalIoApi 4\nm InternalSocketApi 1\n", 1, "lower the line");
        expect(dir, "m InternalIoApi 2\nm InternalSocketApi 1\n", 1, "allows 2");
        expect(dir, "m InternalIoApi 3\n", 1, "no line");
        expect(dir, "m InternalIoApi 3\nm InternalSocketApi 1\nm InternalQuicApi 1\n", 1, "no use any more");
        expect(dir, "m InternalIoApi 3\nm InternalSocketApi 2\n", 1, "lower the line");
        Files.writeString(dir.resolve("m/build.gradle.kts"), "languageSettings.optIn(\"x.InternalSocketApi\")\n// optIn(\"x.InternalIoApi\")\n");
        Map<String, Integer> built = count(dir);
        if (!Integer.valueOf(1).equals(built.get("m[build] InternalSocketApi")) || built.containsKey("m[build] InternalIoApi")) fail("a build script's opt-in: " + built);
        Files.delete(dir.resolve("m/build.gradle.kts"));
        Files.writeString(src, "val z = 1\n");
        expect(dir, "", 0, "");
        System.out.println("InternalMarkersCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void expect(Path dir, String baseline, int failures, String mention) throws IOException {
        Files.writeString(dir.resolve(BASELINE), baseline);
        List<String> got = new ArrayList<>();
        compare(count(dir), baseline(dir), got);
        if (got.size() != failures || (failures > 0 && !got.get(0).contains(mention))) fail(baseline + ": expected " + failures + ", got " + got);
    }

    static void fail(String what) {
        System.err.println("selftest FAILED: " + what);
        System.exit(1);
    }
}
