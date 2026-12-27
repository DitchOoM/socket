import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * What a protocol or engine author reaches with `@EngineApi` alone, they can use with `@EngineApi` alone.
 *
 *     java scripts/EngineApiCheck.java <repository root>
 *     java scripts/EngineApiCheck.java --selftest
 *     java scripts/EngineApiCheck.java --list <repository root>     every declaration that carries the marker itself
 *
 * `@EngineApi` promises its shape for a minor line; an `@Internal...Api` marker promises nothing. So a public declaration under `@EngineApi`
 * (its own, or its class's) must not show a type that is only under an internal marker: in a parameter, a result, a property, a receiver,
 * a bound or a supertype. A member that carries an internal marker of its own is ours and is not looked at. It also fails
 * - a declaration that carries both markers: its user would need both;
 * - a public function or property under `@EngineApi` that writes no type (`= ...` alone): its type would change with its body, and no check of
 *   the source could see what it shows;
 * - a scan that finds nothing under `@EngineApi`: it must not look like a clean one.
 *
 * It reads the Kotlin sources of every production set (`*Main`, `*Impl`), as the compiler cannot say this: a module opts in to its own markers.
 */
public class EngineApiCheck {
    static final Set<String> MODIFIERS = Set.of("public", "private", "internal", "protected", "expect", "actual", "final", "open", "abstract", "sealed",
        "const", "external", "override", "lateinit", "tailrec", "vararg", "suspend", "inner", "enum", "annotation", "companion", "inline", "infix",
        "operator", "data", "value", "noinline", "crossinline", "reified");
    static final Set<String> KEYWORDS = Set.of("class", "interface", "object", "fun", "val", "var", "constructor", "typealias", "init");
    static final Set<String> GOES_ON = Set.of("=", "->", "+", "-", "*", "/", "?:", ",", "(", "&&", "||", ":", ".", "?.", "<", "by", "==", "!=", "return", "in", "is", "as", "else");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        boolean list = args.length == 2 && args[0].equals("--list");
        if (args.length != 1 && !list) {
            System.err.println("usage: EngineApiCheck <repository root> | --list <repository root> | --selftest");
            System.exit(2);
        }
        Path root = Path.of(args[args.length - 1]);
        if (list) {
            for (Decl d : read(root)) if (d.has("EngineApi")) System.out.println(d.kind + " " + d.fq() + "  " + d.at());
            return;
        }
        List<String> failures = new ArrayList<>();
        int seen = run(root, failures);
        System.out.println("EngineApiCheck: " + seen + " public declarations under @EngineApi looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("EngineApiCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int run(Path root, List<String> failures) throws IOException {
        List<Decl> all = read(root);
        Map<String, List<Decl>> types = new HashMap<>();
        for (Decl d : all) if (d.isType()) types.computeIfAbsent(d.fq(), k -> new ArrayList<>()).add(d);
        int seen = 0;
        TreeSet<String> found = new TreeSet<>();
        for (Decl d : all) {
            if (d.has("EngineApi") && d.ours()) {
                found.add(d.at() + ": " + d.kind + " " + d.name + " carries @EngineApi and an internal marker: keep the one that is meant");
                continue;
            }
            if (!d.underEngineApi() || !d.isPublic()) continue;
            seen++;
            if (d.untyped) found.add(d.at() + ": " + d.kind + " " + d.name + " is under @EngineApi and writes no type: write it");
            for (List<String> shown : d.shows) {
                String hidden = internalOnly(d, shown, types);
                if (hidden != null) {
                    found.add(d.at() + ": " + d.kind + " " + d.name + " is under @EngineApi and shows " + hidden
                        + ", which only an internal marker opens: move that type to @EngineApi, or give " + d.name + " the internal marker");
                }
            }
        }
        failures.addAll(found);
        if (seen == 0) failures.add("no public declaration under @EngineApi found; refusing to pass an empty scan");
        return seen;
    }

    /** The first part of the dotted name [shown] that only an internal marker opens, or null. A name this repository does not declare is not ours to judge. */
    static String internalOnly(Decl from, List<String> shown, Map<String, List<Decl>> types) {
        String base = resolve(from, shown.get(0), types);
        if (base == null) {
            for (int n = shown.size(); n > 1 && base == null; n--) {
                String fq = String.join(".", shown.subList(0, n));
                if (types.containsKey(fq)) return hiddenIn(fq, types);
            }
            return null;
        }
        String fq = base;
        for (int i = 1; i < shown.size() && types.containsKey(fq + "." + shown.get(i)); i++) fq += "." + shown.get(i);
        return hiddenIn(fq, types);
    }

    static String hiddenIn(String fq, Map<String, List<Decl>> types) {
        for (Decl d : types.get(fq)) {
            for (Decl in = d; in != null; in = in.owner) if (in.ours() && !in.has("EngineApi")) return in.fq();
        }
        return null;
    }

    static String resolve(Decl from, String name, Map<String, List<Decl>> types) {
        if (from.typeParameters().contains(name)) return null;
        for (Decl in = from; in != null; in = in.owner) if (in.isType() && types.containsKey(in.fq() + "." + name)) return in.fq() + "." + name;
        String imported = from.file.imports.get(name);
        if (imported != null) return types.containsKey(imported) ? imported : null;
        String near = from.file.pkg.isEmpty() ? name : from.file.pkg + "." + name;
        if (types.containsKey(near)) return near;
        for (String star : from.file.stars) if (types.containsKey(star + "." + name)) return star + "." + name;
        return null;
    }

    // ---- reading Kotlin: declarations and the names in their signatures, no more ----

    static final class Source {
        final String path;
        String pkg = "";
        final Map<String, String> imports = new HashMap<>();
        final List<String> stars = new ArrayList<>();
        final List<Token> tokens;

        Source(String path, String text) {
            this.path = path;
            this.tokens = tokens(text);
        }
    }

    record Token(String text, int line, boolean first) {
        boolean word() {
            char c = text.charAt(0);
            return Character.isLetter(c) || c == '_';
        }
    }

    static final class Decl {
        final Source file;
        final int line;
        final Decl owner;
        final String kind;
        final String name;
        final List<String> marks;
        final List<String> modifiers;
        final List<List<String>> shows = new ArrayList<>();
        final List<String> parameters = new ArrayList<>();
        boolean untyped;

        Decl(Source file, int line, Decl owner, String kind, String name, Notes notes) {
            this.file = file;
            this.line = line;
            this.owner = owner;
            this.kind = kind;
            this.name = name;
            this.marks = notes.marks;
            this.modifiers = notes.modifiers;
        }

        boolean isType() {
            return kind.equals("class") || kind.equals("interface") || kind.equals("object") || kind.equals("typealias");
        }

        boolean has(String mark) {
            return marks.contains(mark);
        }

        boolean ours() {
            for (String m : marks) if (m.startsWith("Internal") && m.endsWith("Api")) return true;
            return false;
        }

        boolean isPublic() {
            for (Decl in = this; in != null; in = in.owner) if (in.modifiers.contains("private") || in.modifiers.contains("internal")) return false;
            return true;
        }

        boolean underEngineApi() {
            for (Decl in = this; in != null; in = in.owner) {
                if (in.has("EngineApi")) return true;
                if (in.ours()) return false;
            }
            return false;
        }

        List<String> typeParameters() {
            List<String> all = new ArrayList<>();
            for (Decl in = this; in != null; in = in.owner) all.addAll(in.parameters);
            return all;
        }

        String fq() {
            return owner != null ? owner.fq() + "." + name : file.pkg.isEmpty() ? name : file.pkg + "." + name;
        }

        String at() {
            return file.path + ":" + line;
        }
    }

    /** The annotations and modifiers in front of a declaration. */
    static final class Notes {
        final List<String> marks = new ArrayList<>();
        final List<String> modifiers = new ArrayList<>();
    }

    static List<Decl> read(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        List<Path> modules = new ArrayList<>(List.of(root));
        try (Stream<Path> top = Files.list(root)) {
            top.filter(Files::isDirectory).forEach(modules::add);
        }
        for (Path module : modules) {
            Path src = module.resolve("src");
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> walk = Files.walk(src)) {
                walk.filter(p -> p.toString().endsWith(".kt") && productionSet(src.relativize(p).getName(0).toString())).sorted().forEach(files::add);
            }
        }
        List<Decl> out = new ArrayList<>();
        for (Path file : files) {
            Source source = new Source(root.relativize(file).toString(), Files.readString(file));
            new Reader(source, out).members(0, source.tokens.size(), null);
        }
        return out;
    }

    static boolean productionSet(String set) {
        return !set.endsWith("Test") && !set.equals("test") && !set.endsWith("TestImpl");
    }

    static final class Reader {
        final Source file;
        final List<Token> t;
        final List<Decl> out;

        Reader(Source file, List<Decl> out) {
            this.file = file;
            this.t = file.tokens;
            this.out = out;
        }

        String at(int i) {
            return i < t.size() ? t.get(i).text : "";
        }

        /** The place after the bracket that closes the one at [i]. */
        int close(int i) {
            String open = at(i);
            String shut = open.equals("(") ? ")" : open.equals("[") ? "]" : open.equals("{") ? "}" : ">";
            int depth = 0;
            for (int j = i; j < t.size(); j++) {
                String s = at(j);
                if (s.equals(open)) depth++;
                else if (s.equals(shut) && --depth == 0) return j + 1;
            }
            return t.size();
        }

        boolean opens(int i) {
            String s = at(i);
            return s.equals("(") || s.equals("[") || s.equals("{");
        }

        /** Whether the line of [i] begins something new, and does not go on from the one above. */
        boolean begins(int i) {
            if (i >= t.size()) return true;
            return t.get(i).first && i > 0 && !GOES_ON.contains(at(i - 1));
        }

        /** The place after an expression that starts at [i]: the next declaration's first token. */
        int expression(int i, int end) {
            int j = i;
            while (j < end) {
                String s = at(j);
                if (j > i && begins(j) && (s.equals("@") || KEYWORDS.contains(s) || MODIFIERS.contains(s) || s.equals("get") || s.equals("set"))) return j;
                if (s.equals(";")) return j + 1;
                j = opens(j) ? close(j) : j + 1;
            }
            return end;
        }

        void members(int from, int end, Decl owner) {
            int i = from;
            Notes notes = new Notes();
            while (i < end) {
                String s = at(i);
                if (s.equals("package") && owner == null && file.pkg.isEmpty()) {
                    StringBuilder name = new StringBuilder(at(++i));
                    for (i++; at(i).equals(".") && !t.get(i).first; i += 2) name.append('.').append(at(i + 1));
                    file.pkg = name.toString();
                } else if (s.equals("import") && owner == null && t.get(i).first) {
                    i = imported(i + 1);
                } else if (s.equals("@")) {
                    i = annotation(i, notes);
                } else if (KEYWORDS.contains(s)) {
                    i = declaration(i, end, owner, notes);
                    notes = new Notes();
                } else if (MODIFIERS.contains(s)) {
                    notes.modifiers.add(s);
                    i++;
                } else {
                    notes = new Notes();
                    if (s.equals("=") || s.equals("by")) i = expression(i + 1, end);
                    else i = opens(i) ? close(i) : i + 1;
                }
            }
        }

        int imported(int i) {
            StringBuilder name = new StringBuilder(at(i));
            String last = at(i);
            for (i++; at(i).equals(".") && !t.get(i).first; i += 2) {
                last = at(i + 1);
                if (!last.equals("*")) name.append('.').append(last);
            }
            if (last.equals("*")) {
                file.stars.add(name.toString());
            } else if (at(i).equals("as") && !t.get(i).first) {
                file.imports.put(at(i + 1), name.toString());
                i += 2;
            } else {
                file.imports.put(last, name.toString());
            }
            return i;
        }

        int annotation(int i, Notes notes) {
            i++;
            if (at(i + 1).equals(":")) i += 2;
            if (at(i).equals("[")) {
                int shut = close(i);
                for (int j = i + 1; j < shut - 1; j++) if (t.get(j).word()) notes.marks.add(at(j));
                return shut;
            }
            String last = at(i);
            for (i++; at(i).equals("."); i += 2) last = at(i + 1);
            notes.marks.add(last);
            if (at(i).equals("<")) i = close(i);
            if (at(i).equals("(") && !t.get(i).first) i = close(i);
            return i;
        }

        int declaration(int i, int end, Decl owner, Notes notes) {
            String keyword = at(i);
            int line = t.get(i).line;
            if (keyword.equals("init")) return i + 1;
            if (keyword.equals("fun") && at(i + 1).equals("interface")) keyword = at(++i);
            i++;
            switch (keyword) {
                case "class", "interface", "object" -> {
                    return type(i, end, owner, notes, keyword, line);
                }
                case "typealias" -> {
                    Decl d = add(new Decl(file, line, owner, keyword, at(i), notes));
                    i++;
                    if (at(i).equals("<")) i = parameters(i, d);
                    return shown(i + 1, d);
                }
                case "constructor" -> {
                    Decl d = add(new Decl(file, line, owner, keyword, owner == null ? "" : owner.name, notes));
                    i = values(i, d, owner);
                    if (at(i).equals(":")) i += 2;
                    if (at(i).equals("(")) i = close(i);
                    return at(i).equals("{") ? close(i) : i;
                }
                default -> {
                    return callable(i, end, owner, notes, keyword, line);
                }
            }
        }

        int type(int i, int end, Decl owner, Notes notes, String keyword, int line) {
            String name = notes.modifiers.contains("companion") ? "Companion" : "";
            if (i < end && t.get(i).word() && !(keyword.equals("object") && t.get(i).first)) name = at(i++);
            Decl d = add(new Decl(file, line, owner, keyword, name, notes));
            if (at(i).equals("<")) i = parameters(i, d);
            Notes made = new Notes();
            int j = i;
            while (j < end && (at(j).equals("@") || MODIFIERS.contains(at(j)))) {
                if (at(j).equals("@")) j = annotation(j, made);
                else made.modifiers.add(at(j++));
            }
            if (at(j).equals("constructor")) i = j + 1;
            else made = new Notes();
            if (at(i).equals("(")) i = values(i, add(new Decl(file, t.get(i).line, d, "constructor", name, made)), d);
            if (at(i).equals(":")) {
                i++;
                while (i < end && !at(i).equals("{") && !begins(i)) {
                    if (at(i).equals("by")) {
                        for (i++; i < end && !at(i).equals(",") && !at(i).equals("{") && !begins(i); ) i = opens(i) ? close(i) : i + 1;
                    } else if (at(i).equals("(") && t.get(i - 1).word() || at(i).equals("(") && at(i - 1).equals(">")) {
                        i = close(i);
                    } else {
                        i = name(i, d);
                    }
                }
            }
            if (at(i).equals("where")) i = shown(i + 1, d);
            if (!at(i).equals("{")) return i;
            int shut = close(i);
            members(i + 1, shut - 1, d);
            return shut;
        }

        int callable(int i, int end, Decl owner, Notes notes, String keyword, int line) {
            List<String> own = new ArrayList<>();
            List<List<String>> bounds = new ArrayList<>();
            if (at(i).equals("<")) {
                Decl holder = new Decl(file, line, owner, keyword, "", notes);
                i = parameters(i, holder);
                own.addAll(holder.parameters);
                bounds.addAll(holder.shows);
            }
            int from = i;
            boolean isFun = keyword.equals("fun");
            // a receiver and the name: up to the parameters of a function, or to what follows the name of a property
            while (i < end) {
                String s = at(i);
                if (s.equals("@")) {
                    i = annotation(i, new Notes());
                } else if (s.equals("<") || s.equals("(") && i == from) {
                    i = close(i);
                } else if (t.get(i).word() || s.equals(".") || s.equals("?") || s.equals("?.")) {
                    if (!isFun && i > from && t.get(i).word() && !at(i - 1).startsWith(".") && !at(i - 1).endsWith(".")) break;
                    i++;
                } else {
                    break;
                }
            }
            Decl d = add(new Decl(file, line, owner, isFun ? "fun" : "property", at(i - 1), notes));
            d.parameters.addAll(own);
            d.shows.addAll(bounds);
            for (int j = from; j < i - 2; ) {
                if (at(j).equals("@")) j = annotation(j, new Notes());
                else j = name(j, d, i - 2);
            }
            if (isFun) i = values(i, d, null);
            if (at(i).equals(":")) i = shown(i + 1, d);
            else d.untyped = isFun ? at(i).equals("=") : true;
            if (at(i).equals("where")) i = shown(i + 1, d);
            if (at(i).equals("=") || at(i).equals("by")) return expression(i + 1, end);
            return isFun && at(i).equals("{") ? close(i) : i;
        }

        Decl add(Decl d) {
            out.add(d);
            return d;
        }

        /** Type parameters at [i], with their bounds. */
        int parameters(int i, Decl d) {
            int shut = close(i);
            boolean name = true;
            for (int j = i + 1; j < shut - 1; ) {
                String s = at(j);
                if (s.equals(",")) {
                    name = true;
                    j++;
                } else if (name && t.get(j).word() && !MODIFIERS.contains(s) && !s.equals("out") && !s.equals("in")) {
                    d.parameters.add(s);
                    name = false;
                    j++;
                } else {
                    j = name || !t.get(j).word() ? j + 1 : name(j, d);
                }
            }
            return shut;
        }

        /** The value parameters at [i], shown by [d]; a `val` or `var` among them is a property of [owner] too. */
        int values(int i, Decl d, Decl owner) {
            if (!at(i).equals("(")) return i;
            int shut = close(i);
            int j = i + 1;
            while (j < shut - 1) {
                Notes notes = new Notes();
                while (at(j).equals("@") || MODIFIERS.contains(at(j)) && !at(j + 1).equals(":")) {
                    if (at(j).equals("@")) j = annotation(j, notes);
                    else notes.modifiers.add(at(j++));
                }
                boolean property = at(j).equals("val") || at(j).equals("var");
                if (property) j++;
                Decl p = property && owner != null ? add(new Decl(file, t.get(j).line, owner, "property", at(j), notes)) : null;
                j++;
                int before = d.shows.size();
                int depth = 0;
                for (j++; j < shut - 1; ) {
                    String s = at(j);
                    if (depth == 0 && (s.equals(",") || s.equals("="))) break;
                    if (s.equals("(") || s.equals("<")) depth++;
                    if (s.equals(")") || s.equals(">")) depth--;
                    j = name(j, d);
                }
                if (p != null) p.shows.addAll(d.shows.subList(before, d.shows.size()));
                if (at(j).equals("=")) while (j < shut - 1 && !at(j).equals(",")) j = opens(j) ? close(j) : j + 1;
                j++;
            }
            return shut;
        }

        /** Reads a type from [i] on into what [d] shows, up to the end of its line, a body, a default or a `where`. */
        int shown(int i, Decl d) {
            int depth = 0;
            while (i < t.size()) {
                String s = at(i);
                if (depth == 0 && (s.equals("{") || s.equals("=") || s.equals("where") || s.equals("by") || s.equals(";") || s.equals("}") || s.equals(")"))) return i;
                if (depth == 0 && begins(i)) return i;
                if (s.equals("(") || s.equals("<")) depth++;
                if (s.equals(")") || s.equals(">")) depth--;
                i = name(i, d);
            }
            return i;
        }

        int name(int i, Decl d) {
            return name(i, d, t.size());
        }

        /** One token of a type, or one dotted name, which [d] shows; the name of a function type's parameter is not one. */
        int name(int i, Decl d, int end) {
            if (at(i).equals("@")) return annotation(i, new Notes());
            if (!t.get(i).word() || MODIFIERS.contains(at(i)) || at(i).equals("out") || at(i).equals("in") || at(i + 1).equals(":")) return i + 1;
            List<String> name = new ArrayList<>(List.of(at(i++)));
            while (i + 1 < end && at(i).equals(".") && t.get(i + 1).word()) {
                name.add(at(i + 1));
                i += 2;
            }
            d.shows.add(name);
            return i;
        }
    }

    /** [text] as tokens, without comments and without what strings say. */
    static List<Token> tokens(String text) {
        List<Token> out = new ArrayList<>();
        int line = 1;
        boolean first = true;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '\n') {
                line++;
                first = true;
                i++;
            } else if (Character.isWhitespace(c)) {
                i++;
            } else if (text.startsWith("//", i)) {
                while (i < n && text.charAt(i) != '\n') i++;
            } else if (text.startsWith("/*", i)) {
                int depth = 0;
                do {
                    if (text.startsWith("/*", i)) {
                        depth++;
                        i += 2;
                    } else if (text.startsWith("*/", i)) {
                        depth--;
                        i += 2;
                    } else {
                        if (text.charAt(i) == '\n') line++;
                        i++;
                    }
                } while (depth > 0 && i < n);
            } else if (c == '"' || c == '\'') {
                int shut = c == '"' ? string(text, i) : character(text, i);
                out.add(new Token("\"\"", line, first));
                first = false;
                for (; i < shut; i++) if (text.charAt(i) == '\n') line++;
            } else if (c == '`') {
                int shut = text.indexOf('`', i + 1);
                out.add(new Token(text.substring(i + 1, shut), line, first));
                first = false;
                i = shut + 1;
            } else if (Character.isLetterOrDigit(c) || c == '_') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(text.charAt(j)) || text.charAt(j) == '_')) j++;
                out.add(new Token(text.substring(i, j), line, first));
                first = false;
                i = j;
            } else {
                String s = String.valueOf(c);
                for (String two : List.of("->", "?.", "?:", "&&", "||", "==", "!=", "<=", ">=", "::", "..")) if (text.startsWith(two, i)) s = two;
                out.add(new Token(s, line, first));
                first = false;
                i += s.length();
            }
        }
        return out;
    }

    static int character(String text, int i) {
        i++;
        while (text.charAt(i) != '\'') i += text.charAt(i) == '\\' ? 2 : 1;
        return i + 1;
    }

    /** The place after the string that starts at [i], with the templates in it. */
    static int string(String text, int i) {
        boolean raw = text.startsWith("\"\"\"", i);
        i += raw ? 3 : 1;
        while (i < text.length()) {
            if (raw && text.startsWith("\"\"\"", i)) {
                i += 3;
                while (i < text.length() && text.charAt(i) == '"') i++;
                return i;
            }
            if (!raw && text.charAt(i) == '"') return i + 1;
            if (!raw && text.charAt(i) == '\\') {
                i += 2;
            } else if (text.startsWith("${", i)) {
                int depth = 0;
                do {
                    char c = text.charAt(i);
                    if (c == '"') {
                        i = string(text, i);
                        continue;
                    }
                    if (c == '{') depth++;
                    if (c == '}') depth--;
                    i++;
                } while (depth > 0 && i < text.length());
            } else {
                i++;
            }
        }
        return i;
    }

    // ---- selftest ----

    static final String CLEAN = """
        package a

        import b.Ours
        import b.Shared as Taken

        @EngineApi
        interface Link<T : Shared> {
            val waits: Waits
            fun send(records: List<Shared>, to: (peer: Shared) -> Unit): Outcome<Shared>
            /** shows Ours, in words only */
            @InternalIoApi
            fun onLoop(seat: Ours): Ours
            private fun mine(x: Ours) = "${x} { fun not(a: Ours) }"
            @EngineApi
            companion object {
                internal fun ours(x: Ours): Ours = x
                val One: Shared = object : Ours { val x: Ours = this }
            }
        }

        @EngineApi
        class Made internal constructor(private val x: Ours, val shown: Shared = of(Ours)) : Shared by x
        @EngineApi enum class Waits { Yes, No }

        @EngineApi
        fun Shared.reached(): Shared = this
        @InternalIoApi
        fun Ours.free(): Ours = this
        fun plain(): Ours = Ours
        """;

    static void selftest() throws IOException {
        String others = "package b\n\n@InternalIoApi\ninterface Ours {\n    class Nested\n}\n\n@EngineApi\ninterface Shared\n\n@InternalIoApi\ntypealias Alias = Shared\n";
        expect(CLEAN, others, "clean tree", 0, "");
        String ours = "shows b.Ours, which only an internal marker opens";
        plant(others, "fun f(x: Ours)", "fun f is under @EngineApi and " + ours);
        plant(others, "fun f(\n    a: Int = g(1, 2),\n    x: Map<String, Ours?>,\n)", ours);
        plant(others, "fun f(): Ours = Ours", ours);
        plant(others, "fun f(block: suspend (Ours) -> Unit) = Unit", ours);
        plant(others, "fun <T : Ours> f(x: T)", ours);
        plant(others, "fun <T> f(x: T) where T : Ours", ours);
        plant(others, "fun Ours.f()", "fun f is under");
        plant(others, "val Ours.f: Int get() = 1", "property f is under");
        plant(others, "val f: List<Ours> = listOf()", ours);
        plant(others, "class F(val x: Ours)", "property x is under");
        plant(others, "class F(x: Ours)", "constructor F is under");
        plant(others, "class F : Ours", "class F is under");
        plant(others, "class F {\n    fun g(x: Ours.Nested) = Unit\n}", "fun g is under");
        plant(others, "class F {\n    constructor(x: Ours)\n}", "constructor F is under");
        plant(others, "interface F {\n    fun g(x: b.Ours): Unit\n}", "fun g is under");
        plant(others, "typealias F = Ours", "typealias F is under");
        plant(others, "fun f() = 1", "writes no type");
        plant(others, "val f = 1", "writes no type");
        plant(others, "@InternalIoApi\nclass F", "carries @EngineApi and an internal marker");
        expect("package a\n\nimport b.*\n\n@EngineApi\nfun f(x: Alias): Unit = Unit\n", others, "a star import and an alias", 1, "shows b.Alias");
        expect("package a\n\nclass Nothing\n", "package b\n", "nothing under the marker", 1, "refusing to pass an empty scan");
        System.out.println("EngineApiCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void plant(String others, String declaration, String mention) throws IOException {
        expect(CLEAN + "\n@EngineApi\n" + declaration + "\n", others, "a planted `" + declaration + "`", -1, mention);
    }

    static void expect(String a, String b, String what, int failures, String mention) throws IOException {
        Path root = Files.createTempDirectory("engine-api");
        for (String[] f : new String[][] {{"x/src/commonMain/kotlin/A.kt", a}, {"y/src/jvmMain/kotlin/B.kt", b},
            {"y/src/jvmTest/kotlin/T.kt", "package t\n\nimport b.Ours\n\n@EngineApi\nfun inATest(x: Ours): Unit = Unit\n"}}) {
            Files.createDirectories(root.resolve(f[0]).getParent());
            Files.writeString(root.resolve(f[0]), f[1]);
        }
        List<String> got = new ArrayList<>();
        run(root, got);
        boolean counted = failures < 0 ? !got.isEmpty() : got.size() == failures;
        if (!counted || (!mention.isEmpty() && got.stream().noneMatch(s -> s.contains(mention)))) {
            System.err.println("selftest FAILED: " + what + ": expected " + (failures < 0 ? "a failure" : failures + " failure(s)") + " mentioning '" + mention + "', got " + got);
            System.exit(1);
        }
    }
}
