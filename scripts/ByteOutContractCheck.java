import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Every production source file that gives a link its sends is held to the contract of every byte sink by a test.
 *
 *     java scripts/ByteOutContractCheck.java <repository root>
 *     java scripts/ByteOutContractCheck.java --selftest
 *
 * What a write does with the buffer it is lent is promised by the verb (`ByteOut.write`) and kept by what is under it. So a file of a
 * `src/&lt;set&gt;Main` or `src/appleNativeImpl` tree that overrides `scopedSends`, implements `WriteRoute` or extends `ScopedSends`
 * must be a line of `scripts/byte-outs.txt`, which names a test file and a name that must stand in that test file. A line whose
 * file is gone or implements none of them fails too. Finding no implementer at all is a failure.
 */
public class ByteOutContractCheck {
    static final String LIST = "scripts/byte-outs.txt";
    static final Pattern SOURCE = Pattern.compile("(.*/)?src/([A-Za-z0-9]*Main|appleNativeImpl)/.*\\.kt");
    // A supertype stands behind ` : ` or on a line of its own; a parameter's type behind `name: `.
    static final Pattern IMPLEMENTS = Pattern.compile(
        "override val scopedSends\\b|(?m)(?:\\s:|,|^)\\s*(?:WriteRoute\\s*(?:,|\\{|$)|(?:Scoped|Quic)Sends\\(\\)\\s*(?:,|\\{|$))");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: ByteOutContractCheck <repository root> | --selftest");
            System.exit(2);
        }
        Path root = Path.of(args[0]);
        Map<String, String> sources = new TreeMap<>();
        for (Path file : sources(root)) sources.put(name(root, file), Files.readString(file));
        List<String> problems = check(sources, Files.readAllLines(root.resolve(LIST)), test -> {
            Path file = root.resolve(test);
            return Files.isRegularFile(file) ? Files.readString(file) : null;
        });
        System.out.println("ByteOutContractCheck: " + sources.size() + " files scanned");
        problems.forEach(System.err::println);
        if (!problems.isEmpty()) {
            System.err.println("ByteOutContractCheck: " + problems.size() + " problem(s)");
            System.exit(1);
        }
    }

    interface Tests {
        /** The text of a test file, or null when there is none. */
        String text(String path) throws IOException;
    }

    static List<String> check(Map<String, String> sources, List<String> list, Tests tests) throws IOException {
        List<String> problems = new ArrayList<>();
        Map<String, String[]> listed = new TreeMap<>();
        for (String line : list) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\\|");
            for (int i = 0; i < parts.length; i++) parts[i] = parts[i].strip();
            if (parts.length != 3) problems.add(LIST + ": not `source | test | name`: " + line);
            else if (listed.put(parts[0], parts) != null) problems.add(LIST + ": " + parts[0] + " is there twice");
        }
        int found = 0;
        for (Map.Entry<String, String> source : sources.entrySet()) {
            if (!IMPLEMENTS.matcher(source.getValue()).find()) continue;
            found++;
            String[] line = listed.remove(source.getKey());
            if (line == null) {
                problems.add(source.getKey() + ": gives a link its sends and is not in " + LIST
                    + ": run ByteOutContract (:io-testkit) over it in a test and add the line");
                continue;
            }
            String test = tests.text(line[1]);
            if (test == null) problems.add(LIST + ": " + line[1] + " does not exist");
            else if (!test.contains(line[2])) problems.add(LIST + ": " + line[1] + " does not name " + line[2]);
        }
        for (String gone : listed.keySet()) problems.add(LIST + ": " + gone + " gives no link its sends (any more): remove the line");
        if (found == 0) problems.add("no implementer found; refusing to pass an empty scan");
        return problems;
    }

    static List<Path> sources(Path root) throws IOException {
        List<Path> projects = new ArrayList<>(List.of(root));
        try (Stream<Path> top = Files.list(root)) {
            top.filter(Files::isDirectory).sorted().forEach(projects::add);
        }
        List<Path> out = new ArrayList<>();
        for (Path project : projects) {
            Path src = project.resolve("src");
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> walk = Files.walk(src)) {
                walk.filter(Files::isRegularFile).filter(p -> SOURCE.matcher(name(root, p)).matches()).sorted().forEach(out::add);
            }
        }
        return out;
    }

    static String name(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    static void selftest() throws IOException {
        Map<String, String> tests = Map.of("t.kt", "class T : BidiStreamContract(pairs)");
        String good = "a.kt | t.kt | BidiStreamContract";
        List<String> implementers = List.of(
            "class A : ByteOut {\n    override val scopedSends: ScopedSends = sends\n}",
            "private inner class W : WriteRoute {",
            "object : WriteRoute, ThrownFailures {",
            ") : WriteRoute,\n    ThrownFailures {",
            ") :\n    ThrownFailures,\n    WriteRoute {",
            "class S : ScopedSends() {",
            ") : QuicSends(),\n    QuicSendStream {");
        for (String text : implementers) {
            expect(0, Map.of("a.kt", text), List.of("# a comment", "", good), tests, text);
            expect(1, Map.of("a.kt", text), List.of(), tests, "not listed: " + text);
        }
        Map<String, String> one = Map.of("a.kt", implementers.get(0));
        expect(1, one, List.of("a.kt | gone.kt | BidiStreamContract"), tests, "no test file");
        expect(1, one, List.of("a.kt | t.kt | ByteOutContract"), tests, "the test names another contract");
        expect(1, one, List.of(good, "b.kt | t.kt | BidiStreamContract"), tests, "a stale line");
        expect(1, one, List.of(good, good), tests, "a line twice");
        expect(2, one, List.of("a.kt | t.kt"), tests, "a line of two parts");
        expect(1, Map.of("a.kt", "class P(\n    private val route: WriteRoute,\n    val scopedSends: ScopedSends,\n)"), List.of(), tests, "takes one, is none");
        if (IMPLEMENTS.matcher("class P(\n    private val route: WriteRoute,\n)").find()) throw new AssertionError("a parameter is no implementer");
        System.out.println("ByteOutContractCheck: selftest passed");
    }

    static void expect(int problems, Map<String, String> sources, List<String> list, Map<String, String> tests, String what) throws IOException {
        List<String> got = check(sources, list, tests::get);
        if (got.size() != problems) throw new AssertionError(what + ": expected " + problems + " problem(s), got " + got);
    }
}
