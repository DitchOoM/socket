import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * No resource path is shipped by two artifacts: an Android app that uses two of them cannot be built.
 *
 *     java scripts/ResourceClashCheck.java <jar-or-aar> [<jar-or-aar> ...]
 *     java scripts/ResourceClashCheck.java --repo <maven repository directory>
 *     java scripts/ResourceClashCheck.java --selftest
 *
 * Android's `mergeJavaResource` and `mergeJniLibFolders` stop with "N files found with path ..." when two libraries carry the same path
 * (run 50996946971: `META-INF/third-party/ietf-rfc.md` in http-core, http2 and http3). A jvm app on the class path takes one of the
 * two files without a word, so the clash is as real there and nobody sees it. Every artifact therefore keeps its files under a path of
 * its own (a notice goes to `META-INF/third-party/<artifact id>/<file>`).
 *
 * What is read, per platform (jars are compared with jars, aars with aars; the jar and the aar of ONE artifact are alternatives):
 *   - jar: every file entry.
 *   - aar: every file entry of `classes.jar` and `libs/*.jar` (Android merges those as Java resources), `jni/<abi>/<lib>` (as
 *     `lib/<abi>/<lib>`) and `assets/**`. Not read: `res/` (Android merges resources by name with its own rules), `AndroidManifest.xml`
 *     (manifest merger), `proguard.txt` and `baseline-prof.txt` (the consumer rules and baseline profiles are concatenated).
 *
 * Paths that may be in many artifacts, each for a reason:
 *   - `META-INF/MANIFEST.MF`: dropped by every packager.
 *   - `META-INF/services/*`: Android merges service files (AGP's default merge list) and the JVM reads all of them.
 *   - the licence names Android excludes by default (`META-INF/LICENSE`, `LICENSE.txt`, `NOTICE`, `NOTICE.txt`, `DEPENDENCIES`) are
 *     NOT listed here: shipping one would be a clash that Android hides by deleting it, which is worse for a licence. Use a path of
 *     your own.
 */
public final class ResourceClashCheck {
    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) System.exit(selfTest());
        List<Path> files = new ArrayList<>();
        if (args.length == 2 && args[0].equals("--repo")) {
            files.addAll(consumable(Path.of(args[1])));
        } else {
            for (String a : args) files.add(Path.of(a));
        }
        List<String> problems = check(files);
        if (!problems.isEmpty()) {
            System.err.println("ResourceClashCheck (" + problems.size() + "):");
            for (String p : problems) System.err.println("  - " + p);
            System.exit(1);
        }
        System.out.println("ResourceClashCheck: " + files.size() + " files, no resource path shipped by two artifacts");
    }

    /**
     * The files a jvm or an Android app can take from a Maven repository: read from each `.module` file, the files of its runtime
     * variants for `jvm`, `androidJvm` and plain Java (no Kotlin platform attribute). Klibs, js and the metadata jars never reach
     * an app's class path and are not read.
     */
    static List<Path> consumable(Path repo) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> modules;
        try (Stream<Path> s = Files.walk(repo)) {
            modules = s.filter(p -> p.getFileName().toString().endsWith(".module")).sorted().toList();
        }
        for (Path module : modules) {
            Object root = new Json(Files.readString(module)).value();
            for (Object variant : list(get(root, "variants"))) {
                Object attrs = get(variant, "attributes");
                Object platform = get(attrs, "org.jetbrains.kotlin.platform.type");
                Object usage = get(attrs, "org.gradle.usage");
                boolean runtime = "java-runtime".equals(usage);
                if (!runtime || !(platform == null || platform.equals("jvm") || platform.equals("androidJvm"))) continue;
                for (Object file : list(get(variant, "files"))) {
                    Path p = module.resolveSibling(String.valueOf(get(file, "url"))).normalize();
                    String n = p.getFileName().toString();
                    boolean binary = n.endsWith(".jar") || n.endsWith(".aar");
                    boolean docs = n.endsWith("-sources.jar") || n.endsWith("-javadoc.jar");
                    if (binary && !docs && Files.isRegularFile(p) && !out.contains(p)) out.add(p);
                }
            }
        }
        return out;
    }

    static Object get(Object o, String key) {
        return o instanceof Map<?, ?> m ? m.get(key) : null;
    }

    static List<?> list(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    /** Just enough JSON for a Gradle module file: objects, arrays, strings, and bare words kept as strings. */
    static final class Json {
        private final String s;
        private int i;

        Json(String s) {
            this.s = s;
        }

        Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                i++;
                ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws();
                    String k = string();
                    ws();
                    i++; // ':'
                    m.put(k, value());
                    ws();
                    if (s.charAt(i++) == '}') return m;
                }
            }
            if (c == '[') {
                List<Object> l = new ArrayList<>();
                i++;
                ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i++) == ']') return l;
                }
            }
            if (c == '"') return string();
            int start = i;
            while (i < s.length() && ",]} \n\r\t".indexOf(s.charAt(i)) < 0) i++;
            return s.substring(start, i);
        }

        private String string() {
            StringBuilder b = new StringBuilder();
            i++; // opening quote
            while (s.charAt(i) != '"') {
                char c = s.charAt(i++);
                if (c == '\\') {
                    char n = s.charAt(i++);
                    if (n == 'u') { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                    else b.append(n == 'n' ? '\n' : n == 't' ? '\t' : n);
                } else b.append(c);
            }
            i++;
            return b.toString();
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }
    }

    static boolean mayRepeat(String path) {
        return path.equals("META-INF/MANIFEST.MF") || (path.startsWith("META-INF/services/") && path.indexOf('/', 18) < 0);
    }

    static List<String> check(List<Path> files) throws IOException {
        // platform -> path -> artifacts
        Map<String, Map<String, List<String>>> byPlatform = new TreeMap<>();
        for (Path f : files) {
            String name = f.getFileName().toString();
            boolean aar = name.endsWith(".aar");
            Map<String, List<String>> paths = byPlatform.computeIfAbsent(aar ? "aar" : "jar", k -> new TreeMap<>());
            for (String p : resourcePaths(f, aar)) {
                if (!mayRepeat(p)) paths.computeIfAbsent(p, k -> new ArrayList<>()).add(artifact(f));
            }
        }
        List<String> problems = new ArrayList<>();
        byPlatform.forEach((platform, paths) -> paths.forEach((path, in) -> {
            List<String> distinct = in.stream().distinct().toList();
            if (distinct.size() > 1) problems.add(platform + "s share " + path + ": " + String.join(", ", distinct));
        }));
        return problems;
    }

    /** `<artifact id>-<version>[-classifier].jar` kept as the file name; in a repository the directory two levels up is the artifact. */
    static String artifact(Path f) {
        Path version = f.getParent();
        Path id = version == null ? null : version.getParent();
        return id != null && f.getFileName().toString().startsWith(id.getFileName() + "-")
            ? id.getFileName() + "/" + f.getFileName() : f.getFileName().toString();
    }

    static List<String> resourcePaths(Path file, boolean aar) throws IOException {
        List<String> out = new ArrayList<>();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName();
                if (!aar) {
                    out.add(n);
                } else if (n.equals("classes.jar") || (n.startsWith("libs/") && n.endsWith(".jar"))) {
                    try (InputStream in = zip.getInputStream(e); JarInputStream jar = new JarInputStream(in)) {
                        for (ZipEntry j; (j = jar.getNextEntry()) != null; ) {
                            if (!j.isDirectory()) out.add(j.getName());
                        }
                    }
                } else if (n.startsWith("jni/")) {
                    out.add("lib/" + n.substring(4));
                } else if (n.startsWith("assets/")) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    // ---- self test

    static void jar(Path file, String... entries) throws IOException {
        try (OutputStream out = Files.newOutputStream(file); JarOutputStream jar = new JarOutputStream(out)) {
            for (String e : entries) {
                jar.putNextEntry(new JarEntry(e));
                jar.write("x".getBytes(StandardCharsets.UTF_8));
                jar.closeEntry();
            }
        }
    }

    static void aar(Path file, String classesJarEntry, String... others) throws IOException {
        Path inner = Files.createTempFile("classes", ".jar");
        jar(inner, classesJarEntry);
        try (OutputStream out = Files.newOutputStream(file); JarOutputStream zip = new JarOutputStream(out)) {
            zip.putNextEntry(new JarEntry("classes.jar"));
            zip.write(Files.readAllBytes(inner));
            zip.closeEntry();
            for (String e : others) {
                zip.putNextEntry(new JarEntry(e));
                zip.write("x".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        Files.delete(inner);
    }

    static int selfTest() throws IOException {
        Path d = Files.createTempDirectory("resource-clash-check");
        int failures = 0;
        Path a = d.resolve("a.jar"), b = d.resolve("b.jar"), c = d.resolve("c.jar");
        jar(a, "x/A.class", "META-INF/third-party/a/n.md", "META-INF/MANIFEST.MF", "META-INF/services/x.Spi");
        jar(b, "x/B.class", "META-INF/third-party/b/n.md", "META-INF/MANIFEST.MF", "META-INF/services/x.Spi");
        failures += expect("own paths, a service file and a manifest pass", check(List.of(a, b)), List.of());
        jar(c, "META-INF/third-party/a/n.md");
        failures += expect("one notice path in two jars fails", check(List.of(a, c)),
            List.of("jars share META-INF/third-party/a/n.md: a.jar, c.jar"));
        Path e = d.resolve("e.jar");
        jar(e, "META-INF/third-party/a/n.md", "META-INF/proguard/x.pro");
        failures += expect("the same file twice in ONE artifact is no clash", check(List.of(e, e)), List.of());
        Path p = d.resolve("p.aar"), q = d.resolve("q.aar");
        aar(p, "META-INF/third-party/n.md", "jni/arm64-v8a/libx.so", "proguard.txt", "assets/t.txt");
        aar(q, "META-INF/third-party/n.md", "jni/arm64-v8a/libx.so", "proguard.txt", "assets/t.txt");
        failures += expect("aars share classes.jar resources, a native library and an asset (not proguard.txt)", check(List.of(p, q)),
            List.of("aars share META-INF/third-party/n.md: p.aar, q.aar", "aars share assets/t.txt: p.aar, q.aar",
                "aars share lib/arm64-v8a/libx.so: p.aar, q.aar"));
        failures += expect("a jar and an aar are not compared with each other", check(List.of(c, p)), List.of());
        System.out.println(failures == 0 ? "selftest ok" : "selftest FAILED: " + failures);
        return failures == 0 ? 0 : 1;
    }

    static int expect(String what, List<String> got, List<String> want) {
        boolean ok = got.equals(want);
        System.out.println((ok ? "ok    " : "FAIL  ") + what + (ok ? "" : ": got " + got + ", want " + want));
        return ok ? 0 : 1;
    }
}
