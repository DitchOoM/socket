import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Whoever takes from a queue in a loop gives the other coroutines of its thread their turn.
 *
 *     java scripts/QueueTurnCheck.java <repository root>
 *     java scripts/QueueTurnCheck.java --selftest
 *
 * A take that finds something does not suspend. `Unclaimed` (`:io`) has the turn built in (`InlineRun`, one in 64 takes): use it and nothing is to
 * be done here. A production source that
 * - makes a kotlinx `Channel`, a `News`, a `callbackFlow` or a `channelFlow`,
 * - accepts from the system (`accept()`, `accept(wait)`, the seat's or the ring's accept), or
 * - is a `receiveStep` of its own
 * stands in scripts/queue-turns.txt, with the number of such places, so one more is found too, and with one of
 *     path count turn                  the file gives the turn itself: it asks `turnDue`, `owesTurn` or `handOnEach`, or takes from an `Unclaimed`
 *     path count turn-in other/path    the loop is in that file, which gives the turn
 *     path count ours reason           why a take from it needs no turn
 * A line whose count is not the file's any more fails, and so does a scan that finds no source. The test kits, the benchmarks and the tools are
 * not looked at.
 */
public class QueueTurnCheck {
    static final String LIST = "scripts/queue-turns.txt";
    static final Pattern NOT_THE_LIBRARY = Pattern.compile("benchmarks|testkit|testsuite|test-shared|test-harness|tools|ios-probe|build-logic|quic-trace-tools|js-check|js-slice"
        + "|quic-quiche-testfixture|quic-quiche-sim|api-ksp|http-ksp|build|.*-testkit");
    static final Pattern PRODUCTION = Pattern.compile("\\w*(Main|Impl)|seatShared|loopShared");
    static final Pattern PLACE = Pattern.compile("(?<![\\w.])Channel\\s*(?:<[^()=;{}]*>)?\\s*\\(|(?<![\\w.])News\\s*\\(\\s*\\)|\\b(?:callbackFlow|channelFlow)\\b\\s*(?:<[^()=;{}]*>\\s*)?\\{"
        + "|\\.accept\\((?:wait|until\\.deadline\\(\\w+\\)|Deadline\\.\\w+)?\\)|\\bditchoom_seat_accept\\s*\\(|\\b\\w*prep_accept\\w*\\s*\\(|\\bsuspend\\s+fun\\s+receiveStep\\s*\\([^)]*\\)\\s*(?::\\s*\\w+\\s*)?[={]");
    static final Pattern TURN = Pattern.compile("\\b(?:turnDue|owesTurn|handOnEach)\\b|\\bUnclaimed\\s*<[^()=;{}]*>\\s*\\(");

    record Line(int count, String how, String rest) {}

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: QueueTurnCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int seen = run(Path.of(args[0]), failures);
        System.out.println("QueueTurnCheck: " + seen + " production sources looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("QueueTurnCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static int run(Path root, List<String> failures) throws IOException {
        Map<String, Line> listed = new TreeMap<>();
        Path file = root.resolve(LIST);
        if (Files.isRegularFile(file)) {
            for (String line : Files.readAllLines(file)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] p = t.split("\\s+", 4);
                boolean good = p.length >= 3 && p[1].matches("[1-9]\\d*")
                    && (p[2].equals("turn") ? p.length == 3 : (p[2].equals("turn-in") || p[2].equals("ours")) && p.length == 4);
                if (!good) failures.add(LIST + ": `" + t + "` is not `path count turn`, or `path count` and `turn-in path`, or `ours reason`");
                else listed.put(p[0], new Line(Integer.parseInt(p[1]), p[2], p.length == 4 ? p[3] : ""));
            }
        }
        int seen = 0;
        for (Path source : sources(root)) {
            seen++;
            String rel = root.relativize(source).toString().replace('\\', '/');
            String code = code(Files.readString(source));
            List<Integer> places = new ArrayList<>();
            for (Matcher m = PLACE.matcher(code); m.find();) places.add(lineOf(code, m.start()));
            Line line = listed.remove(rel);
            if (places.isEmpty() && line == null) continue;
            if (line == null) {
                failures.add(rel + ":" + places.get(0) + ": takes from a queue of its own: use `Unclaimed` (com.ditchoom.io), which gives the others of the thread"
                    + " their turn, or say in " + LIST + " how it does");
                continue;
            }
            if (places.size() != line.count) {
                failures.add(LIST + ": " + rel + " has " + places.size() + " such places (lines " + places + ") and not " + line.count + ": look at each, then correct the line");
                continue;
            }
            switch (line.how) {
                case "turn" -> {
                    if (!TURN.matcher(code).find()) failures.add(rel + ": is listed as giving a turn, and asks for none");
                }
                case "turn-in" -> {
                    Path other = root.resolve(line.rest);
                    if (!Files.isRegularFile(other) || !TURN.matcher(code(Files.readString(other))).find()) {
                        failures.add(rel + ": its loop is said to be in " + line.rest + ", which gives no turn");
                    }
                }
                default -> { }
            }
        }
        for (String gone : listed.keySet()) failures.add(LIST + ": " + gone + " is no production source: drop the line");
        if (seen == 0) failures.add("no production source found; refusing to pass an empty scan");
        return seen;
    }

    static List<Path> sources(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> modules = new ArrayList<>();
        modules.add(root);
        try (Stream<Path> top = Files.list(root)) {
            top.filter(Files::isDirectory).filter(p -> !NOT_THE_LIBRARY.matcher(p.getFileName().toString()).matches()).sorted().forEach(modules::add);
        }
        for (Path module : modules) {
            Path src = module.resolve("src");
            if (!Files.isDirectory(src)) continue;
            List<Path> sets = new ArrayList<>();
            try (Stream<Path> s = Files.list(src)) {
                s.filter(Files::isDirectory).filter(p -> PRODUCTION.matcher(p.getFileName().toString()).matches()).sorted().forEach(sets::add);
            }
            for (Path set : sets) {
                try (Stream<Path> walk = Files.walk(set)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    static int lineOf(String code, int at) {
        int line = 1;
        for (int i = 0; i < at; i++) if (code.charAt(i) == '\n') line++;
        return line;
    }

    /** [text] with its comments and the insides of its strings blanked, line for line. */
    static String code(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0, n = text.length();
        while (i < n) {
            int end;
            if (text.startsWith("//", i)) {
                end = text.indexOf('\n', i);
                if (end < 0) end = n;
            } else if (text.startsWith("/*", i)) {
                int depth = 1;
                end = i + 2;
                while (end < n && depth > 0) {
                    if (text.startsWith("/*", end)) { depth++; end += 2; }
                    else if (text.startsWith("*/", end)) { depth--; end += 2; }
                    else end++;
                }
            } else if (text.startsWith("\"\"\"", i)) {
                int close = text.indexOf("\"\"\"", i + 3);
                end = close < 0 ? n : close + 3;
            } else if (text.charAt(i) == '"') {
                end = i + 1;
                while (end < n && text.charAt(end) != '"' && text.charAt(end) != '\n') end += text.charAt(end) == '\\' ? 2 : 1;
                end = Math.min(n, end + 1);
            } else if (text.charAt(i) == '\'' && i + 2 < n && (text.charAt(i + 1) == '\\' || text.charAt(i + 2) == '\'')) {
                end = text.indexOf('\'', i + 2);
                end = end < 0 ? n : end + 1;
            } else {
                out.append(text.charAt(i++));
                continue;
            }
            for (int k = i; k < end; k++) out.append(text.charAt(k) == '\n' ? '\n' : ' ');
            i = end;
        }
        return out.toString();
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path tmp = Files.createTempDirectory("queue-turns");
        String src = "tcp/src/commonMain/kotlin/";
        write(tmp, src + "Clean.kt", "/** Channel<Int>() */\nclass A { val q = Unclaimed<Int>(); suspend fun next() = q.take(); val c: Channel<Int> = given; val r = Channel.RENDEZVOUS }\n");
        write(tmp, src + "Turn.kt", "suspend fun loop() { while (true) { if (inARow.turnDue()) inARow.giveTurn(); server.accept() } }\n");
        write(tmp, src + "Engine.kt", "suspend fun accept() = ditchoom_seat_accept(fd)\n");
        write(tmp, src + "Ours.kt", "val asks = Channel<Map<Int, String>>(Channel.UNLIMITED)\nval word = News()\n");
        String list = "# how\n" + src + "Turn.kt 1 turn\n" + src + "Engine.kt 1 turn-in " + src + "Turn.kt\n" + src + "Ours.kt 2 ours only the app asks\n";
        write(tmp, LIST, list);
        write(tmp, "tcp/src/commonTest/kotlin/T.kt", "val c = Channel<Int>()\n");
        write(tmp, "tcp-testkit/src/commonMain/kotlin/K.kt", "val c = Channel<Int>()\n");
        expect(tmp, "clean tree", 0, "");
        String[][] planted = {
            {"tcp/src/appleNativeImpl", "val c = Channel<NWSocketWrapper>(waiting, onUndeliveredElement = { it.end() })\n"},
            {"http3/src/commonMain", "class Q { private val arrived = News() }\n"},
            {"tcp/src/commonJvmMain", "fun f(s: ServerSocketChannel) {\n    while (true) s.accept()\n}\n"},
            {"tcp/src/jsMain", "fun f() = callbackFlow { }\n"},
            {"udp/src/linuxMain", "override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = lane.step(handler)\n"},
            {"tcp/src/seatShared", "val c = Channel(8)\n"},
        };
        for (String[] p : planted) {
            Path at = tmp.resolve(p[0] + "/kotlin/Planted.kt");
            write(tmp, p[0] + "/kotlin/Planted.kt", p[1]);
            expect(tmp, "planted in " + p[0], 1, "takes from a queue of its own");
            Files.delete(at);
        }
        write(tmp, src + "Ours.kt", "val asks = Channel<Int>()\nval word = News()\nval more = Channel<Int>()\n");
        expect(tmp, "one more in a listed file", 1, "has 3 such places");
        write(tmp, src + "Ours.kt", "val asks = Channel<Int>()\nval word = News()\n");
        write(tmp, src + "Turn.kt", "suspend fun loop() { while (true) server.accept() }\n");
        expect(tmp, "a turn that was taken out", 2, "is listed as giving a turn, and asks for none");
        expect(tmp, "and the engine whose loop that was", 2, "which gives no turn");
        write(tmp, src + "Turn.kt", "suspend fun loop() { while (true) { if (r.owesTurn()) r.giveTurn(); server.accept() } }\n");
        write(tmp, LIST, list + src + "Gone.kt 1 turn\n");
        expect(tmp, "a line for no file", 1, "is no production source");
        write(tmp, LIST, list.replace(" only the app asks", ""));
        expect(tmp, "a line without a reason", 2, "is not `path count turn`");
        expect(Files.createTempDirectory("queue-turns-empty"), "no sources", 1, "refusing to pass an empty scan");
        System.out.println("QueueTurnCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void write(Path root, String rel, String text) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    static void expect(Path root, String what, int failures, String mention) throws IOException {
        List<String> got = new ArrayList<>();
        run(root, got);
        if (got.size() != failures || (!mention.isEmpty() && got.stream().noneMatch(s -> s.contains(mention)))) {
            System.err.println("selftest FAILED: " + what + ": expected " + failures + " failure(s) mentioning '" + mention + "', got " + got);
            System.exit(1);
        }
    }
}
