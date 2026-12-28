import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Every Android library that has to carry a baseline profile carries one, and a profile names only what its AAR holds.
 *
 *     java scripts/BaselineProfileClassesCheck.java --repo <maven repository directory> --modules <baseline-profile-modules.txt> [--version <v>]
 *     java scripts/BaselineProfileClassesCheck.java --selftest
 *
 * The modules are the lines of benchmarks/android-app/baseline-profile-modules.txt (`<gradle path> <artifactId>`): the ONE place that
 * says which AARs carry a profile. For each, the AAR of the staged repository (`com/ditchoom/<artifactId>/<version>/<artifactId>-<version>.aar`) must
 * hold `baseline-prof.txt`, it must hold at least one rule, and the class of every rule must be a class of the AAR's own classes.jar. Red for
 * a module whose AAR is missing, has no profile, an empty one, or a rule for a class that is not in it (a profile that went stale: a class
 * that was renamed or moved leaves its rules naming nothing, and ART ignores them without a word). Without --version the newest version found
 * is read. A repository without any of the named AARs is red: a path that changed cannot make the check pass by looking at nothing.
 */
public final class BaselineProfileClassesCheck {
    static final String PROFILE = "baseline-prof.txt";

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) System.exit(selfTest());
        Path repo = null;
        Path modules = null;
        String version = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--repo" -> repo = Path.of(args[++i]);
                case "--modules" -> modules = Path.of(args[++i]);
                case "--version" -> version = args[++i];
                default -> usage();
            }
        }
        if (repo == null || modules == null) usage();
        List<String> artifacts = artifacts(modules);
        List<String> problems = new ArrayList<>();
        int rules = 0;
        for (String artifact : artifacts) {
            Path aar = aarOf(repo, artifact, version);
            if (aar == null) {
                problems.add(artifact + ": no AAR under " + repo + " (the module list names it, so a release must stage it)");
                continue;
            }
            int[] n = new int[1];
            check(repo, aar, problems, n);
            rules += n[0];
        }
        if (!problems.isEmpty()) {
            System.err.println("BaselineProfileClassesCheck (" + problems.size() + "):");
            for (String p : problems) System.err.println("  - " + p);
            System.exit(1);
        }
        System.out.println("BaselineProfileClassesCheck: " + artifacts.size() + " AARs, each carries a profile (" + rules + " rules), every rule names a class of its AAR");
    }

    static void usage() {
        System.err.println("usage: BaselineProfileClassesCheck --repo <dir> --modules <baseline-profile-modules.txt> [--version <v>] | --selftest");
        System.exit(2);
    }

    /** The artifactIds of the module list: the second column of every line that is not a comment. */
    static List<String> artifacts(Path modules) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(modules)) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] cols = t.split("\\s+");
            if (cols.length < 2) throw new IOException(modules + ": a line is `<gradle path> <artifactId>`, got: " + line);
            out.add(cols[1]);
        }
        if (out.isEmpty()) throw new IOException(modules + " names no module: nothing would be checked");
        return out;
    }

    /** The AAR of [artifact] in [repo]: of [version], or the newest version directory that holds one. */
    static Path aarOf(Path repo, String artifact, String version) throws IOException {
        Path dir = repo.resolve("com/ditchoom").resolve(artifact);
        if (!Files.isDirectory(dir)) return null;
        if (version != null) {
            Path p = dir.resolve(version).resolve(artifact + "-" + version + ".aar");
            return Files.isRegularFile(p) ? p : null;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .map(v -> v.resolve(artifact + "-" + v.getFileName() + ".aar"))
                    .filter(Files::isRegularFile)
                    .findFirst()
                    .orElse(null);
        }
    }

    static void check(Path repo, Path aar, List<String> problems, int[] ruleCount) throws IOException {
        String name = repo.relativize(aar).toString();
        try (ZipFile zip = new ZipFile(aar.toFile())) {
            ZipEntry profile = zip.getEntry(PROFILE);
            if (profile == null) {
                problems.add(name + ": no " + PROFILE + " in the AAR (the release was staged without the generated profile)");
                return;
            }
            String text;
            try (InputStream in = zip.getInputStream(profile)) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            List<String> rules = new ArrayList<>();
            for (String line : text.split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) rules.add(line);
            }
            if (rules.isEmpty()) {
                problems.add(name + ": " + PROFILE + " has no rule");
                return;
            }
            Set<String> classes = classesOf(zip);
            if (classes.isEmpty()) {
                problems.add(name + ": no class in classes.jar to match the profile against");
                return;
            }
            List<String> missing = new ArrayList<>();
            for (String rule : rules) {
                String cls = classOf(rule);
                if (cls == null) {
                    missing.add(rule + " (not a rule: [flags]Lpkg/Class;[->member])");
                } else if (!classes.contains(cls)) {
                    missing.add(rule);
                }
            }
            ruleCount[0] = rules.size();
            if (!missing.isEmpty()) {
                StringBuilder sb = new StringBuilder(name + ": " + missing.size() + " of " + rules.size() + " rules name a class that is not in the AAR, for example");
                for (int i = 0; i < Math.min(3, missing.size()); i++) sb.append("\n      ").append(missing.get(i));
                problems.add(sb.toString());
            }
        }
    }

    /** The class a profile line names: everything between the flags and the first ';', as the internal name (pkg/Class). */
    static String classOf(String rule) {
        int i = 0;
        while (i < rule.length() && "HSP".indexOf(rule.charAt(i)) >= 0) i++;
        if (i >= rule.length() || rule.charAt(i) != 'L') return null;
        int end = rule.indexOf(';', i);
        if (end < 0) return null;
        return rule.substring(i + 1, end);
    }

    static Set<String> classesOf(ZipFile aar) throws IOException {
        Set<String> names = new HashSet<>();
        ZipEntry jar = aar.getEntry("classes.jar");
        if (jar == null) return names;
        try (ZipInputStream in = new ZipInputStream(aar.getInputStream(jar))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String n = e.getName();
                if (n.endsWith(".class")) names.add(n.substring(0, n.length() - ".class".length()));
            }
        }
        return names;
    }

    // ── self-test ─────────────────────────────────────────────────────────────────────────────────────────────────────

    static byte[] jar(String... classes) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (String c : classes) {
                z.putNextEntry(new ZipEntry(c + ".class"));
                z.write(new byte[] {(byte) 0xCA, (byte) 0xFE});
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    static void aar(Path file, String profile, String... classes) throws IOException {
        Files.createDirectories(file.getParent());
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(file))) {
            z.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            z.write("<manifest/>".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("classes.jar"));
            z.write(jar(classes));
            z.closeEntry();
            if (profile != null) {
                z.putNextEntry(new ZipEntry(PROFILE));
                z.write(profile.getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
    }

    static List<String> run(Path repo, Path modules) throws IOException {
        List<String> problems = new ArrayList<>();
        for (String artifact : artifacts(modules)) {
            Path aar = aarOf(repo, artifact, null);
            if (aar == null) {
                problems.add(artifact + ": no AAR");
                continue;
            }
            check(repo, aar, problems, new int[1]);
        }
        return problems;
    }

    static int selfTest() throws IOException {
        int failures = 0;
        Path dir = Files.createTempDirectory("baseline-profile-classes-check");
        try {
            Path modules = dir.resolve("modules.txt");
            Files.writeString(modules, "# comment\n:io\tio-android\n:tcp\ttcp-android\n");
            String good = "# header\nLcom/x/Io;\nHSPLcom/x/Io;->run()V\n";
            aar(dir.resolve("com/ditchoom/io-android/1/io-android-1.aar"), good, "com/x/Io");
            aar(dir.resolve("com/ditchoom/tcp-android/1/tcp-android-1.aar"), "Lcom/x/Tcp;->read()V\n", "com/x/Tcp", "com/x/Other");
            if (!run(dir, modules).isEmpty()) { System.err.println("selftest: red on two AARs that carry a profile of their own classes: " + run(dir, modules)); failures++; }

            aar(dir.resolve("com/ditchoom/tcp-android/1/tcp-android-1.aar"), null, "com/x/Tcp");
            List<String> none = run(dir, modules);
            if (none.size() != 1 || !none.get(0).contains("tcp-android-1.aar: no baseline-prof.txt")) { System.err.println("selftest: an AAR without a profile was not named: " + none); failures++; }

            aar(dir.resolve("com/ditchoom/tcp-android/1/tcp-android-1.aar"), "# only a header\n\n", "com/x/Tcp");
            List<String> empty = run(dir, modules);
            if (empty.size() != 1 || !empty.get(0).contains("has no rule")) { System.err.println("selftest: an empty profile was not named: " + empty); failures++; }

            aar(dir.resolve("com/ditchoom/tcp-android/1/tcp-android-1.aar"), "Lcom/x/Tcp;\nLcom/x/Renamed;->go()V\n", "com/x/Tcp");
            List<String> stale = run(dir, modules);
            if (stale.size() != 1 || !stale.get(0).contains("1 of 2 rules name a class that is not in the AAR") || !stale.get(0).contains("Lcom/x/Renamed;")) {
                System.err.println("selftest: a rule for a class that is not in the AAR was not named: " + stale);
                failures++;
            }

            Files.delete(dir.resolve("com/ditchoom/tcp-android/1/tcp-android-1.aar"));
            List<String> absent = run(dir, modules);
            if (absent.size() != 1 || !absent.get(0).contains("tcp-android: no AAR")) { System.err.println("selftest: a missing AAR was not named: " + absent); failures++; }

            if (!"com/x/Io".equals(classOf("HSPLcom/x/Io;->run()V")) || !"a/B".equals(classOf("La/B;")) || classOf("garbage") != null) { System.err.println("selftest: classOf"); failures++; }
        } finally {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        if (failures == 0) System.out.println("BaselineProfileClassesCheck selftest ok");
        return failures == 0 ? 0 : 1;
    }
}
