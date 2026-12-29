import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A name in the guide's prose is a name in the code: a type that is written in backticks (`TransportException`) exists.
 *
 *     java scripts/DocNamesCheck.java <repository root>
 *     java scripts/DocNamesCheck.java --selftest
 *
 * The code blocks of the guide are compiled (:docs-samples), the words around them were not: a guide said that `SocketException` "extends
 * IOException (via `PlatformIOException`)" after both were gone, and nothing noticed. Read are docs/docs/**.md (not docs/docs/migration, which
 * names the types of the old versions on purpose) and README.md outside code fences. Every inline `code` span is searched for names of two or
 * more capitalised words (`FailureKind`, `UserAction.FreeSpace`, not `Outcome` or `HTTP`); each must stand as an identifier in the code of the
 * repository: a `.kt`, `.java`, `.def` or `.h` file, with its comments and strings taken away, so that a name that only an old KDoc mentions is
 * not enough. Names of other worlds (a JDK class, a Node error, a library) stand in scripts/doc-names-allowed.txt, one `Name|reason` a line.
 * A line that excuses nothing fails, and so does a run that read no page or no code.
 */
public class DocNamesCheck {
    static final String ALLOW = "scripts/doc-names-allowed.txt";
    static final Pattern SPAN = Pattern.compile("`([^`\\n]+)`");
    static final Pattern NAME = Pattern.compile("(?<![\\w.])([A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+)\\b");
    static final Pattern IDENT = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*\\b");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: DocNamesCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int[] seen = run(Path.of(args[0]), failures);
        System.out.println("DocNamesCheck: " + seen[0] + " pages, " + seen[1] + " names in prose");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("DocNamesCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int[] run(Path root, List<String> failures) throws IOException {
        Set<String> declared = new HashSet<>();
        int sources = 0;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(Files::isRegularFile).filter(DocNamesCheck::isCode).toList()) {
                sources++;
                Matcher m = IDENT.matcher(stripped(Files.readString(p, StandardCharsets.ISO_8859_1)));
                while (m.find()) declared.add(m.group());
            }
        }
        if (sources == 0) failures.add("no source was found under " + root);
        TreeMap<String, String> allowed = new TreeMap<>();
        Path list = root.resolve(ALLOW);
        if (Files.isRegularFile(list)) {
            for (String line : Files.readAllLines(list)) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] parts = line.split("\\|", 2);
                if (parts.length < 2 || parts[1].isBlank()) failures.add(ALLOW + ": needs `Name|reason`: " + line);
                else allowed.put(parts[0].strip(), line);
            }
        }
        Set<String> used = new HashSet<>();
        int pages = 0, names = 0;
        List<Path> md = new ArrayList<>();
        if (Files.isRegularFile(root.resolve("README.md"))) md.add(root.resolve("README.md"));
        Path docs = root.resolve("docs/docs");
        if (Files.isDirectory(docs)) {
            try (Stream<Path> walk = Files.walk(docs)) {
                md.addAll(walk.filter(p -> p.toString().endsWith(".md")).filter(p -> !docs.relativize(p).startsWith("migration")).sorted().toList());
            }
        }
        for (Path page : md) {
            pages++;
            String rel = root.relativize(page).toString().replace('\\', '/');
            boolean fenced = false;
            int n = 0;
            for (String line : Files.readAllLines(page)) {
                n++;
                if (line.stripLeading().startsWith("```") || line.stripLeading().startsWith("~~~")) {
                    fenced = !fenced;
                    continue;
                }
                if (fenced) continue;
                Matcher span = SPAN.matcher(line);
                while (span.find()) {
                    Matcher name = NAME.matcher(span.group(1));
                    while (name.find()) {
                        names++;
                        String id = name.group(1);
                        if (allowed.containsKey(id)) used.add(id);
                        else if (!declared.contains(id)) failures.add(rel + ":" + n + ": `" + id + "` is named in the text and stands in no code of this repository");
                    }
                }
            }
        }
        if (pages == 0) failures.add("no page was found under " + root);
        for (String id : allowed.keySet()) if (!used.contains(id)) failures.add(ALLOW + ": excuses nothing any more: " + allowed.get(id));
        return new int[] {pages, names};
    }

    static boolean isCode(Path p) {
        String s = p.toString().replace('\\', '/');
        if (s.contains("/build/") || s.contains("/node_modules/") || s.contains("/.git/") || s.contains("/.gradle/") || s.contains("/docs/")) return false;
        return s.endsWith(".kt") || s.endsWith(".java") || s.endsWith(".def") || s.endsWith(".h");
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
        Path dir = Files.createTempDirectory("doc-names-check");
        write(dir, "m/src/A.kt", "class FailureKind\n/** Old: PlatformIOException */\nval s = \"StringOnlyName\"\nobject UserAction { val FreeSpace = 1 }\n");
        write(dir, "docs/docs/g.md", "Ask a `FailureKind` and `UserAction.FreeSpace`; see `Outcome` and `HTTP`.\n");
        tree("names that exist, and short names", dir, List.of());
        write(dir, "docs/docs/g.md", "Ask a `FailureKind` (via `PlatformIOException`).\n");
        tree("a name that only a comment knows", dir, List.of("docs/docs/g.md:1: `PlatformIOException` is named in the text and stands in no code of this repository"));
        write(dir, "docs/docs/g.md", "A `StringOnlyName` and `SocketGone` here.\n```kotlin\nval a = NotInProse\n```\nand `NotInProse` again\n");
        tree("a string is no declaration; a fence is not read",
            dir,
            List.of(
                "docs/docs/g.md:1: `StringOnlyName` is named in the text and stands in no code of this repository",
                "docs/docs/g.md:1: `SocketGone` is named in the text and stands in no code of this repository",
                "docs/docs/g.md:5: `NotInProse` is named in the text and stands in no code of this repository"));
        write(dir, "docs/docs/migration/old.md", "The old `RemovedType` is gone.\n");
        write(dir, "docs/docs/g.md", "A `SocketGone`.\n");
        write(dir, ALLOW, "SocketGone|a JDK class\n");
        tree("migration pages are not read; an allowed name", dir, List.of());
        write(dir, "docs/docs/g.md", "Nothing.\n");
        tree("an allowed name that excuses nothing", dir, List.of(ALLOW + ": excuses nothing any more: SocketGone|a JDK class"));
        write(dir, ALLOW, "SocketGone\n");
        tree("a line without a reason", dir, List.of(ALLOW + ": needs `Name|reason`: SocketGone"));
        Files.delete(dir.resolve("docs/docs/g.md"));
        Files.delete(dir.resolve("docs/docs/migration/old.md"));
        write(dir, ALLOW, "");
        tree("no page", dir, List.of("no page was found under " + dir));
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
