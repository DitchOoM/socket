import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * No [LossKind] reaches an application as a bare number: each id a production source gives a name (`val NoUsablePath = LossKind(...)`) has the line
 * "Object.Name" in outcome's LossNames.kt, or in LossKind.toString for outcome's own, and no id has two names.
 *
 *   java scripts/LossKindNamesCheck.java [root]      java scripts/LossKindNamesCheck.java --selftest
 */
public class LossKindNamesCheck {
    static final String TABLE = "outcome/src/commonMain/kotlin/com/ditchoom/outcome/LossNames.kt";
    static final String OWN = "outcome/src/commonMain/kotlin/com/ditchoom/outcome/Kinds.kt";
    static final Pattern NAMED = Pattern.compile("\\bval\\s+(\\w+)(?:\\s*:\\s*LossKind)?\\s*(?:get\\(\\)\\s*)?=\\s*LossKind\\(([^)]*)\\)");
    static final Pattern CONST = Pattern.compile("\\bconst val\\s+(\\w+)(?:\\s*:\\s*\\w+)?\\s*=\\s*([^\\n/]+)");
    static final Pattern OBJECT = Pattern.compile("(?m)\\bobject\\s+(\\w+)");
    static final Pattern LINE = Pattern.compile("(?m)^\\s*(\\w+) -> \"([\\w.]+)\"");

    /** The value of an id's expression: numbers and the file's own constants, joined by `or`. */
    static int valueOf(String expression, Map<String, String> constants) {
        int value = 0;
        for (String term : expression.strip().split("\\s+or\\s+")) {
            if (constants.containsKey(term)) value |= valueOf(constants.get(term), constants);
            else value |= Long.decode(term.replace("_", "")).intValue();
        }
        return value;
    }

    static Map<String, String> constants(String code) {
        Map<String, String> found = new HashMap<>();
        for (Matcher m = CONST.matcher(code); m.find(); ) found.put(m.group(1), m.group(2).strip());
        return found;
    }

    static List<String> problems(Map<String, String> files, String table) {
        Map<Integer, String> named = new TreeMap<>(), declared = new TreeMap<>();
        for (Matcher m = LINE.matcher(table); m.find(); )
            try { named.put(valueOf(m.group(1), constants(table)), m.group(2)); } catch (NumberFormatException word) { /* a label, no id */ }
        List<String> bad = new ArrayList<>();
        for (var file : files.entrySet()) {
            String code = file.getValue();
            for (Matcher m = NAMED.matcher(code); m.find(); ) {
                String owner = "";
                for (Matcher o = OBJECT.matcher(code); o.find() && o.start() < m.start(); ) owner = o.group(1);
                String name = owner + "." + m.group(1);
                int id;
                try { id = valueOf(m.group(2), constants(code)); } catch (NumberFormatException e) { bad.add(file.getKey() + ": the id of " + name + " is not a constant"); continue; }
                String other = declared.put(id, name);
                if (other != null) bad.add(file.getKey() + ": " + name + " has the id of " + other);
                if (!name.equals(named.get(id))) bad.add(file.getKey() + ": 0x" + Integer.toHexString(id) + " is " + name + ", and LossNames.kt says " + named.getOrDefault(id, "nothing"));
            }
        }
        return bad;
    }

    static void selftest() {
        String table = "    0x9000_2 -> \"QuicLoss.Gone\"\n    TLS -> \"TlsLoss.Unnamed\"\nprivate const val TLS = 0x0010_0100\n    42 -> \"bad_certificate\"\n";
        String tls = "object TlsLoss {\n private const val PREFIX = 0x0010_0000\n private const val UNNAMED = PREFIX or 0x100\n val Unnamed: LossKind = LossKind(UNNAMED)\n}\n";
        String good = "object QuicLoss {\n  val Gone = LossKind(QUIC or 2)\n  private const val QUIC = 0x9000_0\n}\n";
        if (!problems(Map.of("a", good, "b", tls), table).isEmpty()) throw new AssertionError(problems(Map.of("a", good, "b", tls), table));
        for (String wrong : List.of(good.replace("or 2", "or 3"), good.replace("Gone", "Left"), good.replace("QUIC or 2", "next()")))
            if (problems(Map.of("a", wrong), table).size() != 1) throw new AssertionError("not caught: " + wrong);
        if (problems(Map.of("a", good, "b", good), table).size() != 1) throw new AssertionError("two names of one id pass");
        System.out.println("LossKindNamesCheck selftest: ok");
    }

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("--selftest")) { selftest(); return; }
        Path root = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, String> files = new TreeMap<>();
        var skipped = Set.of("build", ".git", ".gradle", ".claude", "node_modules", "scripts", "docs");
        var open = new ArrayList<Path>(List.of(root));
        while (!open.isEmpty()) {
            try (var in = Files.list(open.remove(open.size() - 1))) {
                for (Path p : in.toList()) {
                    String name = p.getFileName().toString();
                    if (Files.isSymbolicLink(p)) continue;
                    if (Files.isDirectory(p)) {
                        if (!skipped.contains(name) && !name.endsWith("Test")) open.add(p);
                    } else if (name.endsWith(".kt")) {
                        String code = Files.readString(p), at = root.relativize(p).toString();
                        if (code.contains("LossKind(") && !at.equals(OWN)) files.put(at, code.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", " "));
                    }
                }
            }
        }
        var problems = problems(files, Files.readString(root.resolve(TABLE)));
        // outcome's own kinds are named in the class itself.
        String own = Files.readString(root.resolve(OWN));
        own = own.substring(own.indexOf("value class LossKind("), own.indexOf("value class FrameKind("));
        for (Matcher m = NAMED.matcher(own); m.find(); )
            if (!own.contains(m.group(1) + " -> \"" + m.group(1) + "\"")) problems.add(OWN + ": " + m.group(1) + " has no name in LossKind.toString");
        problems.forEach(System.out::println);
        System.out.println("LossKindNamesCheck: " + files.size() + " files, " + problems.size() + " problems");
        if (files.isEmpty() || !problems.isEmpty()) System.exit(1);
    }
}
