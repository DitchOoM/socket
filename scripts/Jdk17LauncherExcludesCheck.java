import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A module whose build file keeps a list of jvmTest classes a JDK 17 launcher cannot load (the `jvmTestLauncher == "17"` branch with an
 * `exclude(...)`) must name in it every test class that refers to java.lang.foreign or to a class of the module's own java21 tier
 * (src/jvm21Main). A class left off the list fails on that lane with NoClassDefFoundError and the red shows only in CI. Reads sources, no build.
 *
 *   java scripts/Jdk17LauncherExcludesCheck.java [root]      java scripts/Jdk17LauncherExcludesCheck.java --selftest
 */
public class Jdk17LauncherExcludesCheck {
    static final Pattern BRANCH = Pattern.compile("jvmTestLauncher\"\\)\\.orNull\\s*==\\s*\"17\"\\)\\s*\\{\\s*exclude\\(([^)]*)\\)", Pattern.DOTALL);
    static final Pattern TYPE = Pattern.compile("(?m)^(?:\\w+\\s+)*?(?:class|object|interface)\\s+(\\w+)");
    static final Pattern TOP_CLASS = Pattern.compile("(?m)^(?:(?:internal|open|abstract|final|public)\\s+)*class\\s+(\\w+)");

    static List<String> problems(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        List<Path> modules;
        try (Stream<Path> s = Files.list(root)) {
            modules = s.filter(p -> Files.isRegularFile(p.resolve("build.gradle.kts"))).sorted().toList();
        }
        for (Path module : modules) {
            Matcher branch = BRANCH.matcher(Files.readString(module.resolve("build.gradle.kts")));
            if (!branch.find()) continue;
            List<String> listed = new ArrayList<>();
            Matcher q = Pattern.compile("\"\\*\\*/(\\w+)\\*\"").matcher(branch.group(1));
            while (q.find()) listed.add(q.group(1));
            Set<String> tier = new java.util.HashSet<>();
            Path newer = module.resolve("src/jvm21Main");
            if (Files.isDirectory(newer)) {
                try (Stream<Path> s = Files.walk(newer)) {
                    for (Path f : s.filter(Check::source).toList()) {
                        Matcher t = TYPE.matcher(Files.readString(f));
                        while (t.find()) tier.add(t.group(1));
                    }
                }
            }
            for (String set : List.of("jvmTest", "commonJvmTest")) {
                Path dir = module.resolve("src").resolve(set);
                if (!Files.isDirectory(dir)) continue;
                try (Stream<Path> s = Files.walk(dir)) {
                    for (Path f : s.filter(Check::source).toList()) {
                        String code = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", " ");
                        if (!code.contains("@Test")) continue;
                        String why = code.contains("java.lang.foreign") ? "java.lang.foreign" : null;
                        for (String name : tier) if (why == null && Pattern.compile("\\b" + name + "\\b").matcher(code).find()) why = name + " of src/jvm21Main";
                        if (why == null) continue;
                        String base = f.getFileName().toString().replaceAll("\\.\\w+$", "");
                        Matcher c = TOP_CLASS.matcher(code);
                        while (c.find()) {
                            String cls = c.group(1);
                            if (!(cls.equals(base) || cls.endsWith("Test") || cls.endsWith("Tests"))) continue;
                            if (!listed.contains(cls)) {
                                out.add(root.relativize(f) + ": class " + cls + " refers to " + why + " and is not in the JDK 17 exclude list of "
                                    + root.relativize(module.resolve("build.gradle.kts")));
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    static final class Check {
        static boolean source(Path p) {
            String n = p.getFileName().toString();
            return Files.isRegularFile(p) && (n.endsWith(".kt") || n.endsWith(".java"));
        }
    }

    static void selftest() throws IOException {
        Path root = Files.createTempDirectory("jdk17check");
        Files.createDirectories(root.resolve("m/src/jvm21Main"));
        Files.createDirectories(root.resolve("m/src/jvmTest"));
        Files.writeString(root.resolve("m/src/jvm21Main/Ffm.kt"), "package a\nclass FfmThing\n");
        Files.writeString(root.resolve("m/src/jvmTest/A.kt"), "package a\nimport java.lang.foreign.Arena\nclass ATest {\n @Test fun x() {}\n}\n");
        Files.writeString(root.resolve("m/src/jvmTest/B.kt"), "package a\nclass BTest {\n @Test fun x() { FfmThing() }\n}\nclass Helper\n");
        Files.writeString(root.resolve("m/src/jvmTest/C.kt"), "package a\nclass CTest {\n @Test fun x() {}\n}\n");
        String list = "if (providers.gradleProperty(\"jvmTestLauncher\").orNull == \"17\") {\n exclude(\n%s )\n}\n";
        Files.writeString(root.resolve("m/build.gradle.kts"), list.formatted("\"**/ATest*\","));
        List<String> red = problems(root);
        if (red.size() != 1 || !red.get(0).contains("BTest")) throw new AssertionError("expected only BTest red: " + red);
        Files.writeString(root.resolve("m/build.gradle.kts"), list.formatted("\"**/ATest*\", \"**/BTest*\","));
        if (!problems(root).isEmpty()) throw new AssertionError("expected green: " + problems(root));
        System.out.println("Jdk17LauncherExcludesCheck selftest: ok");
    }

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("--selftest")) { selftest(); return; }
        List<String> found = problems(Path.of(args.length > 0 ? args[0] : "."));
        found.forEach(System.out::println);
        System.out.println("Jdk17LauncherExcludesCheck: " + found.size() + " test classes missing from a JDK 17 exclude list");
        if (!found.isEmpty()) System.exit(1);
    }
}
