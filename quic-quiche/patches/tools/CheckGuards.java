import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The upstream guards of quic-quiche/patches/upstream-guards, one implementation for the build and tools/apply.sh.
 *
 *   java CheckGuards.java check   <untouched quiche tree> <upstream-guards>   exit 1 and a message per guard that fires, and per
 *                                                                             patch of the `series` beside it that has no row
 *   java CheckGuards.java explain <upstream-guards> <patch file>              the sentence to print when that patch does not apply
 *
 * Needs only a JDK (source launcher), no other dependency.
 */
public final class CheckGuards {
    record Row(String patch, String file, String kind, String text, String keep) {}

    static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                out.append(n == 'n' ? '\n' : n == 't' ? '\t' : n);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    static List<Row> rows(Path guards) throws Exception {
        List<Row> rows = new ArrayList<>();
        for (String line : Files.readAllLines(guards, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            if (c.length != 5) throw new IllegalStateException("upstream-guards: five tab-separated columns expected: " + line);
            if (!List.of("ABSENT", "PRESENT", "KEEP").contains(c[2])) throw new IllegalStateException("upstream-guards: unknown kind " + c[2]);
            rows.add(new Row(c[0], c[1], c[2], unescape(c[3]), c[4]));
        }
        return rows;
    }

    /** The patches `series` lists that no row names: nobody said what to do when upstream changes their spot. */
    static List<String> withoutRow(Path series, List<Row> rows) throws Exception {
        List<String> missing = new ArrayList<>();
        for (String line : Files.readAllLines(series, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String patch = line.strip().split("\\s+")[0];
            if (rows.stream().noneMatch(r -> r.patch().equals(patch))) missing.add(patch);
        }
        return missing;
    }

    static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    static String advice(Row r) {
        return "If upstream fixed it: delete patches/" + r.patch() + " (and its line in series), and KEEP the tests: " + r.keep()
                + ". Otherwise refit the patch (patches/README.md).";
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("check")) {
            Path tree = Path.of(args[1]);
            Path guards = Path.of(args[2]);
            List<Row> rows = rows(guards);
            int fired = 0;
            for (String patch : withoutRow(guards.resolveSibling("series"), rows)) {
                System.out.println("upstream guard: " + patch + " has no row in upstream-guards: add an ABSENT, a PRESENT or a KEEP row.");
                fired++;
            }
            for (Row r : rows) {
                if (r.kind().equals("KEEP")) continue;
                Path f = tree.resolve(r.file());
                if (!Files.isRegularFile(f)) {
                    System.out.println("upstream guard: " + r.patch() + ": " + r.file() + " does not exist in this quiche. " + advice(r));
                    fired++;
                    continue;
                }
                int n = count(Files.readString(f, StandardCharsets.UTF_8), r.text());
                String first = r.text().strip().lines().findFirst().orElse("");
                if (r.kind().equals("ABSENT") && n != 0) {
                    System.out.println("upstream guard: " + r.patch() + ": `" + first + "` is already in " + r.file()
                            + " (upstream added what the patch adds). " + advice(r));
                    fired++;
                } else if (r.kind().equals("PRESENT") && n != 1) {
                    System.out.println("upstream guard: " + r.patch() + ": `" + first + "` is found " + n + " times, not once, in "
                            + r.file() + " (upstream moved or fixed the spot the patch edits). " + advice(r));
                    fired++;
                }
            }
            System.exit(fired == 0 ? 0 : 1);
        } else if (args.length == 3 && args[0].equals("explain")) {
            String patch = args[2];
            List<String> sentences = new ArrayList<>();
            for (Row r : rows(Path.of(args[1]))) {
                if (r.patch().equals(patch) && !sentences.contains(advice(r))) sentences.add(advice(r));
            }
            System.out.println(sentences.isEmpty() ? "No upstream guard names this patch." : String.join("\n", sentences));
        } else {
            System.err.println("usage: CheckGuards.java check <tree> <guards> | explain <guards> <patch>");
            System.exit(2);
        }
    }
}
