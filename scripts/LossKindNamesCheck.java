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
 * No LossKind, Limit, BusyKind or Feature reaches an application as a bare number: each id a production source gives a name
 * (`val NoUsablePath = LossKind(...)`) has the line "Object.Name" in outcome's LossNames.kt, in the function of its type, or in the type's own
 * toString for outcome's, and no id of a type has two names.
 *
 *   java scripts/LossKindNamesCheck.java [root]      java scripts/LossKindNamesCheck.java --selftest
 */
public class LossKindNamesCheck {
    static final String TABLE = "outcome/src/commonMain/kotlin/com/ditchoom/outcome/LossNames.kt";
    static final String OWN = "outcome/src/commonMain/kotlin/com/ditchoom/outcome/Kinds.kt";
    /** The type, and the function of LossNames.kt that names a protocol's own. */
    static final Map<String, String> TYPES = new TreeMap<>(Map.of(
        "LossKind", "protocolLossName", "Limit", "protocolLimitName", "BusyKind", "protocolBusyName", "Feature", "protocolFeatureName"));
    static final Pattern CONST = Pattern.compile("\\bconst val\\s+(\\w+)(?:\\s*:\\s*\\w+)?\\s*=\\s*([^\\n/]+)");
    static final Pattern OBJECT = Pattern.compile("(?m)\\bobject\\s+(\\w+)");
    static final Pattern LINE = Pattern.compile("(?m)^\\s*(\\w+) -> \"([\\w.]+)\"");

    static Pattern named(String type) {
        return Pattern.compile("\\bval\\s+(\\w+)(?:\\s*:\\s*" + type + ")?\\s*(?:get\\(\\)\\s*)?=\\s*" + type + "\\(([^)]*)\\)");
    }

    /** The lines of [function] in the table, and the table's constants. */
    static String linesOf(String function, String table) {
        int from = table.indexOf("fun " + function + "(");
        if (from < 0) return "";
        int to = table.indexOf("\n    }", from);
        var constants = new StringBuilder(table.substring(from, to < 0 ? table.length() : to));
        for (Matcher m = CONST.matcher(table); m.find(); ) constants.append('\n').append(m.group());
        return constants.toString();
    }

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

    static List<String> problems(String type, Map<String, String> files, String table) {
        Map<Integer, String> named = new TreeMap<>(), declared = new TreeMap<>();
        for (Matcher m = LINE.matcher(table); m.find(); )
            try { named.put(valueOf(m.group(1), constants(table)), m.group(2)); } catch (NumberFormatException word) { /* a label, no id */ }
        List<String> bad = new ArrayList<>();
        for (var file : files.entrySet()) {
            String code = file.getValue();
            for (Matcher m = named(type).matcher(code); m.find(); ) {
                String owner = "";
                for (Matcher o = OBJECT.matcher(code); o.find() && o.start() < m.start(); ) owner = o.group(1);
                String name = owner.isEmpty() ? m.group(1) : owner + "." + m.group(1);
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
        if (!problems("LossKind", Map.of("a", good, "b", tls), table).isEmpty()) throw new AssertionError(problems("LossKind", Map.of("a", good, "b", tls), table));
        for (String wrong : List.of(good.replace("or 2", "or 3"), good.replace("Gone", "Left"), good.replace("QUIC or 2", "next()")))
            if (problems("LossKind", Map.of("a", wrong), table).size() != 1) throw new AssertionError("not caught: " + wrong);
        if (problems("LossKind", Map.of("a", good, "b", good), table).size() != 1) throw new AssertionError("two names of one id pass");
        String two = "fun protocolLossName(id: Int) =\n    when (id) {\n        1 -> \"A.X\"\n    }\nfun protocolLimitName(id: Int) =\n    when (id) {\n        1 -> \"B.Y\"\n    }\n";
        var limit = Map.of("a", "object B {\n val Y: Limit = Limit(1)\n}\n");
        if (!problems("Limit", limit, linesOf("protocolLimitName", two)).isEmpty()) throw new AssertionError("a limit's own table is not read");
        if (problems("Limit", limit, linesOf("protocolLossName", two)).size() != 1) throw new AssertionError("a loss's name passes for a limit's");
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
                        if (TYPES.keySet().stream().anyMatch(type -> code.contains(type + "(")) && !at.equals(OWN)) files.put(at, code.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\n]*", " "));
                    }
                }
            }
        }
        String table = Files.readString(root.resolve(TABLE)), kinds = Files.readString(root.resolve(OWN));
        var problems = new ArrayList<String>();
        for (var type : TYPES.entrySet()) {
            problems.addAll(problems(type.getKey(), files, linesOf(type.getValue(), table)));
            // outcome's own are named in the class itself.
            int from = kinds.indexOf("value class " + type.getKey() + "("), to = kinds.indexOf("value class ", from + 1);
            String own = kinds.substring(from, to < 0 ? kinds.length() : to);
            for (Matcher m = named(type.getKey()).matcher(own); m.find(); )
                if (!own.contains(m.group(1) + " -> \"" + m.group(1) + "\"")) problems.add(OWN + ": " + m.group(1) + " has no name in " + type.getKey() + ".toString");
        }
        problems.forEach(System.out::println);
        System.out.println("LossKindNamesCheck: " + files.size() + " files, " + problems.size() + " problems");
        if (files.isEmpty() || !problems.isEmpty()) System.exit(1);
    }
}
