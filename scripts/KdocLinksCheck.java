import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A link in a KDoc leads somewhere: the name in `[TcpListener.serve]` is a name a reader of that file can follow.
 *
 *     java scripts/KdocLinksCheck.java <repository root>
 *     java scripts/KdocLinksCheck.java --selftest
 *
 * The compiler does not read a KDoc, so a rename leaves its old name in the texts: `TlsConfig.withClientIdentity` said that a connect answers
 * `ConnectionFailureReason`, a type that was gone for ten releases, and the read verbs were called `receiveEach` where they are `readEach`.
 * Read are the KDocs of the production sources (`src/*Main`, the platform and shared source sets beside them), not of tests, benchmarks and
 * probes. The first name of a link must stand in the code of the file's own package or in an import of the file, the type
 * of a full `com.ditchoom...` link is declared in that package, and each further name stands in the code of any production source. In `[text][target]` only the target is a name. Code is read without comments and
 * strings, so a name that only an old KDoc still says is not enough. What the JDK, Android or another library declares passes when the file imports
 * it, and is written in backticks otherwise. Dokka's own resolution is stricter; this needs no build. No list of exceptions: write a word that is no link in backticks.
 * A run that read no KDoc fails.
 */
public class KdocLinksCheck {
    static final Pattern SOURCE =
        Pattern.compile("(^|/)src/([A-Za-z0-9]*Main|main|appleNativeImpl|seatShared|loopShared)/.*\\.kt$");
    static final Pattern SKIPPED =
        Pattern.compile("(^|/)(build|\\.git|\\.gradle|node_modules|benchmarks|tools|test-shared|test-harness|build-logic|api-ksp|http-ksp|ios-probe)/");
    static final Pattern KDOC = Pattern.compile("/\\*\\*[\\s\\S]*?\\*/");
    static final Pattern LINK = Pattern.compile("\\[`?([A-Za-z_][\\w.]*)`?\\](?![(\\[\\w])");
    static final Pattern IDENT = Pattern.compile("\\b[A-Za-z_]\\w*\\b");
    static final Pattern TYPE = Pattern.compile("\\b(?:class|interface|object|typealias)\\s+([A-Za-z_]\\w*)");
    static final Pattern PACKAGE = Pattern.compile("(?m)^package\\s+([\\w.]+)");
    static final Pattern IMPORT = Pattern.compile("(?m)^import\\s+[\\w.]*?(\\w+)(?:\\s+as\\s+(\\w+))?\\s*$");
    static final Set<String> ROOTS = Set.of("com", "org", "kotlin", "kotlinx", "java", "javax", "android", "platform");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: KdocLinksCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int[] seen = run(Path.of(args[0]), failures);
        System.out.println("KdocLinksCheck: " + seen[0] + " files, " + seen[1] + " links");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("KdocLinksCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int[] run(Path root, List<String> failures) throws IOException {
        TreeMap<String, String> texts = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (SOURCE.matcher(rel).find() && !SKIPPED.matcher(rel).find()) texts.put(rel, Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        Map<String, Set<String>> inPackage = new HashMap<>();
        Map<String, String> packageOf = new HashMap<>();
        Set<String> anywhere = new HashSet<>();
        Set<String> ours = new HashSet<>();
        Set<String> full = new HashSet<>();
        for (Map.Entry<String, String> e : texts.entrySet()) {
            String code = stripped(e.getValue());
            Matcher p = PACKAGE.matcher(code);
            String name = p.find() ? p.group(1) : "";
            packageOf.put(e.getKey(), name);
            Set<String> here = inPackage.computeIfAbsent(name, k -> new HashSet<>());
            Matcher id = IDENT.matcher(IMPORT.matcher(code).replaceAll(""));
            while (id.find()) here.add(id.group());
            anywhere.addAll(here);
            Matcher t = TYPE.matcher(code);
            while (t.find()) {
                ours.add(t.group(1));
                full.add(name + "." + t.group(1));
            }
        }
        int links = 0;
        for (Map.Entry<String, String> e : texts.entrySet()) {
            String text = e.getValue();
            Set<String> imported = new HashSet<>();
            Matcher i = IMPORT.matcher(text);
            while (i.find()) {
                imported.add(i.group(1));
                if (i.group(2) != null) imported.add(i.group(2));
            }
            Set<String> here = inPackage.get(packageOf.get(e.getKey()));
            Matcher doc = KDOC.matcher(text);
            while (doc.find()) {
                Matcher link = LINK.matcher(withoutCode(doc.group()));
                while (link.find()) {
                    links++;
                    String gone = gone(link.group(1), here, imported, anywhere, ours, full);
                    if (gone.isEmpty()) continue;
                    long line = text.substring(0, doc.start() + link.start()).lines().count();
                    failures.add(e.getKey() + ":" + line + ": [" + link.group(1) + "]: " + gone + " is no name a reader can follow here");
                }
            }
        }
        if (links == 0) failures.add("no link was read under " + root);
        return new int[] {texts.size(), links};
    }

    /** The part of [link] that leads nowhere, or "". */
    static String gone(String link, Set<String> here, Set<String> imported, Set<String> anywhere, Set<String> ours, Set<String> full) {
        String[] parts = link.split("\\.");
        if (ROOTS.contains(parts[0])) {
            if (!link.startsWith("com.ditchoom.") || link.startsWith("com.ditchoom.buffer.")) return "";
            StringBuilder type = new StringBuilder(parts[0]);
            int n = 1;
            for (; n < parts.length && Character.isLowerCase(parts[n].charAt(0)); n++) type.append('.').append(parts[n]);
            // A function of a package (`com.ditchoom.io.read`): the name alone is looked for.
            if (n == parts.length || parts[n].equals(parts[n].toUpperCase())) return anywhere.contains(parts[parts.length - 1]) ? "" : parts[parts.length - 1];
            if (!full.contains(type.append('.').append(parts[n]).toString())) return parts[n];
            for (n++; n < parts.length; n++) if (!anywhere.contains(parts[n])) return parts[n];
            return "";
        }
        if (!here.contains(parts[0]) && !imported.contains(parts[0])) return parts[0];
        if (ours.contains(parts[0])) {
            for (int n = 1; n < parts.length; n++) if (!anywhere.contains(parts[n])) return parts[n];
        }
        return "";
    }

    /** [doc] with what stands in backticks, and every fence, blanked at its place: `list[i]` is no link. `[`name`]` stays one. */
    static String withoutCode(String doc) {
        StringBuilder b = new StringBuilder(doc);
        blank(b, Pattern.compile("```[\\s\\S]*?```"));
        blank(b, Pattern.compile("(?<!\\[)`[^`\\n]*`"));
        return b.toString();
    }

    static void blank(StringBuilder b, Pattern what) {
        Matcher m = what.matcher(b.toString());
        while (m.find()) for (int n = m.start(); n < m.end(); n++) if (b.charAt(n) != '\n') b.setCharAt(n, ' ');
    }

    /** The text without comments and string literals (their contents). */
    static String stripped(String s) {
        StringBuilder b = new StringBuilder(s.length());
        int i = 0, n = s.length();
        while (i < n) {
            if (s.startsWith("//", i)) {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (s.startsWith("/*", i)) {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else if (s.startsWith("\"\"\"", i)) {
                int end = s.indexOf("\"\"\"", i + 3);
                i = end < 0 ? n : end + 3;
            } else if (s.charAt(i) == '"') {
                i++;
                while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') i += s.charAt(i) == '\\' ? 2 : 1;
                i++;
            } else {
                b.append(s.charAt(i++));
            }
        }
        return b.toString();
    }

    // ---- self test

    static int bad;

    static void selftest() throws IOException {
        Path dir = Files.createTempDirectory("kdoc-links-check");
        String io = "io/src/commonMain/kotlin/In.kt";
        String tcp = "tcp/src/commonMain/kotlin/Tcp.kt";
        write(dir, io, "package com.ditchoom.io\nfun readEach() {}\nclass Lent { fun copy() {} }\n");
        write(dir, tcp, "package com.ditchoom.tcp\nimport com.ditchoom.io.readEach\n/** Read it with [readEach], see [Tcp.port] and [the port][Tcp.port]. */\nclass Tcp(val port: Int)\n");
        tree("a name of the package, of an import, and a member", dir, List.of());
        write(dir, tcp, "package com.ditchoom.tcp\n/** Read it with [readEach]. */\nclass Tcp\n");
        tree("a name of another package that is not imported", dir, List.of(tcp + ":2: [readEach]: readEach is no name a reader can follow here"));
        write(dir, tcp, "package com.ditchoom.tcp\n/**\n * Once [Reason.Timeout], [Tcp.gone] and\n * [com.ditchoom.io.Reason]. A string: [Said].\n */\nclass Tcp { val s = \"Said\" }\n");
        tree("names that are gone",
            dir,
            List.of(
                tcp + ":3: [Reason.Timeout]: Reason is no name a reader can follow here",
                tcp + ":3: [Tcp.gone]: gone is no name a reader can follow here",
                tcp + ":4: [com.ditchoom.io.Reason]: Reason is no name a reader can follow here",
                tcp + ":4: [Said]: Said is no name a reader can follow here"));
        write(dir, tcp, "package com.ditchoom.tcp\nimport java.net.Socket\n/** `list[at]`, [Socket.getPort], [text](https://x), [com.ditchoom.io.Lent.copy].\n * ```\n * a[b]\n * ```\n */\nclass Tcp\n");
        tree("code is no link; a member of another library's type is not ours to know", dir, List.of());
        write(dir, "tcp/src/commonTest/kotlin/T.kt", "package com.ditchoom.tcp\n/** [Gone] */\nclass T\n");
        tree("tests are not read", dir, List.of());
        write(dir, io, "package com.ditchoom.io\n");
        write(dir, tcp, "package com.ditchoom.tcp\n");
        tree("no link", dir, List.of("no link was read under " + dir));
        System.out.println(bad == 0 ? "selftest ok" : "selftest FAILED: " + bad);
        if (bad > 0) System.exit(1);
    }

    static void write(Path root, String file, String text) throws IOException {
        Files.createDirectories(root.resolve(file).getParent());
        Files.write(root.resolve(file), text.getBytes(StandardCharsets.UTF_8));
    }

    static void tree(String what, Path root, List<String> want) throws IOException {
        List<String> got = new ArrayList<>();
        run(root, got);
        boolean ok = got.toString().equals(want.toString());
        if (!ok) bad++;
        System.out.println((ok ? "ok    " : "FAIL  ") + what + (ok ? "" : ": got " + got + ", want " + want));
    }
}
