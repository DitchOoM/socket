import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An options type can gain a field without breaking a compiled caller (owner decision O1, alpha10 step A12), and what a public type says of a
 * state can gain a case.
 *
 *     java scripts/OptionsGrowthCheck.java <repository root>
 *     java scripts/OptionsGrowthCheck.java --selftest
 *
 * Three proofs.
 *
 * 1. The committed ABI dump (`<module>/api/macos/jvm/<module>.api`, which `checkKotlinAbi` keeps equal to the code) of every
 *    covered options type has no public constructor, no `copy`, no `componentN`. A compiled caller can then only call `Default`
 *    (or `of`) and the `with` functions, and a new setting is one more `with` function and a private constructor that no caller
 *    links to. A covered type that regains one of those fails; so does a covered type that is missing from the dump (renamed
 *    or deleted: the list below is edited with it) and a scan that finds none.
 * 2. `--selftest` grows a type for real: it compiles an options class of the shape above (v1), compiles a caller against it,
 *    replaces the class with a v2 that gained a field (a new private constructor, a new `with` function, a new getter), and runs
 *    the caller built against v1 on v2: it must run. The same is done with a public-constructor class, which must fail with
 *    `NoSuchMethodError`: that is what shows the fixture can see a break. (A japicmp-style comparison of the two dumps is not
 *    needed: the JVM linking the old caller is the comparison.)
 *
 * 3. A Boolean has two answers for ever: a third state, or why it is so, does not fit in, and a sealed answer takes one more case. So a public
 *    Boolean property of a type that is a connection, a listener, a stream, or options (STATEFUL) fails, in every module's dump, unless a line
 *    `module package/Type.property reason` in scripts/public-booleans-allowed.txt has it. That list only shrinks: a line whose property is gone
 *    fails until it is removed, so a new one stands out in a review. And no public declaration is named `...ForTesting` or alike, with no list:
 *    what a test needs of a published module is in a published test kit.
 *
 * Covered: the public options, config, settings and limits types of :tcp, :udp, :io, the root transport module, :http1, :http-core,
 * :quic, :http3, :http-quic, :webtransport, :http2 and :http. Left out on purpose: `Http3Settings` (the peer's parsed SETTINGS,
 * a reading, not a setting a caller makes) and the sealed policy families of :quic (`IdleTimeout`, `Pacing`, ...: their cases with fields are
 * `@Value` classes, which O1 allows).
 */
public final class OptionsGrowthCheck {
    /** Dump file of each covered module, and the covered classes in it (JVM names, `/` separated, nested with `$`). */
    static final List<String[]> COVERED = List.of(
        new String[] {"tcp/api/macos/jvm/tcp.api", "com/ditchoom/tcp/TlsConfig", "com/ditchoom/tcp/TcpConfig", "com/ditchoom/tcp/TlsServerConfig",
            "com/ditchoom/tcp/TcpOptions"},
        new String[] {"udp/api/macos/jvm/udp.api", "com/ditchoom/udp/MulticastMembership",
            "com/ditchoom/udp/ShareLimits", "com/ditchoom/udp/FirstBytes", "com/ditchoom/udp/LinkSpec", "com/ditchoom/udp/LoopsOptions",
            "com/ditchoom/udp/LinkBind$Wildcard", "com/ditchoom/udp/LinkBind$Group"},
        new String[] {"io/api/macos/jvm/io.api", "com/ditchoom/io/datagram/HostOptions", "com/ditchoom/io/datagram/DatagramSlots",
            "com/ditchoom/io/datagram/DatagramHost"},
        new String[] {"api/macos/jvm/socket.api", "com/ditchoom/transport/datagram/DatagramSendOptions", "com/ditchoom/transport/datagram/Dscp$Code",
            "com/ditchoom/transport/datagram/HopLimitPreference$Hops", "com/ditchoom/transport/TransportConfig", "com/ditchoom/transport/IoTuning",
            "com/ditchoom/transport/ConnectPacing$Staggered", "com/ditchoom/transport/SlowStep$Over"},
        new String[] {"http1/api/macos/jvm/http1.api", "com/ditchoom/http/h1/H1Settings", "com/ditchoom/http/h1/H1ServerSettings"},
        new String[] {"http-core/api/macos/jvm/http-core.api", "com/ditchoom/http/HeadLimits", "com/ditchoom/http/server/HttpServerOptions",
            "com/ditchoom/http/server/ServerLimits", "com/ditchoom/http/server/ServerWaits"},
        new String[] {"quic/api/macos/jvm/quic.api", "com/ditchoom/quic/DatagramOptions", "com/ditchoom/quic/QuicTlsConfig",
            "com/ditchoom/quic/StreamPriority", "com/ditchoom/quic/QuicAbortCodes", "com/ditchoom/quic/trace/QlogBudget",
            "com/ditchoom/quic/tuning/FlowControl", "com/ditchoom/quic/IdleTimeout$After", "com/ditchoom/quic/KeepAlivePolicy$Every",
            "com/ditchoom/quic/QuicCloseLinger$UntilPeerDone", "com/ditchoom/quic/tuning/InitialCongestionWindow$Packets",
            "com/ditchoom/quic/tuning/Pacing$Limited", "com/ditchoom/quic/DatagramQueueLength",
            "com/ditchoom/quic/QuicClientOptions", "com/ditchoom/quic/QuicServerOptions", "com/ditchoom/quic/trace/QuicTraceCapture"},
        new String[] {"http3/api/macos/jvm/http3.api", "com/ditchoom/http/h3/DatagramQueueBound",
            "com/ditchoom/http/h3/webtransport/WebTransportLimits", "com/ditchoom/http/h3/webtransport/Http3WebTransportOptions",
            "com/ditchoom/http/h3/server/Http3ServerOptions", "com/ditchoom/http/h3/server/H3ServerSettings"},
        new String[] {"webtransport/api/macos/jvm/webtransport.api", "com/ditchoom/webtransport/WebTransportOptions", "com/ditchoom/webtransport/WebTransportAnswer"},
        new String[] {"http2/api/macos/jvm/http2.api", "com/ditchoom/http/h2/H2Settings", "com/ditchoom/http/h2/H2ServerSettings"},
        new String[] {"http/api/macos/jvm/http.api", "com/ditchoom/http/h2/client/Http2Options", "com/ditchoom/http/serving/Http2ServerOptions",
            "com/ditchoom/http/serving/HttpTcpServerOptions"},
        new String[] {"http/api/macos/jvm/http.api", "com/ditchoom/http/client/HttpSettings", "com/ditchoom/http/client/PoolLimits",
            "com/ditchoom/http/client/Lifetime$Bounded"},
        new String[] {"http-quic/api/macos/jvm/http-quic.api", "com/ditchoom/http/quic/Http3QuicOptions"},
        new String[] {"address/api/macos/jvm/address.api", "com/ditchoom/address/Backlog$AtMost"});

    /**
     * The dumps scanned for any further public class named like an options type: every module's JVM dump and every module's macOS klib
     * dump (the Apple, JS and native-only classes the JVM dump does not hold), found by walking the tree, so a new module is scanned
     * without an edit here.
     */
    static List<Path> scanned(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>(List.of(root));
        try (var dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).filter(d -> !d.getFileName().toString().startsWith(".")).sorted().forEach(tops::add);
        }
        for (Path top : tops) {
            Path jvm = top.resolve("api/macos/jvm");
            if (Files.isDirectory(jvm)) {
                try (var files = Files.list(jvm)) {
                    files.filter(p -> p.toString().endsWith(".api")).sorted().forEach(out::add);
                }
            }
            Path klib = top.resolve("api/macos");
            if (Files.isDirectory(klib)) {
                try (var files = Files.list(klib)) {
                    files.filter(p -> p.toString().endsWith(".klib.api")).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    /** Named like an options type, left alone on purpose (see the class comment): the scan skips it. */
    static final Set<String> EXEMPT = Set.of(
        // One datagram's send options packed in a Long value class (the per-record hot path, 0 B): grows by a new builder + reader over unused bits, and has no copy/componentN.
        "com/ditchoom/io/datagram/SendOptions");

    static final Pattern OPTIONS_NAME = Pattern.compile("(Options|Config|Configuration)$|/(H1|H2|Http)(Server)?Settings$|/(WebTransport|Pool|Share|Head)Limits$");
    static final Pattern CLASS = Pattern.compile("^public (?:final |abstract )?(?:synthetic )?(class|interface|annotation|enum class)? ?(?:class )?(\\S+)(?: .*)?\\{$");
    static final Pattern BAD_MEMBER = Pattern.compile("^\\s+public (?:static )?(?:final |synthetic |fun )*(?:fun )?(<init>|copy|copy\\$default|component\\d+) .*$");

    static final Pattern JVM_CLASS = Pattern.compile("^public (?:(?:final|abstract|synthetic) )*class (\\S+)");
    /** A klib dump's top-level class: `final class com.ditchoom.tcp/TcpConfig {` (a nested class has a dotted name after the slash). */
    static final Pattern KLIB_CLASS = Pattern.compile("^(?:final |abstract |open |sealed )*class ([\\w.]+/\\w+)\\b");

    static final String BOOLEANS = "scripts/public-booleans-allowed.txt";
    /** The types whose Booleans are looked at: what lives and ends, and what is set. A case of a tuning family is an option too. */
    static final Pattern STATEFUL = Pattern.compile("(Connection|Listener|Server|Channel|Tunnel|Tunnels|Session|Stream|Link|Exchange|Call|Client|Monitor"
        + "|Options|Config|Configuration|Settings|Limits|Policy)$|^com\\.ditchoom\\.quic\\.tuning/");
    static final Pattern KLIB_BOOLEAN = Pattern.compile("fun <get-(\\w+)>\\(\\): kotlin/Boolean // ([\\w.]+/[\\w.]+)\\.\\1\\.<get-");
    /** A declaration of a klib dump (its name stands in the comment) and of a JVM or Android dump. */
    static final Pattern KLIB_FOR_TESTS = Pattern.compile("// ([\\w.]+/[\\w.<>-]*For(?:Testing|Tests?))(?=[|.])");
    static final Pattern JVM_FOR_TESTS = Pattern.compile("^\\s*public .*?(?:fun|field|class|interface) (\\S*For(?:Testing|Tests?))(?=[ (]|$)");

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--selftest")) {
            System.exit(selftest());
        }
        if (args.length != 1) {
            System.err.println("usage: OptionsGrowthCheck <repository root> | --selftest");
            System.exit(2);
        }
        Path root = Path.of(args[0]);
        List<String> problems = check(root);
        problems.forEach(System.err::println);
        System.out.println("OptionsGrowthCheck: " + COVERED.stream().mapToInt(c -> c.length - 1).sum() + " covered options types, " + problems.size() + " problems");
        System.exit(problems.isEmpty() ? 0 : 1);
    }

    static List<String> check(Path root) throws IOException {
        List<String> problems = new ArrayList<>();
        for (String[] covered : COVERED) {
            Path dump = root.resolve(covered[0]);
            if (!Files.exists(dump)) {
                problems.add(covered[0] + ": the ABI dump is missing");
                continue;
            }
            List<String> lines = Files.readAllLines(dump);
            for (int i = 1; i < covered.length; i++) {
                String type = covered[i];
                List<String> body = classBody(lines, type);
                if (body == null) {
                    problems.add(covered[0] + ": covered type " + type + " is not in the dump (renamed or deleted: edit COVERED)");
                    continue;
                }
                problems.addAll(violations(covered[0], type, body));
            }
        }
        // Any other class named like an options type must be covered.
        Set<String> covered = new TreeSet<>();
        for (String[] c : COVERED) for (int i = 1; i < c.length; i++) covered.add(c[i]);
        int scanned = 0;
        for (Path dump : scanned(root)) {
            String rel = root.relativize(dump).toString().replace('\\', '/');
            boolean klib = rel.endsWith(".klib.api");
            for (String line : Files.readAllLines(dump)) {
                Matcher m = (klib ? KLIB_CLASS : JVM_CLASS).matcher(line);
                if (!m.find()) continue;
                String name = klib ? m.group(1).replace('.', '/') : m.group(1);
                if (OPTIONS_NAME.matcher(name).find() && !name.contains("$")) {
                    scanned++;
                    if (!covered.contains(name) && !EXEMPT.contains(name)) problems.add(rel + ": " + name + " is named like an options type and is not covered: give it the options shape and add it to COVERED");
                }
            }
        }
        problems.addAll(booleans(root));
        problems.addAll(forTests(root));
        if (scanned == 0) problems.add("the scan found no options type in any dump: the dumps moved or the name pattern is wrong");
        return problems;
    }

    /** The module a dump belongs to: `tcp/api/macos/tcp.klib.api` is `tcp`'s, `api/macos/socket.klib.api` the root's. */
    static String moduleOf(String rel) {
        return rel.startsWith("api/") ? "(root)" : rel.substring(0, rel.indexOf('/'));
    }

    static List<String> booleans(Path root) throws IOException {
        List<String> problems = new ArrayList<>();
        Set<String> allowed = new TreeSet<>();
        Path list = root.resolve(BOOLEANS);
        if (Files.isRegularFile(list)) {
            for (String line : Files.readAllLines(list)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] parts = t.split("\\s+", 3);
                if (parts.length < 3) problems.add(BOOLEANS + ": `" + t + "` needs `module package/Type.property reason`");
                else if (!allowed.add(parts[0] + " " + parts[1])) problems.add(BOOLEANS + ": " + parts[1] + " is listed twice");
            }
        }
        Set<String> found = new TreeSet<>();
        for (Path dump : scanned(root)) {
            String rel = root.relativize(dump).toString().replace('\\', '/');
            if (!rel.endsWith(".klib.api")) continue;
            for (String line : Files.readAllLines(dump)) {
                Matcher m = KLIB_BOOLEAN.matcher(line);
                if (m.find() && STATEFUL.matcher(m.group(2)).find()) found.add(moduleOf(rel) + " " + m.group(2) + "." + m.group(1));
            }
        }
        for (String f : found) {
            if (!allowed.contains(f)) problems.add(f + " is a public Boolean of a type with a state: answer a sealed type (or an enum for an option), which can gain a case");
        }
        for (String a : allowed) if (!found.contains(a)) problems.add(BOOLEANS + ": " + a + " is no longer there: drop the line");
        return problems;
    }

    static List<String> forTests(Path root) throws IOException {
        List<Path> dumps = scanned(root);
        for (Path jvm : List.copyOf(dumps)) {
            Path android = jvm.getParent().resolveSibling("android").resolve(jvm.getFileName());
            if (Files.isRegularFile(android)) dumps.add(android);
        }
        Set<String> problems = new TreeSet<>();
        for (Path dump : dumps) {
            String rel = root.relativize(dump).toString().replace('\\', '/');
            Pattern named = rel.endsWith(".klib.api") ? KLIB_FOR_TESTS : JVM_FOR_TESTS;
            for (String line : Files.readAllLines(dump)) {
                Matcher m = named.matcher(line);
                if (m.find()) problems.add(rel + ": " + m.group(1) + " is public and named for tests: make it internal, or put it into a published test kit");
            }
        }
        return new ArrayList<>(problems);
    }

    /** The lines of [type]'s class block in a dump, or null. */
    static List<String> classBody(List<String> lines, String type) {
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (l.startsWith("public ") && l.contains(" class " + type + " ") || l.startsWith("public ") && l.endsWith(" class " + type + " {")) {
                List<String> body = new ArrayList<>();
                for (int j = i + 1; j < lines.size() && !lines.get(j).equals("}"); j++) body.add(lines.get(j));
                return body;
            }
        }
        return null;
    }

    static List<String> violations(String file, String type, List<String> body) {
        List<String> out = new ArrayList<>();
        for (String l : body) {
            Matcher m = BAD_MEMBER.matcher(l);
            if (m.matches()) out.add(file + ": " + type + " has " + l.strip() + " (an options type has no public constructor, copy or componentN: a new field would break a compiled caller)");
        }
        return out;
    }

    // ---- selftest ----

    static int selftest() throws Exception {
        int failures = 0;
        // the dump rule
        List<String> clean = List.of("\tpublic static final field Companion Lcom/x/O$Companion;", "\tpublic fun equals (Ljava/lang/Object;)Z",
            "\tpublic final fun withA (I)Lcom/x/O;", "\tprivate fun <init> (I)V".replace("private", "private"));
        if (!violations("f", "com/x/O", clean).isEmpty()) {
            System.err.println("SELFTEST: a clean options dump was flagged");
            failures++;
        }
        for (String planted : List.of("\tpublic fun <init> ()V", "\tpublic synthetic fun <init> (IILkotlin/jvm/internal/DefaultConstructorMarker;)V",
            "\tpublic final fun copy (I)Lcom/x/O;", "\tpublic static synthetic fun copy$default (Lcom/x/O;IILjava/lang/Object;)Lcom/x/O;", "\tpublic final fun component1 ()I")) {
            if (violations("f", "com/x/O", List.of(planted)).isEmpty()) {
                System.err.println("SELFTEST: a planted options violation was not caught: " + planted);
                failures++;
            }
        }
        failures += selftestOfNames();
        // the real growth: compile v1 + caller, swap in v2, run the caller
        Path tmp = Files.createTempDirectory("options-growth");
        try {
            String shaped1 = "package fx; public final class Shaped { public static final Shaped Default = new Shaped(1); private final int a;"
                + " private Shaped(int a) { this.a = a; } public int a() { return a; } public Shaped withA(int a) { return new Shaped(a); } }";
            String shaped2 = "package fx; public final class Shaped { public static final Shaped Default = new Shaped(1, 2); private final int a; private final int b;"
                + " private Shaped(int a, int b) { this.a = a; this.b = b; } public int a() { return a; } public int b() { return b; }"
                + " public Shaped withA(int a) { return new Shaped(a, b); } public Shaped withB(int b) { return new Shaped(a, b); } }";
            String broken1 = "package fx; public final class Open { public final int a; public Open(int a) { this.a = a; } public Open copy(int a) { return new Open(a); } }";
            String broken2 = "package fx; public final class Open { public final int a; public final int b; public Open(int a, int b) { this.a = a; this.b = b; }"
                + " public Open copy(int a, int b) { return new Open(a, b); } }";
            String caller = "package fx; public final class Caller { public static void main(String[] x) {"
                + " if (Shaped.Default.withA(7).a() != 7) throw new IllegalStateException(\"shaped\");"
                + " if (new Open(5).a != 5) throw new IllegalStateException(\"open\"); } }";
            String callerShaped = caller.replace(" if (new Open(5).a != 5) throw new IllegalStateException(\"open\");", "");
            String callerOpen = "package fx; public final class CallerOpen { public static void main(String[] x) { if (new Open(5).a != 5) throw new IllegalStateException(\"open\"); } }";
            Path v1 = tmp.resolve("v1"), v2 = tmp.resolve("v2"), cls = tmp.resolve("caller");
            write(v1.resolve("fx/Shaped.java"), shaped1);
            write(v1.resolve("fx/Open.java"), broken1);
            write(v2.resolve("fx/Shaped.java"), shaped2);
            write(v2.resolve("fx/Open.java"), broken2);
            write(cls.resolve("fx/CallerShaped.java"), callerShaped.replace("class Caller ", "class CallerShaped "));
            write(cls.resolve("fx/CallerOpen.java"), callerOpen);
            Path v1out = tmp.resolve("v1out"), v2out = tmp.resolve("v2out"), cout = tmp.resolve("cout");
            Files.createDirectories(v1out);
            Files.createDirectories(v2out);
            Files.createDirectories(cout);
            failures += run(tmp, 0, "javac", "-d", v1out.toString(), v1.resolve("fx/Shaped.java").toString(), v1.resolve("fx/Open.java").toString());
            failures += run(tmp, 0, "javac", "-d", cout.toString(), "-cp", v1out.toString(), cls.resolve("fx/CallerShaped.java").toString(), cls.resolve("fx/CallerOpen.java").toString());
            failures += run(tmp, 0, "javac", "-d", v2out.toString(), v2.resolve("fx/Shaped.java").toString(), v2.resolve("fx/Open.java").toString());
            // the caller built against v1 on v2
            failures += run(tmp, 0, "java", "-cp", cout + java.io.File.pathSeparator + v2out, "fx.CallerShaped");
            int broke = run(tmp, 1, "java", "-cp", cout + java.io.File.pathSeparator + v2out, "fx.CallerOpen");
            if (broke != 0) System.err.println("SELFTEST: the public-constructor control did not break: the fixture cannot see a break");
            failures += broke;
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        if (failures == 0) System.out.println("  options growth: dump rule planted 5/5, clean 1/1; public Booleans and names for tests 5/5; a shaped type grew a field under a v1 caller; the public-constructor control broke");
        return failures == 0 ? 0 : 1;
    }

    /** A tree with one of each: what is caught, what is let be, and a list that must shrink. */
    static int selftestOfNames() throws IOException {
        Path tmp = Files.createTempDirectory("public-names");
        int failures = 0;
        try {
            String getter = "        abstract fun <get-isOpen>(): kotlin/Boolean // com.x/%1$s.isOpen.<get-isOpen>|<get-isOpen>(){}[0]\n";
            write(tmp.resolve("a/api/macos/a.klib.api"), getter.formatted("MyConnection") + getter.formatted("Method")
                + "    final fun aTest(): kotlinx.coroutines.test.internal/JsPromiseInterfaceForTesting // com.x/Contract.aTest|aTest(){}[0]\n");
            write(tmp.resolve("a/api/macos/android/a.api"), "");
            failures += names(tmp, "a planted Boolean, and a name that says nothing of a state", 1, "com.x/MyConnection.isOpen is a public Boolean");
            write(tmp.resolve(BOOLEANS), "a com.x/MyConnection.isOpen a reason\n");
            failures += names(tmp, "a listed one", 0, "");
            write(tmp.resolve(BOOLEANS), "a com.x/MyConnection.isOpen a reason\na com.x/MyConnection.gone a reason\n");
            failures += names(tmp, "a line whose property is gone", 1, "gone is no longer there");
            write(tmp.resolve(BOOLEANS), "a com.x/MyConnection.isOpen a reason\n");
            write(tmp.resolve("a/api/macos/jvm/a.api"), "public final class com/x/A {\n\tpublic final fun other ()V\n}\n");
            write(tmp.resolve("a/api/macos/android/a.api"), "public final class com/x/A {\n\tpublic final fun resetForTesting ()V\n}\n");
            failures += names(tmp, "a declaration for tests in the Android dump", 1, "resetForTesting is public and named for tests");
            write(tmp.resolve("a/api/macos/android/a.api"), "");
            write(tmp.resolve("b/api/macos/b.klib.api"), "final fun com.x/openForTests() // com.x/openForTests|openForTests(){}[0]\n");
            failures += names(tmp, "a declaration for tests in a klib dump", 1, "openForTests is public and named for tests");
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        return failures;
    }

    static int names(Path tmp, String what, int expected, String text) throws IOException {
        List<String> problems = booleans(tmp);
        problems.addAll(forTests(tmp));
        if (problems.size() == expected && (expected == 0 || problems.get(0).contains(text))) return 0;
        System.err.println("SELFTEST: " + what + ": expected " + expected + " with `" + text + "`, got " + problems);
        return 1;
    }

    static void write(Path p, String text) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    /** Runs a command; returns 0 when its exit status was [expect] (any non-zero when expect is 1), else 1. */
    static int run(Path dir, int expect, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        int status = p.waitFor();
        boolean ok = expect == 0 ? status == 0 : status != 0 && out.contains("NoSuchMethodError");
        if (!ok) System.err.println("SELFTEST: " + String.join(" ", cmd) + " exited " + status + ", expected " + (expect == 0 ? "0" : "a NoSuchMethodError") + "\n" + out);
        return ok ? 0 : 1;
    }
}
