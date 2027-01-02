import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The project's seven defaults, checked on the production sources of the run-to-completion QUIC core
 * (quic-quiche/src/*Main/kotlin/com/ditchoom/quic/quiche/core/**). A violation fails the build.
 *
 *     java scripts/CoreDefaultsCheck.java <repository root>
 *     java scripts/CoreDefaultsCheck.java --selftest
 *
 * Rule Z's exception check also refuses a bare exception: a `require(..)`/`check(..)` with no typed failure behind it, and a `throw` of
 * a JDK or Kotlin generic type (IllegalStateException, IllegalArgumentException, RuntimeException, Exception, UnsupportedOperationException,
 * NoSuchElementException, IndexOutOfBoundsException), with or without a message: deleting the message does not make it typed. Failures are
 * sealed outcomes, or named exception types with typed fields for a true invariant breach; a throw of a class declared in the repo passes.
 *
 * Text rules on comment- and string-stripped Kotlin: no locks, no Boolean property, no nullable type, no message
 * exceptions, `throw` only in the edge, no ByteArray without the boundary suppression, no thread started from an
 * initializer, `suspend` only in the edge and resolver, no throwing `withTimeout` (a core deadline is a
 * `withTimeoutOrNull` mapped to a sealed answer), the native stack and library loaded only behind the setup lane's
 * proof, and no buffer factory of the core's own: buffers come
 * from the factory the caller injected. Finding no file at all is a failure: a scan that matched
 * nothing must not look like a clean one.
 *
 * `--rules=all` adds the composition rules of the core design (section 11: D S W E O I B V F Q T P M C L, and H:
 * a `@SingleOwner` state is held mutably only in the file its annotation names; and R: the test code of every QUIC module
 * enters coroutines only through the flight-recording wrappers, so a failing QUIC test writes and names its
 * connections' recordings; and G: no production source of a published module names a seedable random generator, and
 * no committed API dump has one in a signature or lists a class of the simulation module's seeding API; and K: every public
 * variant of a public sealed type in a published module is a `data object`, a `value class`, a `@Value` class or a `@Handle`, never a
 * `data class` (and no public Options or Config type is a data class); and `package`: a published
 * module declares nothing public in an `.internal` or `.core` package, and no two of them share a package; and `twin`: no test source declares a
 * top-level class with the full name of a production one; and X: a gating test
 * asserts on no real time it measured, nor on what a real sleep let happen first, so no outcome depends on machine speed; see
 * `TESTING_STRATEGY.md` and `scripts/test-speed-baseline.txt`; and J: no source set that compiles to Kotlin/JS or wasmJs writes an
 * unpaired surrogate into a string, directly or through a foldable concatenation, because the JS output can turn it into "?"; and
 * JDK17: no JVM source (main or test) the 17 base compiles names a JDK 18+ API, because tests are not compiled with `-Xjdk-release`
 * and a call that is not in 17 fails only at run time, on the launcher consumers use (a test's `Thread.threadId()` crashed every
 * allocation gate under a JDK 17 launcher); the jvm21Main tier and its tests are exempt; and LC: a Lincheck model holds heap buffers); the
 * default `--rules=legacy` is the seven defaults only, because the old core tree is deleted in a later step.
 * `--selftest` exercises every rule of both sets.
 *
 * Both rule sets also scan the sans-io contract (sans-io/ and sans-io-testkit/ production sources, `sansioScan`): the
 * seven defaults as text rules, where `throw` (typed wiring errors) and `suspend` (Clock, Transport) are part of the
 * contract, plus its own stability rules: no `data class`/`data object` (R2), no `enum class` in sans-io (open sets are
 * value classes, R2), and no kotlinx.coroutines (the module's promise; its build check is `verifyNoCoroutines`). http1, http2 and http-core's machine side (outside `server`) name none either, by source (`http-machine-coroutines`). The
 * test kit is test support: it may build buffers, carry assertion messages and keep private enums. Rule K does not
 * scan sans-io, whose R2 forbids the data classes K asks for.
 */
public class CoreDefaultsCheck {
    record Rule(String name, Pattern pattern, List<String> exemptPieces) {}

    record Finding(String file, int line, String rule, String text) {
        @Override
        public String toString() {
            return file + ":" + line + ": " + rule + ": " + text.strip();
        }
    }

    static final List<Rule> LINE_RULES = List.of(
        new Rule("lock", Pattern.compile(
            "\\bsynchronized\\s*\\(|@Synchronized\\b|\\bMutex\\b|\\bSemaphore\\b|\\bReentrant(ReadWrite)?Lock\\b"
                + "|\\bStampedLock\\b|\\bThreadPoolExecutor\\b|\\bExecutors\\."), List.of()),
        // A stored Boolean is state; a getter computed from sealed state is a predicate, which default 3 allows.
        new Rule("boolean-property", Pattern.compile(
            "\\bvar\\s+`?\\w+`?\\s*:\\s*Boolean\\b|\\bval\\s+`?\\w+`?\\s*:\\s*Boolean\\b(?!\\s*get\\s*\\()"), List.of()),
        new Rule("nullable", Pattern.compile(
            "[:<,(]\\s*[A-Za-z_][\\w.]*(<[^=;{}]*>)?\\s*\\?(?![:.?])|\\)\\s*\\?(?![:.?\\s]*[\\w(])|\\bas\\?|\\barrayOfNulls\\b"),
            List.of()),
        new Rule("message-exception", Pattern.compile(
            "\\berror\\s*\\(|\\b(require|check)\\s*\\(.*\\)\\s*\\{|\\b(requireNotNull|checkNotNull)\\b|\\bTODO\\s*\\("),
            List.of()),
        new Rule("throw-outside-edge", Pattern.compile("\\bthrow\\b"), List.of("edge")),
        new Rule("suspend-outside-edge", Pattern.compile("\\bsuspend\\b"), List.of("edge", "resolve")),
        new Rule("own-buffer-factory", Pattern.compile(
            "\\bBufferFactory\\.(Default\\b|managed\\(|shared\\(|deterministic\\(|network\\(|wrapNativeAddress\\()"
                + "|\\bPlatformBuffer\\.(allocate|wrap)"), List.of()),
        // A throwing timeout raises TimeoutCancellationException, a cancellation the caller did not ask for, out of the
        // core: every core deadline is a withTimeoutOrNull whose null the code maps to a sealed answer.
        new Rule("throwing-timeout", Pattern.compile("\\bwithTimeout\\b(?!OrNull)"), List.of()),
        // The same by hand: a coroutine that ends with a cancellation ends without a word, so a failure thrown as one is lost. A
        // timeout or an end is thrown by its type; a cancel that was caught is passed on (`throw e`).
        new Rule("made-cancellation", Pattern.compile("\\bthrow\\s+(\\w+\\.)*CancellationException\\s*\\("), List.of()),
        new Rule("thread-in-initializer", Pattern.compile(
            "^\\s*(private\\s+|internal\\s+|protected\\s+)?(val|var)\\s+\\w+[^=]*=.*(\\bthread\\s*[({]|\\.start\\(\\))"),
            List.of()));

    static final Pattern BYTE_ARRAY = Pattern.compile("\\bByteArray\\b");
    static final Pattern INIT_BLOCK = Pattern.compile("\\binit\\s*\\{");
    static final Pattern THREAD_START = Pattern.compile("\\.start\\(\\)|\\bthread\\s*[({]|startVirtualThread|\\.ofPlatform\\(|\\.ofVirtual\\(");
    static final String BOUNDARY = "@Suppress(\"NoByteArrayInProd\")";

    public static void main(String[] args) throws IOException {
        boolean all = false;
        boolean selftest = false;
        boolean speedBaseline = false;
        String root = null;
        for (String arg : args) {
            if (arg.equals("--selftest")) selftest = true;
            else if (arg.equals("--write-speed-baseline")) speedBaseline = true;
            else if (arg.equals("--write-cause-baseline")) writeCauseBaseline = true;
            else if (arg.equals("--write-deadline-baseline")) writeDeadlineBaseline = true;
            else if (arg.equals("--write-allowlist")) writeAllowlist = true;
            else if (arg.equals("--allow-growth")) allowGrowth = true;
            else if (arg.equals("--rules=all")) all = true;
            else if (arg.equals("--rules=legacy")) all = false;
            else if (root == null && !arg.startsWith("--")) root = arg;
            else root = "";
        }
        writeSpeedBaseline = speedBaseline;
        if (selftest && root == null) {
            selfTest();
            return;
        }
        if (root == null || root.isEmpty()) {
            System.err.println("usage: CoreDefaultsCheck [--rules=legacy|all] <repository root> | --selftest");
            System.exit(2);
        }
        Path src = Path.of(root, "quic-quiche", "src");
        List<Path> files = new ArrayList<>();
        try (Stream<Path> sets = Files.list(src)) {
            for (Path set : sets.filter(p -> isProductionSet(p.getFileName().toString())).toList()) {
                Path core = set.resolve("kotlin/com/ditchoom/quic/quiche/core");
                if (!Files.isDirectory(core)) continue;
                try (Stream<Path> walk = Files.walk(core)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(files::add);
                }
            }
        }
        // The owned loop the transports share (:io-loop): the seven defaults as line rules, under both rule sets. The
        // composition rules are the QUIC core's design (its pieces and wiring), so they stay on core/.
        Path loopSrc = Path.of(root, "io-loop", "src");
        List<Path> loopFiles = new ArrayList<>();
        try (Stream<Path> sets = Files.list(loopSrc)) {
            for (Path set : sets.filter(p -> isProductionSet(p.getFileName().toString())).toList()) {
                Path loop = set.resolve("kotlin/com/ditchoom/io/loop");
                if (!Files.isDirectory(loop)) continue;
                try (Stream<Path> walk = Files.walk(loop)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(loopFiles::add);
                }
            }
        }
        if (loopFiles.isEmpty()) {
            System.err.println("CoreDefaultsCheck: no io-loop source file found under " + loopSrc + "; refusing to pass an empty scan");
            System.exit(1);
        }
        if (files.isEmpty()) {
            System.err.println("CoreDefaultsCheck: no core source file found under " + src + "; refusing to pass an empty scan");
            System.exit(1);
        }
        List<Finding> findings = new ArrayList<>();
        List<Path> tests = List.of();
        if (all) {
            List<Source> sources = new ArrayList<>();
            for (Path file : files) sources.add(new Source(src.relativize(file).toString(), Files.readString(file)));
            findings.addAll(analyzeAll(sources, true));
            tests = recordedScope(Path.of(root));
            if (tests.isEmpty()) {
                System.err.println("CoreDefaultsCheck: no QUIC test source found under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            for (Path test : tests) {
                String path = Path.of(root).relativize(test).toString();
                findings.addAll(ruleRecorded(path, Files.readString(test)));
            }
            for (String module : List.of("quic", "quic-quiche", "testsuite", "webtransport", "http3")) {
                Path moduleSrc = Path.of(root, module, "src");
                if (!Files.isDirectory(moduleSrc)) continue;
                try (Stream<Path> walk = Files.walk(moduleSrc)) {
                    for (Path file : walk.filter(p -> p.toString().endsWith(".kt")).sorted().toList()) {
                        findings.addAll(ruleIdleEquality(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
                        findings.addAll(ruleDetailWithoutElse(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
                    }
                }
            }
            List<Path> generators = generatorScope(Path.of(root));
            long dumps = generators.stream().filter(f -> f.toString().endsWith(".api")).count();
            if (generators.size() == dumps || dumps == 0) {
                System.err.println("CoreDefaultsCheck: rule G found " + (generators.size() - dumps) + " production sources and "
                    + dumps + " API dumps under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            for (Path file : generators) {
                String path = Path.of(root).relativize(file).toString().replace('\\', '/');
                findings.addAll(ruleGenerator(path, Files.readString(file)));
            }
            List<Path> timed = timeScope(Path.of(root));
            if (timed.isEmpty()) {
                System.err.println("CoreDefaultsCheck: rule T found no production source under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            for (Path file : timed) {
                findings.addAll(ruleTime(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
            }
            for (Path file : timed) {
                findings.addAll(ruleMemory(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
            }
            List<Source> variants = dataScope(Path.of(root));
            if (variants.isEmpty() || !hasPublicSealed(variants)) {
                System.err.println("CoreDefaultsCheck: rule K found " + variants.size() + " production sources and no public sealed type under "
                    + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            findings.addAll(ruleDataVariants(variants));
            List<Source> packaged = packageScope(Path.of(root));
            if (packaged.isEmpty()) {
                System.err.println("CoreDefaultsCheck: rule package found no production source under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            findings.addAll(rulePackage(packaged));
            List<Source> homes = kotlinSources(Path.of(root));
            if (homes.stream().noneMatch(f -> kindOfSet(setOf(f.path())) == Kind.TEST)) {
                System.err.println("CoreDefaultsCheck: rule twin found no test source under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            findings.addAll(ruleTwin(homes));
            List<Source> models = homes.stream().filter(f -> inModelScope(f.path())).toList();
            if (models.isEmpty()) {
                System.err.println("CoreDefaultsCheck: rule LC found no Lincheck model under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            for (Source model : models) findings.addAll(ruleModelMemory(model.path(), model.text()));
            List<Source> facts = factScope(Path.of(root));
            if (facts.stream().noneMatch(f -> f.text().contains("abstract class Fact"))) {
                System.err.println("CoreDefaultsCheck: rule fact found no Fact under " + root + "; refusing to pass an empty scan");
                System.exit(1);
            }
            findings.addAll(ruleFacts(facts));
            findings.addAll(ruleFailures(facts));
            findings.addAll(speedFindings(Path.of(root)));
            findings.addAll(allowListFindings(Path.of(root)));
            findings.addAll(portFindings(Path.of(root)));
            findings.addAll(idleFindings(Path.of(root)));
            findings.addAll(surrogateFindings(Path.of(root)));
            findings.addAll(testResultFindings(Path.of(root)));
            findings.addAll(jdk17Findings(Path.of(root)));
            findings.addAll(causeFindings(Path.of(root), writeCauseBaseline));
            findings.addAll(deadlineFindings(Path.of(root), writeDeadlineBaseline));
            findings.addAll(sourceSetFindings(Path.of(root), true));
            findings.addAll(virtualOwnerFindings(Path.of(root)));
        } else {
            for (Path file : files) {
                String piece = pieceOf(file);
                findings.addAll(check(src.relativize(file).toString(), piece, Files.readString(file)));
            }
        }
        for (Path file : loopFiles) {
            // loop/edge/ is the loop's caller side (a suspending wait for readiness), as core/edge/ is the QUIC core's; loop/uring/ is
            // Linux's coroutine engine, whose verbs suspend their caller and raise the typed ring failure, so it is an edge too.
            findings.addAll(checkLoopFile(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
        }
        // The TCP seat (the owned loop's TCP side, in :tcp) is held to L: the logic shared with Linux, and the JVM's side.
        for (String set : List.of("commonJvmMain", "seatShared")) {
            Path seatDir = Path.of(root, "tcp", "src", set, "kotlin", "com", "ditchoom", "tcp", "internal", "seat");
            if (!Files.isDirectory(seatDir)) {
                System.err.println("CoreDefaultsCheck: no TCP seat source found under " + seatDir + "; refusing to pass an empty scan");
                System.exit(1);
            }
            try (Stream<Path> walk = Files.walk(seatDir)) {
                for (Path file : walk.filter(p -> p.toString().endsWith(".kt")).sorted().toList()) {
                    findings.addAll(sizeFindings(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
                }
            }
        }
        List<Path> sansIo = sansIoScope(Path.of(root));
        if (sansIo.isEmpty()) {
            System.err.println("CoreDefaultsCheck: no sans-io production source found under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        for (Path file : sansIo) {
            String path = Path.of(root).relativize(file).toString().replace('\\', '/');
            findings.addAll(checkSansIo(path, Files.readString(file)));
        }
        // The module holds the wire (the files it had as the pure codec module) and the runtime on QUIC: only the wire is pure.
        List<Path> http3 = mainSources(Path.of(root), "http3").stream()
            .filter(p -> HTTP3_WIRE.contains(p.getFileName().toString())).toList();
        if (http3.isEmpty()) {
            System.err.println("CoreDefaultsCheck: no http3 production source found under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        for (Path file : http3) {
            findings.addAll(checkHttp3(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
        }
        // http1, http2 and the machine side of http-core (everything outside the `server` package) name no kotlinx-coroutines:
        // :io brings the library to their classpath, so the promise is kept by their sources.
        List<Path> machines = new ArrayList<>();
        for (String module : List.of("http-core", "http1", "http2")) {
            for (Path file : mainSources(Path.of(root), module)) {
                if (!file.toString().replace('\\', '/').contains("/com/ditchoom/http/server/")) machines.add(file);
            }
        }
        if (machines.isEmpty()) {
            System.err.println("CoreDefaultsCheck: no http-core, http1 or http2 production source found under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        for (Path file : machines) {
            findings.addAll(checkHttpMachine(Path.of(root).relativize(file).toString().replace('\\', '/'), Files.readString(file)));
        }
        findings.addAll(httpServerContractFindings(Path.of(root)));
        findings.addAll(tlsEngineFindings(Path.of(root)));
        findings.forEach(System.out::println);
        if (all) {
            Map<String, Integer> perRule = new TreeMap<>();
            for (Finding f : findings) perRule.merge(f.rule(), 1, Integer::sum);
            perRule.forEach((rule, n) -> System.out.println("  rule " + rule + ": " + n));
        }
        System.out.println("CoreDefaultsCheck (" + (all ? "all" : "legacy") + " rules): " + files.size() + " files, "
            + loopFiles.size() + " io-loop files, " + tests.size() + " QUIC test files, " + sansIo.size() + " sans-io files, "
            + findings.size() + " violations");
        if (!findings.isEmpty()) System.exit(1);
    }

    // ─── Rules S, U and Z: the allow-list rules ───────────────────────────────────────────────────────────────────
    //
    // S: no test is skipped per platform (an early return guarded by a platform check; an `expect` value or function a test
    //    switches on). U: one implementation per job: a platform UDP or TCP call appears only in that job's engine. Z: the strict
    //    text rules (LINE_RULES) hold in every published module's production source. All three share scripts/rule-allowlist.txt,
    //    one line per file and rule: `file|rule|count|reason`. A file may hold at most `count` hits of the rule, and holding fewer
    //    fails too, so the list only shrinks. A line without a written reason fails.

    static final String ALLOWLIST = "scripts/rule-allowlist.txt";
    static boolean writeAllowlist = false;
    static boolean allowGrowth = false;

    /** What a rewrite would add or raise: an entry the list does not hold, or a count above the listed one. Empty when the list only shrinks. */
    static List<String> allowListGrowth(Map<String, Allowed> allowed, Map<String, Integer> counts) {
        List<String> growth = new ArrayList<>();
        for (var e : counts.entrySet()) {
            Allowed kept = allowed.get(e.getKey());
            if (kept == null) growth.add("new entry " + e.getKey() + " (" + e.getValue() + ")");
            else if (e.getValue() > kept.count()) growth.add(e.getKey() + " raised from " + kept.count() + " to " + e.getValue());
        }
        return growth;
    }

    record Allowed(String file, String rule, int count, String reason) {}

    static Map<String, Allowed> readAllowlist(Path root, List<Finding> problems) throws IOException {
        Map<String, Allowed> out = new LinkedHashMap<>();
        Path file = root.resolve(ALLOWLIST);
        if (!Files.isRegularFile(file)) return out;
        int n = 0;
        for (String line : Files.readAllLines(file)) {
            n++;
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\\|", 4);
            if (parts.length < 4 || parts[3].isBlank() || !parts[2].strip().matches("\\d+")) {
                problems.add(new Finding(ALLOWLIST, n, "allowlist", "an entry needs file|rule|count|reason, with a written reason: " + line));
                continue;
            }
            out.put(parts[0].strip() + "|" + parts[1].strip(), new Allowed(parts[0].strip(), parts[1].strip(), Integer.parseInt(parts[2].strip()), parts[3].strip()));
        }
        return out;
    }

    /** Why a seeded hit stands: the first reason whose piece the finding's text or file holds. */
    static String seedReason(String rule, String file, String text) {
        if (rule.equals("U")) {
            if (file.startsWith("network-monitor/")) return "a route probe opens a datagram socket to ask the OS which interface it would use; it carries no data";
            return "named by the coordinator's seed; moves into the engine or goes";
        }
        if (rule.equals("S")) {
            if (text.contains("isWindowsJvm")) return "Windows JVM refused-connect mapping is not done (a TODO in TestUtils): a real divergence to fix, then delete";
            if (text.contains("nonDrainingPeerIsReliable")) return "a browser cannot hold a peer that never drains; Node has its own tests (jsTest NodeWriteBackpressureTests)";
            if (text.contains("hostHasIpv6Loopback")) return "a host without an IPv6 loopback cannot run the IPv6 datagram contract; should become a typed skip (recordSkip)";
            if (text.contains("expect")) return "a test switch: a platform divergence the common test works around; make the divergence a contract or fix it";
            return "a bare early return per platform: make it a typed skip (recordSkip) or remove the divergence";
        }
        if (rule.equals("TC")) return "burn-down: convert to a clock of the test's own, or open the one door (RealClock) with its reason";
        if (rule.equals("DC")) return "burn-down: a default that hides the system's clock; the parent or the configuration passes it";
        if (rule.equals("B")) return "burn-down: a loop over buffer memory one byte a turn, listed when rule B was added; becomes a bulk call (moveWithin, write(source, offset, length), validateUtf8, indexOf, mismatch) or gets a `// per-byte: <reason>` line";
        if (rule.equals("Z:bare-exception")) return "burn-down: a bare precondition or a generic JDK/Kotlin exception; becomes a sealed outcome or a named exception type with typed fields";
        return "burn-down: predates the rule, not a measured performance exception";
    }

    /** Applies the allow-list to [hits] of the rules in [rules]; answers the findings that remain, and prints the counts. */
    static List<Finding> allowListed(Path root, Set<String> rules, List<Finding> hits, List<Finding> problems, Map<String, Allowed> allowed, int[] counted) throws IOException {
        Map<String, List<Finding>> byKey = new TreeMap<>();
        for (Finding f : hits) byKey.computeIfAbsent(f.file() + "|" + f.rule(), k -> new ArrayList<>()).add(f);
        List<Finding> out = new ArrayList<>(problems);
        for (var entry : byKey.entrySet()) {
            Allowed a = allowed.get(entry.getKey());
            int seen = entry.getValue().size();
            if (a == null) {
                for (Finding f : entry.getValue()) out.add(new Finding(f.file(), f.line(), f.rule(), f.text() + "  (new: fix it, or list the file in " + ALLOWLIST + " with a reason)"));
            } else if (seen > a.count()) {
                for (Finding f : entry.getValue().subList(a.count(), seen)) out.add(new Finding(f.file(), f.line(), f.rule(), f.text() + "  (over the allow-listed " + a.count() + " in this file)"));
                counted[0] += a.count();
            } else if (seen < a.count()) {
                out.add(new Finding(ALLOWLIST, 0, f(entry.getKey()), "stale: " + entry.getKey() + " has " + seen + " hits, the list says " + a.count() + "; lower it"));
                counted[0] += seen;
            } else {
                counted[0] += seen;
            }
        }
        for (var entry : allowed.entrySet()) {
            if (rules.contains(entry.getValue().rule()) && !byKey.containsKey(entry.getKey())) {
                out.add(new Finding(ALLOWLIST, 0, entry.getValue().rule(), "stale: " + entry.getKey() + " has no hit any more; delete the line"));
            }
        }
        return out;
    }

    private static String f(String key) {
        return key.substring(key.indexOf('|') + 1);
    }

    static final Set<String> ALLOWLISTED_RULES;
    static {
        Set<String> names = new java.util.TreeSet<>();
        names.add("S");
        names.add("U");
        names.add("N");
        names.add("RT");
        names.add("TC");
        names.add("DC");
        names.add("X");
        names.add("BW");
        names.add("KE");
        names.add("ML");
        names.add("Reflect");
        names.add("B");
        names.add("CE");
        names.add("RC");
        for (Rule rule : LINE_RULES) names.add("Z:" + rule.name());
        names.add("Z:bare-exception");
        names.add("Z:buffer-hides-memory");
        names.add("Z:interrupted-caller");
        names.add("Z:inherited-descriptor");
        names.add("Z:nw-context-per-call");
        names.add("Z:nw-data-unchecked");
        names.add("Z:beside-network");
        names.add("Z:unsaid-network");
        names.add("Z:sigpipe-socket");
        names.add("Z:ring-cancel");
        names.add("Z:undrained-thread");
        names.add("Z:memory-not-injected");
        ALLOWLISTED_RULES = names;
    }

    /**
     * Modules that are written to publish but whose build does not apply the publishing plugin yet (they are not in socket-bom/published-artifacts.txt):
     * every production rule scans them as it will once they publish. The commit that publishes a module takes it out of here.
     */
    static final Set<String> PENDING_PUBLICATION = Set.of("http-okhttp");

    /** The modules that publish: those whose build applies the maven publish plugin. */
    static List<String> publishedModules(Path root) throws IOException {
        List<String> modules = new ArrayList<>();
        modules.add("");
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                Path build = dir.resolve("build.gradle.kts");
                if (!Files.isRegularFile(build)) continue;
                String text = Files.readString(build);
                if (text.contains("maven.publish") || text.contains("mavenPublish") || PENDING_PUBLICATION.contains(dir.getFileName().toString())) modules.add(dir.getFileName().toString());
            }
        }
        return modules;
    }

    // ── U ──
    static final Pattern UDP_CALL = Pattern.compile(
        "\\b(recvmmsg|sendmmsg|recvmsg|sendmsg|sendmsg_x|recvmsg_x|recvfrom|sendto)\\s*\\(|\\bjava\\.nio\\.channels\\.DatagramChannel\\b"
            + "|\\bDatagramChannel\\s*\\.\\s*open\\b|\\bjava\\.net\\.(DatagramSocket|DatagramPacket|MulticastSocket)\\b|\\bnw_connection_(send|receive|receive_message)\\b|\\bnw_udp_(send|receive)\\b");
    static final Pattern TCP_CALL = Pattern.compile(
        "\\bjava\\.nio\\.channels\\.(SocketChannel|ServerSocketChannel|AsynchronousSocketChannel|AsynchronousServerSocketChannel)\\b"
            + "|\\bjava\\.net\\.(Socket|ServerSocket)\\b|\\bnw_listener_create\\b");
    static final Pattern NODE_NET = Pattern.compile("require\\(\\s*[\"'](dgram|net)[\"']\\s*\\)|@JsModule\\(\\s*[\"'](dgram|net)[\"']\\s*\\)");
    // R: a CommonJS `require('x')` in Kotlin/JS source. An ES module (Kotlin's default Node output) has no `require`, so it is a ReferenceError there;
    // Node's modules are read through `nodeModule(...)`, which also keeps a browser bundle from resolving them. A non-literal `require(name)` is
    // how the helpers themselves fall back, so only a literal module name is a finding.
    static final Pattern JS_REQUIRE = Pattern.compile("(?<![\\w.])require\\(\\s*[\"']");
    static final Pattern UDP_ENGINE = Pattern.compile("^(io|udp|udp-natives)/src/.*");
    static final Pattern TCP_ENGINE = Pattern.compile("^(tcp|tcp-natives|io-loop)/src/.*");

    // Reflect: no reflection and no sun.misc.Unsafe in production source. A version difference is a multi-release jar tier (Java) or a
    // Build.VERSION.SDK_INT branch with a direct call (Android); our own class is reached by a direct reference, never by name; a
    // platform question (Android's main looper) lives in that platform's source set. What is left is listed in scripts/rule-allowlist.txt
    // with its reason, and the list only shrinks. Reading a class loader's RESOURCE (getResource) is not reflection and is not flagged.
    static final Pattern REFLECTION = Pattern.compile(
        "\\bClass\\s*\\.\\s*forName\\b|\\.\\s*(getDeclaredMethod|getDeclaredField|getDeclaredConstructor|getMethod|getField|getConstructor|getDeclaredMethods|getMethods)\\s*\\("
            + "|\\bjava\\.lang\\.reflect\\b|\\bServiceLoader\\b|\\bsun\\.misc\\b|\\.\\s*(isAccessible|setAccessible)\\b|\\bsetAccessible\\s*\\("
            + "|\\bAtomic(Integer|Long|Reference)FieldUpdater\\b|\\bMethodHandles\\s*\\.\\s*(lookup|privateLookup\\w*)\\b|\\bkotlin\\.reflect\\.full\\b"
            + "|\\bProxy\\s*\\.\\s*newProxyInstance\\b|\\bSelector\\s*::\\s*class\\s*\\.\\s*java\\s*\\.\\s*methods\\b|\\.\\s*javaClass\\s*\\.\\s*(methods|declaredMethods|declaredFields)\\b"
            + "|\\bunsafe\\.invoke\\b");

    static List<Finding> ruleReflection(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            boolean comment = raw[i].strip().startsWith("//") || raw[i].strip().startsWith("*") || raw[i].strip().startsWith("/*");
            if (!comment && REFLECTION.matcher(code[i]).find()) {
                out.add(new Finding(path, i + 1, "Reflect", "reflection or sun.misc in production source: a multi-release tier, an SDK_INT branch with a direct call, or a direct reference to our own class: " + raw[i].strip()));
            }
        }
        return out;
    }

    // B: no loop over buffer memory that moves one byte a turn. A loop is `for (x in ..)`, `while (..)` or `repeat(n)`; it moves one byte
    // a turn when its head or body reads or writes a single octet of a buffer (`readByte()`, `writeByte(`, `peekByte(`, `byteAt(`,
    // `getUnchecked(`, `buf[i].toInt()`). The buffer library has the bulk call for most of these (`write(source, offset, length)`,
    // `moveWithin`, `indexOf`, `mismatch`, `regionEquals`, `hashRange`, `validateUtf8`, word reads), and a byte loop is five to
    // forty times slower on a pooled or native buffer. A loop that must go one byte at a time (a state machine: Huffman, a varint, a
    // few bytes) says why on its own line or the line above: `// per-byte: <reason>`. A loop bounded by a literal of 16 or less is a
    // few bytes by construction and is not a finding. What predates the rule is listed in scripts/rule-allowlist.txt and only shrinks.
    static final Pattern LOOP_HEAD = Pattern.compile("^\\s*(?:\\w+@\\s*)?(for\\s*\\(.*\\bin\\b|while\\s*\\(|repeat\\s*\\()");
    static final Pattern BYTE_ACCESS = Pattern.compile(
        "\\.(readByte|readUnsignedByte|readUByte|writeByte|writeUByte|peekByte|byteAt|getUnchecked|putByte)\\s*\\("
            + "|\\w\\s*\\[[^\\]\\[]+\\]\\s*\\.to(Int|UInt|Byte|Char)\\(\\)");
    static final Pattern SMALL_BOUND = Pattern.compile(
        "(?:\\buntil\\s+|\\.\\.\\s*|\\brepeat\\s*\\(\\s*|\\bdownTo\\s+)(\\d+)\\b");
    static final Pattern PER_BYTE_REASON = Pattern.compile("//\\s*per-byte:\\s*\\S");

    static List<Finding> ruleByteLoop(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (!LOOP_HEAD.matcher(code[i]).find()) continue;
            // The loop's text: its head line, and the braces' contents when the head opens a block; a braceless loop is its head line
            // and, when the head ends at the closing parenthesis, the one line after it.
            StringBuilder body = new StringBuilder(code[i]);
            if (code[i].contains("{")) {
                int depth = 0;
                for (int j = i; j < code.length && j < i + 80; j++) {
                    String line = code[j];
                    if (j > i) body.append('\n').append(line);
                    for (int k = 0; k < line.length(); k++) {
                        char c = line.charAt(k);
                        if (c == '{') depth++;
                        else if (c == '}') depth--;
                    }
                    if (depth <= 0) break;
                }
            } else if (code[i].stripTrailing().endsWith(")") && i + 1 < code.length) {
                body.append('\n').append(code[i + 1]);
            }
            if (!BYTE_ACCESS.matcher(body).find()) continue;
            // An outer loop is judged by the loop inside it that moves the bytes.
            String inner = body.substring(code[i].length());
            boolean nested = false;
            for (String line : inner.split("\n")) if (LOOP_HEAD.matcher(line).find()) nested = true;
            if (nested) continue;
            String head = code[i];
            Matcher bound = SMALL_BOUND.matcher(head);
            boolean small = false;
            while (bound.find()) if (Integer.parseInt(bound.group(1)) <= 16) small = true;
            if (small && !head.contains("remaining") && !head.contains("size") && !head.contains("length")) continue;
            if (PER_BYTE_REASON.matcher(raw[i]).find() || (i > 0 && PER_BYTE_REASON.matcher(raw[i - 1]).find())) continue;
            out.add(new Finding(path, i + 1, "B", raw[i].strip() + "  (one buffer byte a turn: use the buffer's bulk call, or say why on this line or the one above with `// per-byte: <reason>`)"));
        }
        return out;
    }

    static List<Finding> ruleOneImplementation(String path, String source) {
        List<Finding> out = new ArrayList<>();
        boolean udpHome = UDP_ENGINE.matcher(path).matches();
        boolean tcpHome = TCP_ENGINE.matcher(path).matches();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            String line = code[i];
            boolean comment = raw[i].strip().startsWith("//") || raw[i].strip().startsWith("*") || raw[i].strip().startsWith("/*");
            if (!comment && isProductionSet(setOf(path)) && JS_REQUIRE.matcher(raw[i]).find()) {
                out.add(new Finding(path, i + 1, "R", "a CommonJS require('...') in Kotlin/JS source (a ReferenceError in an ES module): read Node's module through nodeModule(\"...\"): " + raw[i].strip()));
            }
            if (!udpHome && UDP_CALL.matcher(line).find()) out.add(new Finding(path, i + 1, "U", "a platform UDP call outside the DatagramLink engines: " + raw[i].strip()));
            else if (!tcpHome && TCP_CALL.matcher(line).find()) out.add(new Finding(path, i + 1, "U", "a platform TCP socket call outside the tcp engines: " + raw[i].strip()));
            else if (!comment && !udpHome && !tcpHome && NODE_NET.matcher(raw[i]).find()) out.add(new Finding(path, i + 1, "U", "Node dgram/net outside the engines: " + raw[i].strip()));
        }
        return out;
    }

    // ── S ──
    static final Pattern PLATFORM_GUARD = Pattern.compile(
        "isWindowsJvm|isAndroidRuntime|nonDrainingPeerIsReliable|supportsIPv6|hostHasIpv6Loopback|isRunningInSimulator"
            + "|isKotlinNative|isAppleKNative|\\bisJs\\b|\\bisNode\\b|\\bisBrowser\\b|\\bisWasm\\b|\\bplatform\\w*\\s*(==|!=)|\\bPlatform\\."
            + "|os\\.name|\\btcpAvailable\\b|\\btcp\\(\\)|hostLacks|\\bsupports[A-Z]\\w*\\(\\)");
    static final Pattern GUARD_RETURN = Pattern.compile("\\bif\\s*\\((.*)\\)\\s*(\\{\\s*)?return(@\\w+)?\\b");
    static final Pattern GUARD_OPEN = Pattern.compile("\\bif\\s*\\((.*)\\)\\s*\\{\\s*$");
    static final Pattern TEST_EXPECT = Pattern.compile("^\\s*(internal\\s+|public\\s+)?expect\\s+(val|fun)\\s+\\w+");
    // Named, narrow exemption: a browser has no raw TCP, so the TCP tests return there; Node and every native target run them.
    static final Pattern BROWSER_HAS_NO_TCP = Pattern.compile("\\btcpAvailable\\b|\\btcp\\(\\)");

    static boolean inSkipScope(String path) {
        if (path.contains("/build/")) return false;
        return path.matches(".*/src/(commonTest|commonJvmTest|linkContractTest|quicheTest|coreTest)/.*\\.kt")
            || path.matches("(io-testkit|sans-io-testkit|testkit|testsuite|io-loop-testkit)/src/commonMain/.*\\.kt")
            || path.matches("test-shared/.*\\.kt");
    }

    static List<Finding> ruleSilentSkip(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            String line = code[i];
            if (TEST_EXPECT.matcher(line).find() && !path.matches("(io-testkit|sans-io-testkit|testkit|io-loop-testkit)/src/commonMain/.*")) {
                out.add(new Finding(path, i + 1, "S", "a test switch per platform (`expect`): " + raw[i].strip()));
                continue;
            }
            Matcher m = GUARD_RETURN.matcher(line);
            String cond = null;
            if (m.find()) cond = m.group(1);
            else {
                Matcher open = GUARD_OPEN.matcher(line);
                if (open.find() && i + 1 < code.length && code[i + 1].strip().matches("return(@\\w+)?\\b.*")) cond = open.group(1);
            }
            if (cond == null || !PLATFORM_GUARD.matcher(cond).find()) continue;
            if (BROWSER_HAS_NO_TCP.matcher(cond).find()) continue;
            StringBuilder around = new StringBuilder();
            for (int j = Math.max(0, i - 2); j <= Math.min(code.length - 1, i + 3); j++) around.append(code[j]).append('\n');
            if (around.indexOf("recordSkip(") >= 0 || around.indexOf("cannotRunHere") >= 0 || around.indexOf("skippedOnArt") >= 0) continue;
            out.add(new Finding(path, i + 1, "S", "an untyped skip per platform: " + raw[i].strip()));
        }
        return out;
    }

    // ── RT ──
    //
    // RT: a test runs on virtual time unless it is a real integration test (owner, 2026-12-22). A real-clock wait in test source
    //     is a `Thread.sleep(..)`, a latch or `TimeUnit` await with a number, a `runTestNoTimeSkipping`, or a `delay(..)` in a file
    //     that has no virtual-time test (`runTest`, `recordedTest`, a test dispatcher or scope, VirtualPair, HandClock, VirtualClock,
    //     VirtualTransport). Each file that waits is listed in scripts/rule-allowlist.txt with its reason (a real socket, the
    //     operating system, a foreign peer, a real crypto library or a measurement; or "burn-down: convert" for one that should
    //     move), and the list only shrinks, so a new wait, or a wait in a new file, fails the build.
    //
    //     What it cannot see: it is a text rule. A `delay` in a file that also holds a `runTest` is not counted (the file is
    //     judged virtual), and a wait hidden in a helper of another file is the helper's file's.

    static final Pattern RT_SLEEP = Pattern.compile(
        "\\bThread\\s*\\.\\s*sleep\\s*\\(|\\bTimeUnit\\s*\\.\\s*\\w+\\s*\\.\\s*sleep\\s*\\(|\\.\\s*await\\(\\s*[\\w.]+\\s*,\\s*(java\\.util\\.concurrent\\.)?TimeUnit\\b");
    static final Pattern RT_NO_SKIP = Pattern.compile("\\brunTestNoTimeSkipping\\b");
    static final Pattern RT_DELAY = Pattern.compile("(?<![\\w.])delay\\s*\\(");
    static final Pattern RT_VIRTUAL = Pattern.compile(
        "\\brunTest\\b|\\brecordedTest\\b|\\bTestScope\\b|\\b(?:Standard|Unconfined)?TestDispatcher\\b|\\bVirtualPair\\b|\\bVirtualClock\\b|\\bVirtualTransport\\b|\\bHandClock\\b");

    /** A fault schedule's step that delays what it carries, on the clock of whoever runs the schedule: no wait of the test's. */
    static final Pattern RT_SCHEDULE = Pattern.compile("(?:\\bFaultSchedule|\\bimpair\\s*\\([^(){}]*\\))\\s*$");

    /** Whether the code at [at] sits in a block that a fault schedule is written in. */
    static boolean inFaultSchedule(String code, int at) {
        int depth = 0;
        for (int i = at - 1; i >= 0; i--) {
            char c = code.charAt(i);
            if (c == '}') depth++;
            else if (c == '{' && depth-- == 0) {
                if (RT_SCHEDULE.matcher(code.substring(Math.max(0, i - 200), i)).find()) return true;
                depth = 0;
            }
        }
        return false;
    }

    static boolean inRealTimeScope(String path) {
        if (path.contains("/build/") || path.startsWith("benchmarks/")) return false;
        return path.endsWith(".kt") && kindOfSet(setOf(path)) == Kind.TEST;
    }

    static List<Finding> ruleRealTimeWait(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String code = strip(source);
        String[] lines = code.split("\n", -1);
        boolean virtual = RT_VIRTUAL.matcher(code).find();
        int start = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int at = start;
            start += line.length() + 1;
            String why = null;
            if (RT_SLEEP.matcher(line).find()) why = "a real sleep or timed await";
            else if (RT_NO_SKIP.matcher(line).find()) why = "runTestNoTimeSkipping waits on the real clock";
            else if (!virtual && RT_DELAY.matcher(line).results().anyMatch(d -> !inFaultSchedule(code, at + d.start()))) why = "a delay in a file with no virtual-time test";
            if (why != null) out.add(new Finding(path, i + 1, "RT", why + ": " + raw[i].strip()));
        }
        return out;
    }

    // ── TC, DC ──
    //
    // TC: a test gets the system's clock through one door, `RealClock(RealTime.<why>)`, or not at all. RT sees a test that WAITS on the
    //     real clock; it cannot see one that never waits while the library under it reads that clock and takes another way on a slow
    //     machine (a caller held inside a connection left it after 2 ms, so a slow host made two suites red). So a rig takes its clock
    //     as a parameter without a default, which the compiler checks, and a test source that names the system's clock itself
    //     (`Clocks.System`, `MonotonicClock`, `TimeSource.Monotonic`, `System.nanoTime`, a loop's own clock ..) is a finding.
    //     A door is a finding too: every file on the real clock is on scripts/rule-allowlist.txt with its reason, and the list only
    //     shrinks.
    // DC: a production declaration does not default to the system's clock (`clock: Clock = MonotonicClock`): whoever forgets to pass
    //     its own gets the real one in silence. `TransportConfig` and the entry an application calls are where the default belongs.
    //
    //     What they cannot see: a clock that comes inside another value, above all `TransportConfig.Default`, whose clocks are the
    //     system's; a default that calls a function which reads the clock; and a test that hands a virtual clock to one half of a rig
    //     whose other half has none to take.

    static final String SYSTEM_CLOCKS =
        "\\bClocks\\.System\\b|\\bMonotonicClock\\b|\\bLoopClock\\.System\\b|\\bTimeSource\\.Monotonic\\b|\\bClock\\.System\\b|\\bKitClock\\b"
            + "|\\bSystem\\s*(?:\\.|::)\\s*(?:nanoTime|currentTimeMillis)\\b|\\bSystemClock\\s*(?:\\.|::)\\s*(?:elapsedRealtime|uptimeMillis)\\w*"
            + "|\\bclock_gettime\\w*|\\bmach_absolute_time\\b|\\bsystemUptime\\b|\\bmeasure(?:Time|TimedValue|NanoTime|TimeMillis)\\b|\\bDate\\.now\\b|\\bperformance\\.now\\b";
    static final Pattern TC_CLOCK = Pattern.compile(SYSTEM_CLOCKS + "|\\bLoops\\.Shared\\b|\\bRealClock\\s*\\(");
    static final Pattern DC_DEFAULT = Pattern.compile("\\b\\w+\\s*:\\s*[A-Z][^=(){}]*=(?!=).*?(?:" + SYSTEM_CLOCKS + ")");
    /** The door itself, and the one file that names the system's clocks for production (rule T). */
    static final String REAL_CLOCK_DOOR = "/core/testing/RealClock.kt";
    static final String SYSTEM_CLOCKS_FILE = "io/src/commonMain/kotlin/com/ditchoom/io/SystemClocks.kt";

    static List<Finding> ruleTestClock(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (path.endsWith(REAL_CLOCK_DOOR)) return out;
        String[] raw = source.split("\n", -1);
        String[] lines = strip(source).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("import ") || !TC_CLOCK.matcher(lines[i]).find()) continue;
            out.add(new Finding(path, i + 1, "TC", "a test on the system's clock: " + raw[i].strip()));
        }
        return out;
    }

    static List<Finding> ruleDefaultClock(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (path.equals(SYSTEM_CLOCKS_FILE)) return out;
        String[] raw = source.split("\n", -1);
        String[] lines = strip(source).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (DC_DEFAULT.matcher(lines[i]).find()) out.add(new Finding(path, i + 1, "DC", "a clock nobody has to pass: " + raw[i].strip()));
        }
        return out;
    }

    // ── N ──
    //
    // N: an uncancellable block is bounded. A `withContext(NonCancellable ...)` (or `launch`/`async` in it) is a place where a
    //    cancel cannot reach, so a wait in it that nothing completes is a hang no test timeout in the same coroutine can end (the
    //    HTTP/3 server's goodbye awaited a control stream's deferred there for 93 minutes). Every such block in production source
    //    must sit in a function that carries a bound helper (BOUND_HELPERS: the shutdown limit, a block's end bounded by the
    //    close linger, a timeout or a sleep on the config's clock), or be listed in the allow-list with the reason it completes by construction.
    //
    //    What it cannot see: it is a text rule. It checks the enclosing function, not that the helper wraps the wait; a wait
    //    inside a callee (the block calls `stopAccepting()`, which awaits) is invisible, so a function whose block calls into
    //    code that waits is judged by the function's own bound, not the callee's; a suspending `finally` outside a NonCancellable
    //    block is not flagged (a cancel ends that at its first suspension); and a NonCancellable written as a stored
    //    context value is not matched. Review the callee when you add an allow-list line.

    static final Pattern NON_CANCELLABLE_BLOCK = Pattern.compile("\\b(?:withContext|launch|async)\\s*\\([^{}]*\\bNonCancellable\\b[^{}]*\\)\\s*\\{");
    static final Pattern BOUND_HELPERS = Pattern.compile("\\bwithTimeoutOrNull\\s*\\(|\\bsleepUntil\\s*\\(|\\bShutdown\\.Graceful\\b|\\.within\\b|\\bgracefullyWithin\\s*\\(|\\bcloseAtBlockEnd\\s*\\(");
    static final Pattern FUN_DECL = Pattern.compile("\\bfun\\b");

    // ─── Rule BW: a thread that waits for a coroutine in production ────────────────────────────────────────────────────────────
    //
    // `runBlocking` holds the thread it is called on until the coroutine is over. A completion resumes a caller without a thread of its own
    // (`Dispatchers.Unconfined`) on an event loop's thread, so a wait there for something the loop does never ends: closing the last socket that
    // way stopped the io_uring loop and every connection with it. A wait that stays is allow-listed with why it cannot run on such a thread.
    static final Pattern BLOCKING_WAIT = Pattern.compile("(?<![.\\w])(?:kotlinx\\.coroutines\\.)?runBlocking\\s*(?:<[^>]*>\\s*)?[({]");

    static List<Finding> ruleBlockingWait(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            Matcher m = BLOCKING_WAIT.matcher(code[i]);
            while (m.find()) out.add(new Finding(path, i + 1, "BW", raw[i].strip()));
        }
        return out;
    }

    // ─── Rule KE: a failure's kind compared with a value ──────────────────────────────────────────────────────────────────────
    //
    // `kind == FailureKind.noConnection` is false for a finer case that a later version puts under NoConnection, and nothing says so. A kind is
    // asked with `is FailureKind.NoConnection`. The one that must tell the plain case from a finer one (what a recording keeps) is allow-listed.
    // Read over the whole source, not line by line: a condition may be wrapped, and the arrow of a `when` with several values stands on a line of its own.
    static final String KIND_VALUE = "\\bFailureKind\\.[a-z]\\w*(?:\\((?:[^()]|\\([^()]*\\))*\\))?";
    static final Pattern KIND_COMPARED = Pattern.compile("(?:(?:[!=]==?|\\bequals\\s*\\(|\\bin\\s+\\w+\\()\\s*" + KIND_VALUE + ")|(?:" + KIND_VALUE + "(?:\\s*[!=]==?|[ \\t]+!?in\\b|\\s*,?\\s*->))");

    static List<Finding> ruleKindCompared(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher compared = KIND_COMPARED.matcher(code);
        while (compared.find()) {
            // The line of the value: what a reader looks for, also where the comparison began on the line before.
            int value = code.indexOf("FailureKind.", compared.start());
            int line = (int) code.substring(0, value).chars().filter(c -> c == '\n').count();
            out.add(new Finding(path, line + 1, "KE", raw[line].strip()));
        }
        return out;
    }

    // ─── Rule ML: an answer that Android delivers through the app's main thread ────────────────────────────────────────────────
    //
    // An app's main thread may be waiting for the very call the answer is for (`runBlocking` at start-up), and then it never comes.
    // `android.net.DnsResolver` takes an executor and still waits on the main looper's queue (API 29 to 37), so every connect to a name
    // hung there. A ConnectivityManager callback registered without a Handler is delivered on the system's ConnectivityThread (API 28 to
    // 37) and is no finding; nor is asking which thread the main one is.
    //
    // It is a list of the names Android delivers by, not a proof: a finding is one of MAIN_DELIVERY (through an import alias too), a
    // ConnectivityManager callback registered with a Handler, or a bindService without an executor. An interface of another library that
    // answers on the main thread, or a Handler handed to any other call, is not seen; a Handler on the main looper is seen where it is made.
    static final String MAIN_NAMES = "DnsResolver|MainScope|PhoneStateListener|AsyncTask";
    static final Pattern MAIN_DELIVERY = Pattern.compile("\\b(?:" + MAIN_NAMES + "|runOnUiThread)\\b|\\bDispatchers\\s*\\.\\s*Main\\b"
        + "|\\b(?:getMainLooper\\s*\\(\\s*\\)|mainLooper\\b)(?!\\s*\\??\\s*\\.\\s*thread\\b)|\\b(?:mainExecutor|getMainExecutor)\\b"
        + "|\\bregisterReceiver\\s*\\((?!\\s*null\\b)|\\bHandler\\s*\\(\\s*\\)");
    static final Pattern DISPATCHERS_ALIAS = Pattern.compile("(?m)^\\s*import\\s+kotlinx\\.coroutines\\.Dispatchers\\s+as\\s+(\\w+)");
    static final Pattern HANDLER_CALL =
        Pattern.compile("(?<!\\bfun )\\b(registerDefaultNetworkCallback|registerNetworkCallback|registerBestMatchingNetworkCallback|requestNetwork|bindService)\\s*\\(");

    /** Whether the arguments of [call] have its answer delivered by a Handler, or by none and so through the main thread. */
    static boolean deliversByHandler(String call, String arguments) {
        List<String> given = topLevelArguments(arguments);
        return switch (call) {
            case "bindService" -> given.stream().noneMatch(a -> a.toLowerCase(java.util.Locale.ROOT).contains("executor"));
            case "registerDefaultNetworkCallback" -> given.size() > 1;
            case "registerNetworkCallback" -> given.size() > 2;
            case "registerBestMatchingNetworkCallback" -> true;
            // The third argument is the handler or a number of milliseconds, the fourth form has both.
            default -> given.size() > 3 || (given.size() == 3 && given.get(2).toLowerCase(java.util.Locale.ROOT).contains("handler"));
        };
    }

    static List<String> topLevelArguments(String arguments) {
        List<String> out = new ArrayList<>();
        int depth = 0, from = 0;
        for (int i = 0; i <= arguments.length(); i++) {
            char c = i == arguments.length() ? ',' : arguments.charAt(i);
            if (c == '(' || c == '[' || c == '{') depth++;
            if (c == ')' || c == ']' || c == '}') depth--;
            if (c == ',' && depth == 0) {
                String one = arguments.substring(from, i).strip();
                if (!one.isEmpty()) out.add(one);
                from = i + 1;
            }
        }
        return out;
    }

    static List<Finding> ruleMainDelivery(String path, String source) {
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        java.util.TreeSet<Integer> found = new java.util.TreeSet<>();
        Matcher m = MAIN_DELIVERY.matcher(code);
        while (m.find()) found.add(m.start());
        Matcher alias = DISPATCHERS_ALIAS.matcher(code);
        while (alias.find()) {
            Matcher used = Pattern.compile("\\b" + alias.group(1) + "\\s*\\.\\s*Main\\b").matcher(code);
            while (used.find()) found.add(used.start());
        }
        Matcher call = HANDLER_CALL.matcher(code);
        while (call.find()) {
            int close = matchingParen(code, call.end() - 1);
            if (close > 0 && deliversByHandler(call.group(1), code.substring(call.end(), close))) found.add(call.start());
        }
        List<Finding> out = new ArrayList<>();
        for (int at : found) {
            int line = (int) code.substring(0, at).chars().filter(ch -> ch == '\n').count();
            out.add(new Finding(path, line + 1, "ML", "answers through the app's main thread, which may be the one that waits: " + raw[line].strip()));
        }
        return out;
    }

    // ─── Rule Z:undrained-thread: a thread of our own on Apple whose autorelease pool nobody ends ─────────────────────────────────
    //
    // Every Kotlin lambda and object a call hands to Objective-C leaves a holder in the calling thread's autorelease pool. A system thread's
    // pool ends with the thread, and a loop's thread has no end: it ends a pool of its own with each turn (`withinTurn`). A
    // production source that Apple compiles and that starts a thread says beside it what ends the pool: `// drained: <how>`, on its line or in
    // the comment right above.
    static final Pattern OWN_THREAD = Pattern.compile("\\bWorker\\s*\\.\\s*start\\s*\\(|\\bpthread_create\\s*\\(|\\bNSThread\\b");
    static final Pattern DRAINED_REASON = Pattern.compile("//\\s*drained:\\s*\\S");
    static final Pattern NOT_ON_APPLE = Pattern.compile("/src/(?:linux|android|jvm|commonJvm|js|wasm|mingw)\\w*/");

    static List<Finding> ruleUndrainedThread(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (NOT_ON_APPLE.matcher(path).find()) return out;
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (!OWN_THREAD.matcher(code[i]).find() || raw[i].startsWith("import ")) continue;
            boolean said = DRAINED_REASON.matcher(raw[i]).find();
            for (int above = i - 1; above >= 0 && !said && raw[above].strip().startsWith("//"); above--) said = DRAINED_REASON.matcher(raw[above]).find();
            if (!said) out.add(new Finding(path, i + 1, "Z:undrained-thread", raw[i].strip() + "  (what ends this thread's autorelease pool each turn? `// drained: <how>`)"));
        }
        return out;
    }

    // ─── Rule CE: a failure turned into an end that does not have it ─────────────────────────────────────────────────────────────
    //
    // `if (why is End) why else <some End>` tells whoever reads the end something the code did not know: a file's failed read was told as an idle
    // timeout, and another as a peer that finished. `Failure.asEnd()` (sans-io) is the one place that makes an end of a failure; it keeps it as the
    // end's cause.
    //
    // A text rule, so a guess, but over a whole function and not a line: a function that TESTS a value against End (`is End`, `!is End`, `as? End`,
    // in a `when` or an `if`, in parentheses or not, whatever sits between) and also MAKES an end by hand (`End.Lost(..)`, `End.PeerFinished`) is a
    // finding, since the end it makes tells the reader something the code did not know. These four shapes, which an earlier line rule missed, are
    // all that:
    //   1. the negated test:        `if (why !is End) End.Lost(LossKind.Other) else why`
    //   2. the cast in parentheses: `(why as? End) ?: End.PeerFinished`
    //   3. a `when` with a branch between `is End ->` and `else ->`
    //   4. the test and the new end in two statements: `if (why is End) return why` and, further down, `return End.PeerFinished`
    // The two right forms make no end by hand and are never hit: `if (why is End) why else why.asEnd()` and a `when` whose `else` is `why.asEnd()`.
    // `Failure.asEnd(kind)` (sans-io) is the one place that makes an end of a failure; it keeps the failure as the end's cause. A function that has
    // a reason to make an end by hand next to such a test says so in scripts/rule-allowlist.txt.
    static final Pattern CAUSE_DROPPED =
        Pattern.compile("\\bis\\s+End\\s*\\)\\s*(?:return\\s+)?[\\w.]+\\s+else\\s+(?![\\w.]*\\basEnd\\b)[A-Za-z]|\\bas\\?\\s*End\\s*\\?:");
    static final Pattern END_TESTED = Pattern.compile("(?:\\bis|!is|\\bas\\?)\\s+End\\b(?!\\.)");
    // An end made as a value: not tested (`is End.Lost`), not compared (`== End.PeerFinished`) and not the condition of a `when` branch (`End.PeerFinished ->`).
    static final Pattern END_MADE = Pattern.compile("(?<![\\w.])(?<!\\bis\\s)(?<![!=]=\\s)(?<![!=]==\\s)End\\.(?:Lost\\s*\\(|PeerFinished\\b(?!\\s*(?:->|,\\s*End\\.)))");
    static final Pattern FUNCTION_HEAD = Pattern.compile("^\\s*(?:[a-z]+\\s+)*fun\\b");

    static List<Finding> ruleCauseDropped(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        String[] lines = code.split("\n", -1);
        Matcher m = CAUSE_DROPPED.matcher(code);
        Set<Integer> hit = new TreeSet<>();
        while (m.find()) hit.add((int) code.substring(0, m.start()).chars().filter(c -> c == '\n').count());
        // Per function: from one `fun` line up to the next. A function that tests against End and makes one by hand is hit at the made end.
        int start = 0;
        for (int i = 0; i <= lines.length; i++) {
            if (i < lines.length && (i == start || !FUNCTION_HEAD.matcher(lines[i]).find())) continue;
            boolean tested = false;
            List<Integer> made = new ArrayList<>();
            for (int j = start; j < i; j++) {
                if (END_TESTED.matcher(lines[j]).find()) tested = true;
                if (END_MADE.matcher(lines[j]).find()) made.add(j);
            }
            if (tested) hit.addAll(made);
            start = i;
        }
        for (int line : hit) out.add(new Finding(path, line + 1, "CE", raw[line].strip()));
        return out;
    }

    // ─── Rule X: a value-class answer of a suspend call, folded with a non-local return, held across a try or a loop ──────────
    //
    // Kotlin (2.4.21 and 2.5.0 alike) mis-compiles `val x = suspendCall().fold({ it }, { return ... })` (also `.orReturn { return .. }`)
    // when the call really switches threads and the function goes on to a try/finally or a loop: the resumed answer is read back as
    // an Outcome inside an Outcome (a ClassCastException when the function is inlined into another module), and on Kotlin/Native a
    // cancel landing in the same shape crashed in `finally`. The suspending step answers `Any` instead (the value or the Failure, from a
    // non-inline suspend function), and the caller does `if (x is Failure) return Outcome.failed(x)`. The text rule cannot see whether
    // the call suspends, so a hit that is not suspending is allow-listed with that written as the reason.
    static final Pattern FOLD_RETURN = Pattern.compile(
        "\\bval\\s+\\w+\\s*=[^\\n]*?(?:\\borReturn\\s*\\{[^}]*\\breturn\\b|\\.fold\\(\\s*\\{\\s*it\\s*\\}\\s*,\\s*\\{[^}]*\\breturn\\b)");
    static final Pattern HELD_ACROSS = Pattern.compile("\\b(?:try|while|for)\\b");

    static List<Finding> ruleFoldReturn(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            String statement = code[i] + (i + 1 < code.length && code[i + 1].strip().startsWith(".") ? " " + code[i + 1].strip() : "");
            if (!FOLD_RETURN.matcher(statement).find()) continue;
            StringBuilder rest = new StringBuilder();
            int from = i;
            while (from > 0 && !FUN_DECL.matcher(code[from]).find()) from--;
            for (int j = from; j < code.length && (j <= i || !FUN_DECL.matcher(code[j]).find()); j++) rest.append(j == i ? "" : code[j]).append('\n');
            if (HELD_ACROSS.matcher(rest).find()) out.add(new Finding(path, i + 1, "X", raw[i].strip()));
        }
        return out;
    }

    static List<Finding> ruleNonCancellable(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = NON_CANCELLABLE_BLOCK.matcher(code);
        while (m.find()) {
            int open = m.end() - 1;
            int depth = 0;
            int close = code.length() - 1;
            for (int i = open; i < code.length(); i++) {
                char c = code.charAt(i);
                if (c == '{') depth++;
                else if (c == '}' && --depth == 0) {
                    close = i;
                    break;
                }
            }
            int fn = 0;
            Matcher f = FUN_DECL.matcher(code);
            while (f.find() && f.start() < m.start()) fn = f.start();
            if (BOUND_HELPERS.matcher(code.substring(fn, close + 1)).find()) continue;
            int line = (int) code.substring(0, m.start()).chars().filter(ch -> ch == '\n').count();
            out.add(new Finding(path, line + 1, "N", raw[line].strip()));
        }
        return out;
    }

    // ── Z ──
    static boolean zCovered(String path) {
        return path.startsWith("sans-io/") || path.startsWith("sans-io-testkit/") || path.startsWith("io-loop/")
            || (path.startsWith("quic-quiche/src/") && path.contains("/kotlin/com/ditchoom/quic/quiche/core/"));
    }

    /**
     * Rule Z is the general strictness: no locks, nullables, stored Booleans, message-only exceptions or throwing timeouts. The
     * throw-outside-edge and suspend-outside-edge rules are the QUIC core's architecture (the core has an edge); a public suspend
     * or throwing API elsewhere is correct, so they stay on the core only. The other two are checked by their own rules.
     */
    /**
     * Rule Z's bare-exception check: an exception with no type of its own is as untyped as a message, so deleting the message passes
     * nothing. A `require(..)` or `check(..)` with no lambda (`requireNotNull`, `checkNotNull`, `error(..)` and the lambda forms are the
     * message-exception rule's), and a `throw` of a JDK or Kotlin generic type, with or without arguments. A throw of a named project
     * type (a class declared in the repository) passes: failures are sealed outcomes, or named exception types with typed fields.
     */
    static final Pattern BARE_EXCEPTION = Pattern.compile(
        "(?<![.\\w])(require|check)\\s*\\("
            + "|\\bthrow\\s+(kotlin\\.|java\\.lang\\.|java\\.util\\.)?(IllegalStateException|IllegalArgumentException|RuntimeException|Exception"
            + "|UnsupportedOperationException|NoSuchElementException|IndexOutOfBoundsException)\\b");
    static final Pattern BARE_FUN_DECL = Pattern.compile("\\bfun\\s+(<[^>]*>\\s*)?(\\w+\\.)?(require|check)\\b");

    static final Set<String> Z_SKIPPED = Set.of("own-buffer-factory", "thread-in-initializer", "throw-outside-edge", "suspend-outside-edge");

    /** Named exemptions the platform forces: an `equals(other: Any?)` override, and a Kotlin/JS `external` declaration (what JS hands back is nullable). */
    static List<Finding> ruleStrict(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        boolean jsFile = path.contains("/jsMain/") || path.contains("/wasmJsMain/");
        for (int i = 0; i < code.length; i++) {
            String line = code[i];
            for (Rule rule : LINE_RULES) {
                if (Z_SKIPPED.contains(rule.name())) continue;
                String seen = line;
                if (rule.name().equals("nullable")) {
                    seen = line.replace("<Any?>", "<Any>").replace("fun equals(other: Any?)", "fun equals(other: Any)");
                    if (jsFile && (line.contains("external ") || line.contains("dynamic"))) continue;
                }
                if (rule.exemptPieces().stream().anyMatch(p -> path.contains("/" + p + "/"))) continue;
                // :http-ksp and :api-ksp are KSP processors: its whole output is compiler diagnostics for a person (`error("...", node)` is KSP's report, not an
                // exception), and the KSP symbol API hands back nullable types. Neither rule fits there; its stored Booleans and locks still count.
                if ((path.startsWith("http-ksp/") || path.startsWith("api-ksp/")) && (rule.name().equals("message-exception") || rule.name().equals("nullable"))) continue;
                if (rule.pattern().matcher(seen).find()) out.add(new Finding(path, i + 1, "Z:" + rule.name(), raw[i].strip()));
            }
            // One line, one hit: a line the message-exception rule already took (`require(..) { msg }`, `error(..)`) is not counted twice.
            boolean taken = LINE_RULES.stream().anyMatch(r -> r.name().equals("message-exception") && r.pattern().matcher(line).find());
            if (!taken && BARE_EXCEPTION.matcher(line).find() && !BARE_FUN_DECL.matcher(line).find()) {
                out.add(new Finding(path, i + 1, "Z:bare-exception", raw[i].strip()));
            }
        }
        out.addAll(ruleStringExceptionCtor(path, source));
        return out;
    }

    // ── Z:memory-not-injected ──
    /**
     * Memory a connection, a server or a recording uses comes from the buffer factory its config injected, so that its owner sees it, bounds
     * it and gets it back. A production source that calls `BufferFactory.deterministic()` takes native memory nobody handed it: 8 MiB for
     * traces belonged to the process that way. Scratch freed in the same call, where no factory reaches, is on the allow-list with that reason.
     */
    static final Pattern OWN_NATIVE_MEMORY = Pattern.compile("\\bBufferFactory\\s*\\.\\s*(?:Companion\\s*\\.\\s*)?deterministic\\s*\\(");

    static List<Finding> ruleMemoryNotInjected(String path, String source) {
        List<Finding> out = new ArrayList<>();
        // The published suites are tests that ship in a main source set: the test is the caller, and the memory it sends is its own.
        if (path.startsWith("testsuite/")) return out;
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = OWN_NATIVE_MEMORY.matcher(code);
        while (m.find()) {
            int line = (int) code.substring(0, m.start()).chars().filter(ch -> ch == '\n').count();
            out.add(new Finding(path, line + 1, "Z:memory-not-injected", raw[line].strip()));
        }
        return out;
    }

    // ── Z:buffer-hides-memory ──
    /**
     * A class of ours that is a buffer names the memory it reads or writes: it is a BufferWrapper or a ViewWrapper (buffer's `unwrapFully`
     * follows both), or offers the memory itself. Code that hands bytes to the platform (zlib, a cipher, a socket) refuses or copies one
     * that does not, far from where it was made: a WebSocket's compressed messages were lost on Apple that way (954fd9718). A writer or a
     * meter that must see every access is on the allow-list with that reason.
     */
    static final Pattern BUFFER_SUPER = Pattern.compile("(?:^|[:,])\\s*(?:com\\.ditchoom\\.buffer\\.)?(?:Read|Write|ReadWrite|Platform)Buffer\\b(?!\\s*[=.])");
    static final Pattern NAMES_MEMORY = Pattern.compile("\\b(?:BufferWrapper|ViewWrapper|CheckedView|NativeMemoryAccess|ManagedMemoryAccess)\\b");
    static final Pattern TYPE_HEAD = Pattern.compile("(?<![\\w.])(?:class\\s+\\w+\\s*(?:<[^>]*>)?|object(?:\\s+\\w+)?(?=\\s*:))");

    static List<Finding> ruleBufferHidesMemory(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = TYPE_HEAD.matcher(code);
        while (m.find()) {
            String supers = supertypes(code, m.end());
            if (!BUFFER_SUPER.matcher(supers).find() || NAMES_MEMORY.matcher(supers).find()) continue;
            int line = (int) code.substring(0, m.start()).chars().filter(ch -> ch == '\n').count();
            out.add(new Finding(path, line + 1, "Z:buffer-hides-memory", raw[line].strip()));
        }
        return out;
    }

    // ── Z:interrupted-caller ──
    /**
     * A read, write, send, receive or accept on a selectable NIO channel runs on the caller's thread, and on Android the channel closes
     * itself when that thread has an interrupt pending. The call therefore stands in `interruptPutAside { }` (:io-loop), on its line or
     * opened on the line before. Files that name no such channel type are not looked at.
     */
    static final Pattern SELECTABLE = Pattern.compile("^import java\\.nio\\.channels\\.(ServerSocket|Socket|Datagram)Channel\\b", Pattern.MULTILINE);
    static final Pattern CHANNEL_CALL = Pattern.compile("\\b(channel|server|nio)\\.(read|write|send|receive|accept)\\s*\\(");

    static List<Finding> ruleInterruptedCaller(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!SELECTABLE.matcher(source).find()) return out;
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (!CHANNEL_CALL.matcher(code[i]).find() || code[i].contains("interruptPutAside {")) continue;
            if (i > 0 && code[i - 1].stripTrailing().endsWith("interruptPutAside {")) continue;
            out.add(new Finding(path, i + 1, "Z:interrupted-caller", raw[i].strip()));
        }
        return out;
    }

    // ── Z:inherited-descriptor ──
    /**
     * A descriptor made without close-on-exec goes to every program the process starts, which keeps a listener's port bound and a
     * connection open after they were closed here. The rule is turned round: in native source (Kotlin that imports a platform or cinterop
     * package, and our C) every call that opens a descriptor is refused BY NAME, however it is written (a bare call, an alias, a qualified
     * name, a wildcard import, a function reference, a `#define`), and so is `F_DUPFD`. The few files that wrap the calls with the flag
     * are listed in scripts/rule-allowlist.txt with a reason, so a new opening call fails the build until somebody reads it.
     * A function of ours that happens to be called `open` is none, but only where that function is what the name means: inside the braces it
     * is declared in, and for a top-level one wherever no import names the platform's. A value of that name hides nothing: `val socket` is
     * not what `socket(...)` calls.
     */
    static final List<String> OPENING_CALLS = List.of("accept", "accept4", "open", "openat", "openat2", "creat", "fopen", "freopen", "dup", "dup2", "dup3",
        "socket", "socketpair", "pipe", "pipe2", "eventfd", "epoll_create", "epoll_create1", "inotify_init", "inotify_init1", "timerfd_create", "signalfd",
        "memfd_create", "shm_open", "kqueue", "mkstemp", "mkostemp", "io_uring_prep_accept", "io_uring_prep_accept_direct", "io_uring_prep_multishot_accept",
        "io_uring_prep_multishot_accept_direct", "io_uring_prep_socket", "io_uring_prep_socket_direct", "io_uring_prep_openat", "io_uring_prep_openat_direct",
        "io_uring_prep_openat2", "io_uring_prep_openat2_direct");
    static final String OPENING_ALTERNATIVES = String.join("|", OPENING_CALLS);
    static final Pattern F_DUPFD = Pattern.compile("(?<![\\w.])F_DUPFD(?!\\w)");
    static final Pattern WILDCARD_IMPORT = Pattern.compile("^\\s*import\\s+([\\w.]+)\\.\\*\\s*$", Pattern.MULTILINE);
    static final Pattern NAMED_IMPORT = Pattern.compile("^\\s*import\\s+([\\w.]+)\\.(\\w+)(?:\\s+as\\s+(\\w+))?\\s*$", Pattern.MULTILINE);

    /** The packages the platform and our cinterop definitions put their C functions in; the definitions' `package =` lines are added by [loadCinteropPackages]. */
    static final Set<String> NATIVE_PACKAGES = new java.util.TreeSet<>(List.of("platform.posix", "platform.linux", "platform.darwin", "platform.windows", "platform.android"));

    static void loadCinteropPackages(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path def : walk.filter(p -> p.toString().endsWith(".def") && !p.toString().contains("/build/") && !p.toString().contains("/.git/")).toList()) {
                for (String line : Files.readAllLines(def)) {
                    Matcher m = Pattern.compile("^\\s*package\\s*=\\s*([\\w.]+)\\s*$").matcher(line);
                    if (m.matches()) NATIVE_PACKAGES.add(m.group(1));
                }
            }
        }
    }

    static boolean nativePackage(String name) {
        return NATIVE_PACKAGES.contains(name) || name.startsWith("platform.");
    }

    static final Pattern OWN_FUNCTION = Pattern.compile("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.<>?]+\\.)?(" + OPENING_ALTERNATIVES + ")\\s*\\(");

    /** A function of the file's own with an opening call's [name], and the braces it is declared in: from [from] until [until]; a top-level one has the whole file. */
    record OwnFunction(String name, int from, int until, boolean topLevel) {
        boolean isMeantAt(int offset, Set<String> imported) {
            return from <= offset && offset < until && !(topLevel && imported.contains(name));
        }
    }

    static List<OwnFunction> ownFunctions(String code) {
        List<OwnFunction> out = new ArrayList<>();
        Matcher declared = OWN_FUNCTION.matcher(code);
        while (declared.find()) {
            int from = braceAround(code, declared.start());
            out.add(new OwnFunction(declared.group(1), Math.max(from, 0), from < 0 ? code.length() : braceEnd(code, from), from < 0));
        }
        return out;
    }

    /** The `{` whose block [at] is in, or -1 for none. */
    static int braceAround(String code, int at) {
        int depth = 0;
        for (int i = at - 1; i >= 0; i--) {
            char c = code.charAt(i);
            if (c == '}') depth++;
            if (c == '{' && depth-- == 0) return i;
        }
        return -1;
    }

    /** Where the block that [open] begins ends. */
    static int braceEnd(String code, int open) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return i;
        }
        return code.length();
    }

    static List<Finding> ruleInheritedDescriptor(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (path.startsWith("benchmarks/") || path.startsWith("testkit/") || path.startsWith("testsuite/")) return out;
        String code = strip(source);
        String[] lines = code.split("\n", -1);
        String[] raw = source.split("\n", -1);
        boolean wildcard = false;
        Set<String> imported = new java.util.TreeSet<>();
        Set<String> aliases = new java.util.TreeSet<>();
        boolean fromNative = false;
        Matcher wild = WILDCARD_IMPORT.matcher(code);
        while (wild.find()) wildcard |= nativePackage(wild.group(1));
        Matcher named = NAMED_IMPORT.matcher(code);
        while (named.find()) {
            if (!nativePackage(named.group(1))) continue;
            fromNative = true;
            if (OPENING_CALLS.contains(named.group(2))) {
                imported.add(named.group(2));
                if (named.group(3) != null) aliases.add(named.group(3));
            }
        }
        if (!wildcard && !fromNative && !code.contains("platform.")) return out;
        List<OwnFunction> own = ownFunctions(code);
        String packages = String.join("|", NATIVE_PACKAGES.stream().map(Pattern::quote).toList());
        Pattern qualified = Pattern.compile("(?<![\\w.])(?:" + packages + "|platform\\.\\w+)\\.(" + OPENING_ALTERNATIVES + ")(?!\\w)");
        Pattern bare = Pattern.compile("(?<![\\w.])(" + OPENING_ALTERNATIVES + ")\\s*\\(|(?<![\\w.])::\\s*(" + OPENING_ALTERNATIVES + ")(?!\\w)");
        Pattern aliasCall = aliases.isEmpty() ? null : Pattern.compile("(?<![\\w.])(?:" + String.join("|", aliases) + ")\\s*\\(");
        int lineStart = 0;
        for (int i = 0; i < lines.length; lineStart += lines[i].length() + 1, i++) {
            String line = lines[i];
            boolean isImport = line.stripLeading().startsWith("import ");
            boolean hit = false;
            if (isImport) {
                Matcher m = NAMED_IMPORT.matcher(line);
                if (m.matches() && nativePackage(m.group(1)) && (OPENING_CALLS.contains(m.group(2)) || m.group(2).equals("F_DUPFD"))) hit = true;
            } else {
                if (qualified.matcher(line).find()) hit = true;
                Matcher call = bare.matcher(line);
                while (!hit && call.find()) {
                    String name = call.group(1) != null ? call.group(1) : call.group(2);
                    String before = line.substring(0, call.start()).stripTrailing();
                    int at = lineStart + call.start();
                    if (before.endsWith("fun") || own.stream().anyMatch(f -> f.name().equals(name) && f.isMeantAt(at, imported))) continue;
                    if (wildcard || imported.contains(name)) hit = true;
                }
                if (aliasCall != null && aliasCall.matcher(line).find() && !line.contains(" as ")) hit = true;
                if (F_DUPFD.matcher(line).find()) hit = true;
            }
            if (hit) out.add(new Finding(path, i + 1, "Z:inherited-descriptor", raw[i].strip()));
        }
        return out;
    }

    static final Pattern OPENING_IN_C = Pattern.compile("(?<![\\w.>])(" + OPENING_ALTERNATIVES + ")(?!\\w)");
    static final Pattern C_TYPE_BEFORE = Pattern.compile("(?:^|[\\s*])(?!return\\b|else\\b|case\\b|do\\b|sizeof\\b|goto\\b)\\w+\\s*\\**\\s*$");

    /**
     * As above for our own C, a `.h` or a `.def`'s C part: a call, a use of the function's address and a `#define` that names an opening call are
     * refused. A declaration (a return type stands before the name) and what a comment or a string says are not calls. The part of a `.def`
     * before its `---` is the definition's header, whose `#` lines are comments.
     */
    static List<Finding> ruleInheritedDescriptorInC(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        boolean header = path.endsWith(".def");
        for (int i = 0; i < code.length; i++) {
            if (header) {
                if (raw[i].strip().equals("---")) header = false;
                continue;
            }
            String line = code[i];
            String stripped = line.stripLeading();
            if (stripped.startsWith("#") && !stripped.replaceFirst("#\\s*", "").startsWith("define")) continue;
            String body = stripped.startsWith("#") ? stripped.replaceFirst("#\\s*define\\s+\\w+(\\([^)]*\\))?", "") : line;
            boolean hit = false;
            Matcher m = OPENING_IN_C.matcher(body);
            while (!hit && m.find()) {
                String after = body.substring(m.end()).stripLeading();
                String before = body.substring(0, m.start());
                boolean called = after.startsWith("(");
                boolean address = before.stripTrailing().endsWith("&");
                if (!called && !address) continue;
                if (called && C_TYPE_BEFORE.matcher(before).find() && !stripped.startsWith("#")) continue;
                hit = true;
            }
            if (F_DUPFD.matcher(body).find()) hit = true;
            if (hit) out.add(new Finding(path, i + 1, "Z:inherited-descriptor", raw[i].strip()));
        }
        return out;
    }

    // ── Z:nw-context-per-call, Z:nw-data-unchecked ──

    static final Pattern MAKES_CONTEXT = Pattern.compile("\\bnw_privacy_context_create\\s*\\(");
    static final Pattern MAKES_DATA = Pattern.compile("(?:\\b(\\w+)\\s*=\\s*)?\\bdispatch_data_create\\s*\\(");

    /**
     * Two things Network.framework does not say. It keeps every privacy context it is given for as long as the process runs (9.4 KB each), so
     * our C makes one inside a `dispatch_once` only. And it takes a send of NULL and answers it as sent, so the data a send copies its bytes into
     * is asked whether it is NULL by the statement after the one that makes it.
     */
    static List<Finding> ruleNetworkFrameworkInC(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher context = MAKES_CONTEXT.matcher(code);
        while (context.find()) {
            String statement = code.substring(Math.max(code.lastIndexOf(';', context.start()), 0), context.start());
            if (!statement.contains("dispatch_once")) out.add(findingAt(path, code, raw, context.start(), "Z:nw-context-per-call"));
        }
        Matcher data = MAKES_DATA.matcher(code);
        while (data.find()) {
            int closed = balancedEnd(code, data.end() - 1, '(', ')');
            int end = closed < 0 ? -1 : code.indexOf(';', closed);
            String next = end < 0 ? "" : code.substring(end + 1).stripLeading();
            String name = data.group(1);
            boolean asked = name != null && next.matches("(?s)if\\s*\\(\\s*(" + name + "\\s*==\\s*(NULL|nil)|!\\s*" + name + ")\\s*\\).*");
            if (!asked) out.add(findingAt(path, code, raw, data.start(), "Z:nw-data-unchecked"));
        }
        return out;
    }

    // ── Z:beside-network ──

    /** The platform calls that put a socket, or a whole process, on one network: what could go around a VPN. */
    static final Pattern PUTS_ON_A_NETWORK = Pattern.compile(
        "\\b(SO_BINDTODEVICE|SO_BINDTOIFINDEX|IP_BOUND_IF|IPV6_BOUND_IF|IP_UNICAST_IF|IPV6_UNICAST_IF|IP_MULTICAST_IF|IPV6_MULTICAST_IF)\\b"
            + "|\\bandroid_setsocknetwork\\b|\\bandroid_setprocnetwork\\b|\\bnw_parameters_(set_required|prohibit)_interface\\w*\\b|\\bnw_udp_create_(requiring|from)\\b"
            + "|\\.\\s*bindSocket\\s*\\(|\\b(bindProcessToNetwork|setProcessDefaultNetwork)\\b|\\bsetMulticastInterface\\s*\\("
            + "|\\b\\w*[nN]etwork\\w*\\s*(\\?\\.|\\.)\\s*(openConnection|socketFactory|getSocketFactory|getAllByName)\\b");

    /**
     * The files that may make such a call. A datagram engine is given a `NetworkBinding`, which only `BesideDefault.May` makes; the public connect to a kind
     * of interface and multicast take an `AroundVpn.Allowed` from their caller. A file listed here without a call is a finding, so the list cannot rot.
     */
    static final Set<String> PUTS_ON_A_NETWORK_HOMES = Set.of(
        "udp-natives/src/qnet/qnet_udp.c",
        "udp/src/nativeInterop/cinterop/NwUdp.def",
        "udp/src/nativeInterop/cinterop/nw_udp_helpers.h",
        "udp/src/nativeInterop/cinterop/UdpSockets.def",
        "udp/src/appleNativeImpl/kotlin/com/ditchoom/udp/NwDatagramEngine.kt",
        "udp/src/appleNativeImpl/kotlin/com/ditchoom/udp/NwRequiredInterface.apple.kt",
        "udp/src/commonJvmMain/kotlin/com/ditchoom/udp/JdkMulticast.kt",
        "udp/src/commonJvmMain/kotlin/com/ditchoom/udp/MulticastNioDatagramChannel.kt",
        "udp/src/jsMain/kotlin/com/ditchoom/udp/Dgram.kt",
        "udp/src/jsMain/kotlin/com/ditchoom/udp/MulticastNodeDatagramChannel.kt",
        "udp/src/appleNativeImpl/kotlin/com/ditchoom/udp/UdpSocket.apple.kt",
        "udp/src/androidMain/kotlin/com/ditchoom/udp/PutOnNetwork.android.kt",
        "tcp/src/androidMain/kotlin/com/ditchoom/tcp/internal/seat/PutOnNetwork.android.kt",
        "tcp/src/nativeInterop/cinterop/LinuxSockets.def",
        "tcp/src/nativeInterop/cinterop/NWHelpers.def",
        "tcp-natives/src/tcpnat/tcpnat.c");

    static List<Finding> ruleBesideNetwork(String path, String source) {
        List<Finding> out = new ArrayList<>();
        boolean home = PUTS_ON_A_NETWORK_HOMES.contains(path);
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        boolean seen = false;
        for (int i = 0; i < code.length; i++) {
            // A name in a string is looked up at run time (dlsym), which is a call too.
            boolean comment = raw[i].strip().startsWith("//") || raw[i].strip().startsWith("*") || raw[i].strip().startsWith("/*");
            boolean lookedUp = !comment && raw[i].contains("\"android_set");
            if (!lookedUp && !PUTS_ON_A_NETWORK.matcher(code[i]).find()) continue;
            seen = true;
            if (!home) out.add(new Finding(path, i + 1, "Z:beside-network", "a socket put on one network outside the datagram engines, which may go around a VPN: ask AllowedRoutes.on(pin) and open with its NetworkBinding: " + raw[i].strip()));
        }
        if (home && !seen) out.add(new Finding(path, 1, "Z:beside-network", "puts no socket on a network any more: take it out of PUTS_ON_A_NETWORK_HOMES"));
        return out;
    }

    // ── Z:unsaid-network ──

    /** The opens of a socket that take a `NetworkBinding`: without one the socket is on the system's default route, whatever networks its owner chose. */
    static final Pattern OPENS_A_DATAGRAM_SOCKET = Pattern.compile("\\bUdpSocket\\s*\\.\\s*(bind|connect)\\s*\\(");

    static final Pattern NAMES_ITS_NETWORK = Pattern.compile("\\b(binding|requiredInterface|NetworkBinding\\s*\\.\\s*\\w+)\\b");

    /** A published module opens a socket and leaves out which network it is on: the default would be taken, and a choice of networks passed over in silence. */
    static List<Finding> ruleUnsaidNetwork(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (path.startsWith("benchmarks/") || path.startsWith("testsuite/") || path.startsWith("testkit/")) return out;
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = OPENS_A_DATAGRAM_SOCKET.matcher(code);
        while (m.find()) {
            int close = matchingParen(code, m.end() - 1);
            String said = close < 0 ? "" : code.substring(m.end(), close);
            if (NAMES_ITS_NETWORK.matcher(said).find()) continue;
            int line = lineOf(code, m.start());
            out.add(new Finding(path, line, "Z:unsaid-network", "a socket opened with no word on its network, which is then the default route's whatever its owner chose: name the binding: " + raw[line - 1].strip()));
        }
        return out;
    }

    static Finding findingAt(String path, String code, String[] raw, int at, String rule) {
        int line = (int) code.substring(0, at).chars().filter(c -> c == '\n').count();
        return new Finding(path, line + 1, rule, raw[line].strip());
    }

    /** The C the published modules are built from: cinterop definitions and the natives' sources, without their tests and without what others wrote. */
    static List<Path> ownNativeSources(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String module : publishedModules(root)) {
            Path src = module.isEmpty() ? root.resolve("src") : root.resolve(module).resolve("src");
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> walk = Files.walk(src)) {
                walk.filter(p -> p.toString().matches(".*\\.(c|h|def)$") && !p.toString().contains("/test/") && !p.toString().contains("liburing"))
                    .sorted().forEach(out::add);
            }
        }
        return out;
    }

    /** What stands between the constructor of the declaration whose name ends at [at] and its body, from its colon on; empty when it has no supertypes. Arguments are left out. */
    static String supertypes(String code, int at) {
        StringBuilder head = new StringBuilder();
        for (int i = at; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '{' || c == '=' || c == ';' || c == '}' || c == ')') break;
            if (c == '(') {
                int end = balancedEnd(code, i, '(', ')');
                if (end < 0) break;
                i = end;
                continue;
            }
            if (c == '\n') {
                String rest = code.substring(i, Math.min(code.length(), i + 400)).stripLeading();
                String soFar = head.toString().stripTrailing();
                boolean goesOn = soFar.endsWith(",") || soFar.endsWith(":") || soFar.endsWith(" by") || rest.startsWith(":") || rest.startsWith(",") || rest.startsWith("(")
                    || rest.startsWith("{") || rest.startsWith("by ") || rest.matches("(?s)(private|internal|protected|public)?\\s*constructor\\b.*");
                if (!goesOn) break;
            }
            head.append(c);
        }
        int colon = head.indexOf(":");
        return colon < 0 ? "" : head.substring(colon);
    }

    // ── Z:string-exception-ctor ──
    /**
     * A public exception class whose constructor takes a message-like String is stringly: the typed facts belong in fields and the
     * message is derived from them (the SocketTimeoutException pattern). Flags a non-private, non-internal class whose supertype call
     * is an `...Exception(` or `Throwable(` and whose primary constructor, or any `constructor(..)` in its body, has a parameter
     * of type String named message, msg, detail, details, reason, description, why or explanation.
     */
    static final Pattern CLASS_HEAD = Pattern.compile("(?<![\\w.])class\\s+(\\w+)\\s*(<[^>]*>)?\\s*");
    static final Pattern EXCEPTION_SUPER = Pattern.compile("\\b\\w*(Exception|Throwable)\\s*\\(");
    static final Pattern MESSAGE_STRING_PARAM = Pattern.compile("\\b(message|msg|detail|details|reason|description|why|explanation)\\s*:\\s*String\\b");

    static int balancedEnd(String code, int open, char left, char right) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == left) depth++;
            else if (c == right && --depth == 0) return i;
        }
        return -1;
    }

    static List<Finding> ruleStringExceptionCtor(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = CLASS_HEAD.matcher(code);
        while (m.find()) {
            int lineStart = code.lastIndexOf('\n', m.start()) + 1;
            String before = code.substring(lineStart, m.start());
            if (before.matches(".*\\b(private|internal|protected)\\b.*")) continue;
            int at = m.end();
            // An optional `private constructor` / `@Annotation constructor` before the parameter list.
            Matcher ctor = Pattern.compile("\\G(?:@[\\w.]+(?:\\([^)]*\\))?\\s*)*(?:(private|internal|protected|public)\\s+)?(?:constructor\\s*)?\\(").matcher(code);
            ctor.region(at, code.length());
            String params = "";
            int afterParams = at;
            if (ctor.lookingAt()) {
                if (ctor.group(1) != null && !ctor.group(1).equals("public")) continue;
                int open = ctor.end() - 1;
                int close = balancedEnd(code, open, '(', ')');
                if (close < 0) continue;
                params = code.substring(open + 1, close);
                afterParams = close + 1;
            }
            // The header runs to the body's brace, or to the first line break not followed by a continuation (`:` or `,`).
            int bodyOpen = -1;
            int headEnd = code.length();
            for (int i = afterParams; i < code.length(); i++) {
                char c = code.charAt(i);
                if (c == '{') {
                    bodyOpen = i;
                    headEnd = i;
                    break;
                }
                if (c == '(') {
                    int e = balancedEnd(code, i, '(', ')');
                    if (e < 0) break;
                    i = e;
                    continue;
                }
                if (c == '\n') {
                    int next = i + 1;
                    while (next < code.length() && (code.charAt(next) == ' ' || code.charAt(next) == '\t' || code.charAt(next) == '\n')) next++;
                    if (next >= code.length() || (code.charAt(next) != ':' && code.charAt(next) != ',')) {
                        headEnd = i;
                        break;
                    }
                }
            }
            String supers = code.substring(afterParams, headEnd);
            if (!supers.contains(":") || !EXCEPTION_SUPER.matcher(supers).find()) continue;
            boolean flagged = MESSAGE_STRING_PARAM.matcher(params).find();
            if (!flagged && bodyOpen >= 0) {
                int bodyClose = balancedEnd(code, bodyOpen, '{', '}');
                String body = code.substring(bodyOpen, bodyClose < 0 ? code.length() : bodyClose);
                Matcher sec = Pattern.compile("\\bconstructor\\s*\\(").matcher(body);
                while (sec.find() && !flagged) {
                    int open = bodyOpen + sec.end() - 1;
                    int close = balancedEnd(code, open, '(', ')');
                    if (close > 0 && MESSAGE_STRING_PARAM.matcher(code.substring(open + 1, close)).find()) flagged = true;
                }
            }
            if (flagged) {
                int line = (int) code.substring(0, m.start()).chars().filter(ch -> ch == '\n').count();
                out.add(new Finding(path, line + 1, "Z:string-exception-ctor", raw[line].strip()));
            }
        }
        return out;
    }

    static List<Finding> allowListFindings(Path root) throws IOException {
        List<Finding> problems = new ArrayList<>();
        Map<String, Allowed> allowed = readAllowlist(root, problems);
        loadCinteropPackages(root);
        List<Finding> hits = new ArrayList<>();
        Map<String, Map<String, Integer>> table = new TreeMap<>();
        int udpFiles = 0;
        // U and Z: every published module's production source.
        List<String> modules = publishedModules(root);
        int scanned = 0;
        for (String module : modules) {
            for (Path file : mainSources(root, module)) {
                String path = root.relativize(file).toString().replace('\\', '/');
                if (path.contains("/build/")) continue;
                scanned++;
                String text = Files.readString(file);
                hits.addAll(ruleOneImplementation(path, text));
                hits.addAll(ruleReflection(path, text));
                hits.addAll(ruleByteLoop(path, text));
                hits.addAll(ruleDefaultClock(path, text));
                hits.addAll(ruleNonCancellable(path, text));
                hits.addAll(ruleFoldReturn(path, text));
                hits.addAll(ruleBlockingWait(path, text));
                hits.addAll(ruleKindCompared(path, text));
                hits.addAll(ruleMainDelivery(path, text));
                hits.addAll(ruleCauseDropped(path, text));
                hits.addAll(ruleRunCatchingSuspend(path, text));
                // Everywhere, the engines and the test kits too: a kit that hides memory tests another machine than the real lane runs.
                hits.addAll(ruleBufferHidesMemory(path, text));
                hits.addAll(ruleInterruptedCaller(path, text));
                hits.addAll(ruleInheritedDescriptor(path, text));
                hits.addAll(ruleBesideNetwork(path, text));
                hits.addAll(ruleUnsaidNetwork(path, text));
                hits.addAll(ruleSigpipeSocket(path, text));
                hits.addAll(ruleRingCancel(path, text));
                hits.addAll(ruleUndrainedThread(path, text));
                hits.addAll(ruleMemoryNotInjected(path, text));
                if (!zCovered(path)) {
                    for (Finding hit : ruleStrict(path, text)) {
                        hits.add(hit);
                        table.computeIfAbsent(module.isEmpty() ? "(root)" : module, k -> new TreeMap<>()).merge(hit.rule().substring(2), 1, Integer::sum);
                    }
                }
            }
        }
        for (Path file : ownNativeSources(root)) {
            hits.addAll(ruleInheritedDescriptorInC(root.relativize(file).toString().replace('\\', '/'), Files.readString(file)));
            hits.addAll(ruleNetworkFrameworkInC(root.relativize(file).toString().replace('\\', '/'), Files.readString(file)));
            hits.addAll(ruleBesideNetwork(root.relativize(file).toString().replace('\\', '/'), Files.readString(file)));
        }
        for (Path file : sigpipeNativeSources(root)) {
            hits.addAll(ruleSigpipeSocket(root.relativize(file).toString().replace('\\', '/'), Files.readString(file)));
            hits.addAll(ruleRingCancel(root.relativize(file).toString().replace('\\', '/'), Files.readString(file)));
        }
        if (scanned == 0) {
            System.err.println("CoreDefaultsCheck: rules U and Z found no production source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        // S: the test sources.
        int skipScanned = 0;
        List<Path> kotlinFiles = new ArrayList<>();
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                return name.equals("build") || name.equals(".git") || name.equals(".gradle") || name.equals("node_modules") || name.equals(".claude")
                    ? java.nio.file.FileVisitResult.SKIP_SUBTREE : java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                if (file.toString().endsWith(".kt")) kotlinFiles.add(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        for (Path file : kotlinFiles.stream().sorted().toList()) {
            String path = root.relativize(file).toString().replace('\\', '/');
            if (!inSkipScope(path)) continue;
            skipScanned++;
            hits.addAll(ruleSilentSkip(path, Files.readString(file)));
        }
        int rtScanned = 0;
        for (Path file : kotlinFiles.stream().sorted().toList()) {
            String path = root.relativize(file).toString().replace('\\', '/');
            if (!inRealTimeScope(path)) continue;
            rtScanned++;
            hits.addAll(ruleRealTimeWait(path, Files.readString(file)));
            hits.addAll(ruleTestClock(path, Files.readString(file)));
        }
        if (rtScanned == 0) {
            System.err.println("CoreDefaultsCheck: rule RT found no test source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        if (skipScanned == 0) {
            System.err.println("CoreDefaultsCheck: rule S found no test source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        if (writeAllowlist) {
            Map<String, List<Finding>> byKey = new TreeMap<>();
            for (Finding h : hits) byKey.computeIfAbsent(h.file() + "|" + h.rule(), k -> new ArrayList<>()).add(h);
            Map<String, Integer> sizes = new TreeMap<>();
            for (var e : byKey.entrySet()) sizes.put(e.getKey(), e.getValue().size());
            List<String> growth = allowListGrowth(allowed, sizes);
            if (!growth.isEmpty() && !allowGrowth) {
                System.err.println("CoreDefaultsCheck: refusing to write an allow-list that grows (the list only shrinks; fix the code, or pass --allow-growth for a deliberate seed):");
                for (String g : growth) System.err.println("  " + g);
                System.exit(1);
            }
            List<String> lines = new ArrayList<>();
            lines.add("# One line per file and rule: file|rule|count|reason. A file holds at most `count` hits of the rule and fewer fails too (lower it),");
            lines.add("# so the list only shrinks. Rules: N (an uncancellable block with no bound helper in its function), S (a test skipped per platform), RT (a real-clock wait in a test), TC (a test on the system's clock), DC (a production declaration that defaults to it), U (a platform UDP/TCP call outside its engine),");
            lines.add("# Z:<name> (a strict text rule of CoreDefaultsCheck.LINE_RULES in a published module). Every line needs a written reason.");
            for (var e : byKey.entrySet()) {
                Finding first = e.getValue().get(0);
                Allowed kept = allowed.get(e.getKey());
                String reasons = kept != null ? kept.reason()
                    : e.getValue().stream().map(h -> seedReason(h.rule(), h.file(), h.text())).distinct().collect(java.util.stream.Collectors.joining("; "));
                lines.add(first.file() + "|" + first.rule() + "|" + e.getValue().size() + "|" + reasons);
            }
            Files.write(root.resolve(ALLOWLIST), lines);
            System.out.println("CoreDefaultsCheck: wrote " + byKey.size() + " allow-list lines (" + hits.size() + " hits) to " + ALLOWLIST);
            System.exit(0);
        }
        int[] counted = new int[1];
        List<Finding> out = allowListed(root, ALLOWLISTED_RULES, hits, problems, allowed, counted);
        long uFiles = allowed.values().stream().filter(a -> a.rule().equals("U")).count();
        long sFiles = allowed.values().stream().filter(a -> a.rule().equals("S")).count();
        long zFiles = allowed.values().stream().filter(a -> a.rule().startsWith("Z:")).count();
        System.out.println("  rules S, U, Z: " + scanned + " production and " + skipScanned + " test sources; allow-listed files: U " + uFiles + ", S " + sFiles
            + ", Z (file and rule) " + zFiles + "; " + counted[0] + " allow-listed hits (the list only shrinks); " + out.size() + " new or stale");
        return out;
    }

    static int selfTestAllowList() {
        int failures = 0;
        Map<String, Allowed> held = new LinkedHashMap<>();
        held.put("a/A.kt|Z:nullable", new Allowed("a/A.kt", "Z:nullable", 3, "r"));
        if (!allowListGrowth(held, Map.of("a/A.kt|Z:nullable", 3)).isEmpty() || !allowListGrowth(held, Map.of("a/A.kt|Z:nullable", 2)).isEmpty()) {
            System.err.println("SELFTEST: the allow-list writer called a same or lower count growth");
            failures++;
        }
        if (allowListGrowth(held, Map.of("a/A.kt|Z:nullable", 4)).size() != 1) {
            System.err.println("SELFTEST: the allow-list writer let a count be raised");
            failures++;
        }
        if (allowListGrowth(held, Map.of("a/A.kt|Z:nullable", 3, "b/B.kt|Z:lock", 1)).size() != 1) {
            System.err.println("SELFTEST: the allow-list writer let an entry be added");
            failures++;
        }
        String[][] hidden = {
            {"class A(\n    private val inner: ReadBuffer,\n) : ReadBuffer by inner {\n", "1"},
            {"internal class A private constructor() : WriteBuffer {\n", "1"},
            {"class A(val b: PlatformBuffer) :\n    PlatformBuffer by b,\n    CloseableBuffer {\n", "1"},
            {"val a = object : ReadBuffer by inner {\n", "1"},
            {"class A<T>(val f: () -> Unit) : Run, com.ditchoom.buffer.PlatformBuffer by view {\n", "1"},
            {"class A(val b: ReadBuffer) : ReadBuffer by b,\n    ViewWrapper {\n", "0"},
            {"class A(val b: PlatformBuffer) : PlatformBuffer by b, BufferWrapper {\n", "0"},
            {"class A(val b: WriteBuffer) : WriteBuffer by b,\n    NativeMemoryAccess {\n", "0"},
            {"class A(\n    val b: ReadBuffer,\n) : Codec<ReadBuffer> {\n", "0"},
            {"class A(val b: ReadBuffer)\n\nval c: ReadBuffer = b\n", "0"},
            {"// class A(b: ReadBuffer) : ReadBuffer by b {\nclass B\n", "0"},
        };
        for (String[] one : hidden) {
            if (ruleBufferHidesMemory("io/src/commonMain/kotlin/A.kt", one[0]).size() != Integer.parseInt(one[1])) {
                System.err.println("SELFTEST: Z:buffer-hides-memory must answer " + one[1] + " for " + one[0]);
                failures++;
            }
        }
        String[][] ownMemory = {
            {"private val shared = BufferFactory.deterministic().allocate(8.MiB)\n", "1"},
            {"val a =\n    BufferFactory\n        .deterministic()\n        .allocate(1.bytes)\n", "1"},
            {"class A(private val factory: BufferFactory = BufferFactory.deterministic())\n", "1"},
            {"/** `BufferFactory.deterministic()` made it. */\nval a = factory.allocate(1.bytes)\n", "0"},
            {"val a = BufferFactory.managed().allocate(1.bytes)\n", "0"},
        };
        for (String[] one : ownMemory) {
            if (ruleMemoryNotInjected("io/src/commonMain/kotlin/A.kt", one[0]).size() != Integer.parseInt(one[1])) {
                System.err.println("SELFTEST: Z:memory-not-injected must answer " + one[1] + " for " + one[0]);
                failures++;
            }
        }
        String[] byteLoops = {
            "fun f(from: ReadBuffer, to: WriteBuffer, n: Int) {\n    for (i in 0 until n) to.writeByte(from[i])\n}\n",
            "fun f(b: ReadBuffer) {\n    while (b.hasRemaining()) {\n        sum += b.readByte()\n    }\n}\n",
            "fun f(b: ReadBuffer, n: Int) {\n    var i = 0\n    while (i < n && b[i].toInt() != LF) i++\n}\n",
            "fun f(h: HeldBytes) {\n    repeat(h.available()) { copy.writeByte(h.peekByte(it)) }\n}\n"};
        for (String one : byteLoops) {
            if (ruleByteLoop("http1/src/commonMain/kotlin/A.kt", one).size() != 1) {
                System.err.println("SELFTEST: B missed " + one);
                failures++;
            }
        }
        String[] notByteLoops = {
            "fun f(b: WriteBuffer) {\n    for (i in 0 until 8) b.writeByte(0)\n}\n",
            "fun f(b: WriteBuffer, n: Int) {\n    // per-byte: a varint is at most nine bytes and ends at the first clear high bit\n    while (true) {\n        val x = b.readByte()\n    }\n}\n",
            "fun f(b: WriteBuffer, n: Int) {\n    while (true) { // per-byte: Huffman state machine\n        b.writeByte(1)\n    }\n}\n",
            "fun f(xs: List<Long>) {\n    for (x in xs) total += x\n}\n",
            "fun f(b: ReadBuffer) {\n    while (b.remaining() >= 8) sum += b.readLong()\n}\n",
            "fun f(b: ReadBuffer) {\n    // for (i in 0 until n) b.readByte()\n    val x = \"while (a) b.readByte()\"\n}\n"};
        for (String one : notByteLoops) {
            if (!ruleByteLoop("http1/src/commonMain/kotlin/A.kt", one).isEmpty()) {
                System.err.println("SELFTEST: B flagged " + one);
                failures++;
            }
        }
        String[] reflective = {
            "val m = Class.forName(\"x.Y\").getMethod(\"z\")\n", "val f = Unsafe::class.java.getDeclaredField(\"theUnsafe\")\n",
            "import sun.misc.Unsafe\n", "f.isAccessible = true\n", "import java.lang.reflect.Method\n", "val l = ServiceLoader.load(X::class.java)\n",
            "AtomicIntegerFieldUpdater.newUpdater(A::class.java, \"word\")\n", "val h = MethodHandles.lookup()\n"};
        for (String one : reflective) {
            if (ruleReflection("io/src/commonJvmMain/kotlin/A.kt", one).size() != 1) {
                System.err.println("SELFTEST: Reflect missed " + one);
                failures++;
            }
        }
        String[] notReflective = {
            "val s = Foo::class.java.classLoader?.getResourceAsStream(\"x\")\n", "// Class.forName(\"x\")\n", "val t = Thread.currentThread()\n",
            "val a = Files.readAttributes(p, BasicFileAttributes::class.java)\n", "val x = \"Class.forName\"\n", "val h = MethodHandles.dropArguments(a, 0)\n"};
        for (String one : notReflective) {
            if (!ruleReflection("io/src/commonJvmMain/kotlin/A.kt", one).isEmpty()) {
                System.err.println("SELFTEST: Reflect flagged " + one);
                failures++;
            }
        }
        String channels = "import java.nio.channels.SocketChannel\n";
        String[][] calls = {
            {channels + "fun f() = channel.read(into)\n", "1"},
            {channels + "fun f() = server.accept()\n", "1"},
            {channels + "fun f() = interruptPutAside { channel.read(into) }\n", "0"},
            {channels + "fun f() = interruptPutAside {\n    channel.write(gathered, 0, count)\n}\n", "0"},
            {channels + "// channel.read(into) comes first\nfun f() = seat.read(into)\n", "0"},
            {"import java.nio.channels.FileChannel\nfun f() = channel.read(into, at)\n", "0"},
        };
        for (String[] one : calls) {
            if (ruleInterruptedCaller("tcp/src/commonJvmMain/kotlin/A.kt", one[0]).size() != Integer.parseInt(one[1])) {
                System.err.println("SELFTEST: Z:interrupted-caller must answer " + one[1] + " for " + one[0]);
                failures++;
            }
        }
        // Rule Z, turned round: every opening call is refused by name, the flags make no difference, only the allow-list does.
        String posix = "import platform.posix.socket\nimport platform.posix.fopen\nimport platform.posix.mkstemp\n";
        NATIVE_PACKAGES.add("com.ditchoom.io.loop.uring.linux");
        String wildPosix = "import platform.posix.*\n";
        String wildLinux = "import platform.linux.*\n";
        String cinterop = "import com.ditchoom.io.loop.uring.linux.*\nimport platform.posix.usleep\n";
        String[][] opens = {
            // 1: refused
            {posix + "val fd = socket(AF_INET, SOCK_STREAM, 0)\n", "4"},
            {posix + "val fd = socket(AF_INET, SOCK_STREAM or SOCK_CLOEXEC, 0)\n", "4"},
            {posix + "val fd = closeOnExec(socket(AF_INET, SOCK_STREAM, 0))\n", "4"},
            {posix + "val f = fopen(path, \"re\")\n", "4"},
            {posix + "val fd = mkstemp(path)\n", "4"},
            {"import platform.posix.pipe\nif (pipe(ends) != 0) return\ncloseOnExec(ends[0])\n", "2"},
            {"import platform.posix.socket as sock\nval fd = sock(AF_INET, SOCK_STREAM, 0)\n", "2"},
            {"import platform.posix.close\nval fd = platform.posix.socket(AF_INET, SOCK_STREAM, 0)\n", "1"},
            {cinterop + "val fd = eventfd(0u, EFD_NONBLOCK)\n", "1"},
            {cinterop + "fun f() = io_uring_prep_accept(sqe, fd, a, b, 0)\n", "1"},
            {"import com.ditchoom.io.loop.uring.linux.io_uring_prep_accept\nfun f() = io_uring_prep_accept(sqe, fd, a, b, 0)\n", "2"},
            {wildLinux + "val e = epoll_create1(0)\n", "1"},
            {wildLinux + "val e = inotify_init()\n", "1"},
            {wildLinux + "val e = timerfd_create(CLOCK_MONOTONIC, 0)\n", "1"},
            {wildPosix + "val e = dup2(a, b)\n", "1"},
            {wildPosix + "val e = dup(a)\n", "1"},
            {wildPosix + "val e = socketpair(AF_UNIX, SOCK_STREAM, 0, ends)\n", "1"},
            {wildPosix + "val e = fcntl(fd, F_DUPFD, 0)\n", "1"},
            {wildPosix + "val e = creat(path, 0x180u)\n", "1"},
            {wildPosix + "val e = freopen(path, \"r\", f)\n", "1"},
            {wildPosix + "val fd = open(path, O_RDONLY or O_CLOEXEC)\n", "1"},
            {"import com.ditchoom.io.loop.uring.linux.io_uring_prep_multishot_accept\nfun f() = io_uring_prep_multishot_accept(sqe, fd, a, b, 0)\n", "2"},
            {"import com.ditchoom.io.loop.uring.linux.io_uring_prep_socket\nfun f() = io_uring_prep_socket(sqe, AF_INET, SOCK_STREAM, 0, 0u)\n", "2"},
            {"import com.ditchoom.io.loop.uring.linux.io_uring_prep_openat\nfun f() = io_uring_prep_openat(sqe, AT_FDCWD, p, O_RDONLY, 0u)\n", "2"},
            {"import platform.darwin.*\nval q = kqueue()\n", "1"},
            {"import platform.posix.socket\nval open = ::socket\nval fd = open(AF_INET, SOCK_STREAM, 0)\n", "2"},
            {"import platform.linux.accept4\nval fd = accept4(l, null, null, 0)\n", "2"},
            {"import platform.posix.accept\nval fd = accept(l, null, null)\n", "2"},
            {posix + "val fd = socket(\n  AF_INET,\n  SOCK_STREAM\n    or SOCK_NONBLOCK\n    or SOCK_CLOEXEC,\n  0)\n", "4"},
            // 0: not an opening call
            {posix + "// socket(AF_INET, SOCK_STREAM, 0) comes first\nval a = open(event, io)\nval b = net.socket(1)\n", "3"},
            {"fun open(a: Int) = open(a, 1)\n", "0"},
            {"import platform.posix.*\nclass A { fun open(door: Door) = 1\n fun go() = open(door) }\n", "0"},
            {posix + "val s = \"socket(AF_INET) failed\"\n", "3"},
            {posix + "/** calls socket(AF_INET, x, 0) */\nval s = 1\n", "3"},
            {wildPosix + "val a = reopen(1)\nval b = mysocket(2)\nval c = socketFd(3)\nval d = file.open(4)\n", "0"},
            {wildPosix + "val a = fcntl(fd, F_DUPFD_CLOEXEC, 3)\n", "0"},
            {"import kotlinx.coroutines.*\nval a = open(door)\n", "0"},
            // A value, or a function of another class, of that name hides no call of the file.
            {wildPosix + "class A { private val socket = Holder()\n fun go() = socket(AF_INET, SOCK_STREAM, 0) }\n", "1"},
            {wildPosix + "fun a() { val socket = 1 }\nfun b() = socket(AF_INET, SOCK_STREAM, 0)\n", "1"},
            {"import platform.posix.open\nfun a() { val open = alloc<stat>() }\nfun b() = open(path, O_RDONLY)\n", "2"},
            {wildPosix + "class A { fun open(door: Door) = 1 }\nfun b() = open(path, O_RDONLY)\n", "1"},
            {"import platform.posix.open\nfun open(door: Door) = 1\nfun b() = open(path, O_RDONLY)\n", "2"},
            {"open class A\n", "0"},
        };
        for (String[] one : opens) {
            if (ruleInheritedDescriptor("tcp/src/linuxMain/kotlin/A.kt", one[0]).size() != Integer.parseInt(one[1])) {
                System.err.println("SELFTEST: Z:inherited-descriptor must answer " + one[1] + " for " + one[0] + " (got " + ruleInheritedDescriptor("tcp/src/linuxMain/kotlin/A.kt", one[0]).size() + ")");
                failures++;
            }
        }
        String[][] opensInC = {
            {"int fd = socket(family, SOCK_DGRAM, 0);\nreturn fd;\n", "1"},
            {"int fd = socket(family, SOCK_DGRAM | SOCK_CLOEXEC, 0);\n", "1"},
            {"int fd = socket(family, SOCK_DGRAM, 0);\nif (fd >= 0) fcntl(fd, F_SETFD, FD_CLOEXEC);\n", "1"},
            {"int b = dup(fd);\nreturn b;\n", "1"},
            {"int b = epoll_create(1);\nreturn b;\n", "1"},
            {"int b = mkstemp(tmpl);\nreturn b;\n", "1"},
            {"int b = openat(AT_FDCWD, p, O_RDONLY);\nreturn b;\n", "1"},
            {"int r = socketpair(AF_UNIX, SOCK_STREAM, 0, sv);\nreturn r;\n", "1"},
            {"int r = inotify_init();\nreturn r;\n", "1"},
            {"#define ACC(l) accept(l, 0, 0)\nint f(int l) { return ACC(l); }\n", "1"},
            {"static int f(int l) { return accept4(l, 0, 0, SOCK_CLOEXEC); }\n", "1"},
            {"int (*make)(int, int, int) = &socket;\n", "1"},
            {"int r = fcntl(fd, F_DUPFD, 0);\n", "1"},
            {"headers = sys/socket.h\n# a comment mentions socket(2)\n---\nstatic inline int f(int l) { return accept4(l, 0, 0, SOCK_CLOEXEC); }\n", "1"},
            // 0
            {"int socket(int, int, int);\n", "0"},
            {"extern int accept4(int fd, struct sockaddr *a, socklen_t *l, int flags);\n", "0"},
            {"int r = ops->open(x);\nint s = ops.open(x);\n", "0"},
            {"/* we open (and close) it */\nint x;\n", "0"},
            {"int b = qn_socket(f);\nint c = reopen(1);\n", "0"},
            {"// socket(AF_INET, SOCK_DGRAM, 0) is called by the caller\nint x;\n", "0"},
            {"#include <sys/socket.h>\n#ifdef __linux__\n#endif\n", "0"},
            {"const char *m = \"socket(2) failed\";\n", "0"},
        };
        for (String[] one : opensInC) {
            String file = one[0].startsWith("headers") ? "network-monitor/src/nativeInterop/cinterop/a.def" : "udp-natives/src/qnet/a.c";
            if (ruleInheritedDescriptorInC(file, one[0]).size() != Integer.parseInt(one[1])) {
                System.err.println("SELFTEST: Z:inherited-descriptor in C must answer " + one[1] + " for " + one[0]);
                failures++;
            }
        }
        String[][] frameworkInC = {
            {"nw_parameters_set_privacy_context(p, nw_privacy_context_create(\"one\"));\n", "1"},
            {"dispatch_once(&once, ^{ a = 1; });\nc = nw_privacy_context_create(\"one\");\n", "1"},
            {"dispatch_once(&once, ^{ c = nw_privacy_context_create(\"one\"); });\n", "0"},
            {"dispatch_once(&once, ^{\n    c = nw_privacy_context_create(\"one\");\n});\n", "0"},
            {"// nw_privacy_context_create(\"one\") is for good\nint x;\n", "0"},
            {"dispatch_data_t d = dispatch_data_create(b, n, q,\n    DISPATCH_DATA_DESTRUCTOR_FREE);\nnw_connection_send(c, d, x, true, h);\n", "1"},
            {"nw_connection_send(c, dispatch_data_create(b, n, q, f), x, true, h);\n", "1"},
            {"d = dispatch_data_create(b, n, q, f);\nif (e == NULL) return;\n", "1"},
            {"d = dispatch_data_create(b, n, q, f);\nsend(d);\nif (d == NULL) return;\n", "1"},
            {"dispatch_data_t d = dispatch_data_create(b, n, q,\n    f);\n// no memory\nif (d == NULL) {\n    free(b);\n    return -1;\n}\n", "0"},
            {"d = dispatch_data_create(b, n, q, f);\nif (!d) return;\n", "0"},
        };
        for (String[] one : frameworkInC) {
            if (ruleNetworkFrameworkInC("tcp/src/nativeInterop/cinterop/a.def", one[0]).size() != Integer.parseInt(one[1])) {
                System.err.println("SELFTEST: Z:nw-context-per-call and Z:nw-data-unchecked must answer " + one[1] + " for " + one[0]);
                failures++;
            }
        }
        String[][] besideNetwork = {
            {"quic/src/androidMain/kotlin/A.kt", "network.bindSocket(fd)\n", "1"},
            {"quic/src/androidMain/kotlin/A.kt", "val c = network.openConnection(url)\nval f = wifiNetwork?.socketFactory\n", "2"},
            {"quic/src/androidMain/kotlin/A.kt", "manager.bindProcessToNetwork(network)\n", "1"},
            {"tcp/src/linuxMain/kotlin/A.kt", "setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, name, len)\n", "1"},
            {"tcp/src/nativeInterop/cinterop/a.def", "nw_parameters_set_required_interface(p, i);\nsetsockopt(fd, IPPROTO_IP, IP_BOUND_IF, &i, sizeof i);\n", "2"},
            {"tcp-natives/src/a.c", "void *f = dlsym(lib, \"android_setsocknetwork\");\n", "1"},
            {"quic/src/commonMain/kotlin/A.kt", "// Network.bindSocket and SO_BINDTODEVICE\n/** nw_parameters_set_required_interface_type */\n", "0"},
            {"http-okhttp/src/commonJvmMain/kotlin/A.kt", "val s = client.socketFactory\nval b = bindSocket(at)\nval c = url.openConnection()\n", "0"},
            {"udp/src/nativeInterop/cinterop/NwUdp.def", "nw_parameters_set_required_interface_type(p, t);\n", "0"},
            {"udp/src/nativeInterop/cinterop/NwUdp.def", "int nothing;\n", "1"},
        };
        for (String[] one : besideNetwork) {
            if (ruleBesideNetwork(one[0], one[1]).size() != Integer.parseInt(one[2])) {
                System.err.println("SELFTEST: Z:beside-network must answer " + one[2] + " for " + one[0] + ": " + one[1]);
                failures++;
            }
        }
        String[][] unsaidNetwork = {
            {"quic/src/commonMain/kotlin/A.kt", "val c = UdpSocket.connect(to, from, size, factory)\n", "1"},
            {"quic/src/commonMain/kotlin/A.kt", "val c = UdpSocket.bind()\nval d = UdpSocket\n    .bind(\n        at,\n    )\n", "2"},
            {"quic/src/commonMain/kotlin/A.kt", "val c = UdpSocket.connect(\n    to(a, b),\n    from,\n    binding = NetworkBinding.DefaultRoute,\n)\n", "0"},
            {"udp/src/commonMain/kotlin/A.kt", "Outcome.ok(UdpSocket.bind(at, size, config.bufferFactory, binding))\n", "0"},
            {"udp/src/commonMain/kotlin/A.kt", "// UdpSocket.bind()\n", "0"},
            {"benchmarks/native/src/commonMain/kotlin/A.kt", "UdpSocket.bind()\n", "0"},
        };
        for (String[] one : unsaidNetwork) {
            if (ruleUnsaidNetwork(one[0], one[1]).size() != Integer.parseInt(one[2])) {
                System.err.println("SELFTEST: Z:unsaid-network must answer " + one[2] + " for " + one[0] + ": " + one[1]);
                failures++;
            }
        }
        String applePosix = "import platform.posix.socket\n";
        String[][] sockets = {
            {"udp/src/appleNativeImpl/kotlin/A.kt", applePosix + "val fd = socket(AF_INET, SOCK_DGRAM, 0)\n", "1"},
            {"udp/src/appleNativeImpl/kotlin/A.kt", applePosix + "val fd = noSigpipe(socket(AF_INET, SOCK_DGRAM, 0))\n", "0"},
            {"udp/src/linuxMain/kotlin/A.kt", applePosix + "val fd = socket(AF_INET, SOCK_DGRAM, 0)\n", "0"},
            {"udp/src/linuxMain/kotlin/A.kt", "import platform.posix.sendmsg\nval n = sendmsg(fd, m, MSG_DONTWAIT)\n", "1"},
            {"udp/src/linuxMain/kotlin/A.kt", "import platform.posix.sendmsg\nval n = sendmsg(fd, m, MSG_DONTWAIT or MSG_NOSIGNAL)\n", "0"},
            {"udp-natives/src/qnet/a.c", "int fd = socket(family, SOCK_DGRAM, 0);\n", "1"},
            {"udp-natives/src/qnet/a.c", "int fd = qn_socket(family, SOCK_DGRAM);\n", "0"},
            {"udp-natives/src/qnet/a.c", "static int qn_socket(int f, int t) {\n    int fd = socket(f, t, 0);\n    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);\n", "0"},
            {"udp-natives/src/qnet/a.c", "sent = sendmsg(fd, &h, MSG_DONTWAIT);\n", "1"},
            {"udp-natives/src/qnet/a.c", "sent = sendmsg(fd, &h, MSG_DONTWAIT | QN_NOSIGNAL);\n", "0"},
        };
        for (String[] one : sockets) {
            if (ruleSigpipeSocket(one[0], one[1]).size() != Integer.parseInt(one[2])) {
                System.err.println("SELFTEST: Z:sigpipe-socket must answer " + one[2] + " for " + one[0] + ": " + one[1]);
                failures++;
            }
        }
        String[][] ringCancels = {
            {"udp/src/linuxMain/kotlin/A.kt", "io_uring_prep_cancel64(sqe, parked.toULong(), 0)\n", "1"},
            {"udp/src/linuxMain/kotlin/A.kt", "import com.ditchoom.io.loop.uring.linux.io_uring_prep_cancel_fd as cancel\n", "1"},
            {"io-loop/src/linuxMain/kotlin/com/ditchoom/io/loop/uring/RingLoop.kt", "io_uring_prep_cancel(sqe, null, 0)\n", "1"},
            {"io-loop/src/linuxMain/kotlin/com/ditchoom/io/loop/uring/RingCancels.kt", "io_uring_prep_cancel64(sqe, target.toULong(), 0)\n", "0"},
            {"udp/src/linuxMain/kotlin/A.kt", "// not io_uring_prep_cancel_fd: it names a descriptor\nIoUringManager.cancelOperation { parked.value }\n", "0"},
            {"tcp/src/linuxTest/kotlin/A.kt", "io_uring_prep_cancel64(sqe, 1uL, 0)\n", "0"},
        };
        for (String[] one : ringCancels) {
            if (ruleRingCancel(one[0], one[1]).size() != Integer.parseInt(one[2])) {
                System.err.println("SELFTEST: Z:ring-cancel must answer " + one[2] + " for " + one[0] + ": " + one[1]);
                failures++;
            }
        }
        String[][] threads = {
            {"udp/src/qnetNativeImpl/kotlin/A.kt", "val worker = Worker.start(name = name)\n", "1"},
            {"tcp/src/appleLoopTimer/kotlin/A.kt", "// the timer's thread\nval worker = Worker.start()\n", "1"},
            {"udp/src/nativeMain/kotlin/A.kt", "pthread_create(at.ptr, null, body, null)\n", "1"},
            {"udp/src/nativeMain/kotlin/A.kt", "// drained: each pass is a turn (PollingDriver)\nval worker = Worker.start(name = name)\n", "0"},
            {"udp/src/nativeMain/kotlin/A.kt", "// drained: each pass is a turn\n// of the driver\nval worker = Worker.start(name = name)\n", "0"},
            {"udp/src/nativeMain/kotlin/A.kt", "val worker = Worker.start() // drained: one job for each check\n", "0"},
            {"io-loop/src/linuxMain/kotlin/A.kt", "val worker = Worker.start(name = name)\n", "0"},
            {"udp/src/nativeMain/kotlin/A.kt", "// Worker.start( is not called here\nimport platform.Foundation.NSThread\n", "0"},
        };
        for (String[] one : threads) {
            if (ruleUndrainedThread(one[0], one[1]).size() != Integer.parseInt(one[2])) {
                System.err.println("SELFTEST: Z:undrained-thread must answer " + one[2] + " for " + one[0] + ": " + one[1]);
                failures++;
            }
        }
        String prod = "tcp/src/commonMain/kotlin/A.kt";
        if (ruleOneImplementation("quic/src/commonMain/kotlin/A.kt", "import java.nio.channels.DatagramChannel\n").isEmpty()) {
            System.err.println("SELFTEST: U missed a DatagramChannel outside the engines");
            failures++;
        }
        // The QUIC module's own UDP I/O used to be seeded by its directory; the rule must find it by what the code calls, wherever it sits.
        for (String quicPath : new String[] {
            "quic-quiche/src/quicheMain/kotlin/com/ditchoom/quic/quiche/core/edge/A.kt",
            "quic-quiche/src/commonJvmMain/kotlin/com/ditchoom/quic/quiche/B.kt",
            "quic-quiche/src/linuxMain/kotlin/com/ditchoom/quic/quiche/core/udp/C.kt"}) {
            if (ruleOneImplementation(quicPath, "val c = DatagramChannel.open()\n").isEmpty()
                || ruleOneImplementation(quicPath, "import java.nio.channels.DatagramChannel\n").isEmpty()
                || ruleOneImplementation(quicPath, "val n = sendmsg(fd, msg, 0)\n").isEmpty()) {
                System.err.println("SELFTEST: U missed a platform UDP call in " + quicPath);
                failures++;
            }
        }
        if (!ruleOneImplementation("udp/src/commonJvmMain/kotlin/A.kt", "import java.nio.channels.DatagramChannel\n").isEmpty()) {
            System.err.println("SELFTEST: U flagged a DatagramChannel inside the udp engine");
            failures++;
        }
        if (ruleOneImplementation("quic/src/commonMain/kotlin/A.kt", "import java.nio.channels.SocketChannel\n").isEmpty()) {
            System.err.println("SELFTEST: U missed a SocketChannel outside the tcp engines");
            failures++;
        }
        if (ruleOneImplementation("tcp/src/jsMain/kotlin/A.kt", "val t = js(\"require('tls')\")\n").stream().noneMatch(f -> f.rule().equals("R"))
            || ruleOneImplementation("tcp/src/jsMain/kotlin/A.kt", "val t = nodeModule(\"tls\")\n").stream().anyMatch(f -> f.rule().equals("R"))
            || ruleOneImplementation("tcp/src/jsMain/kotlin/A.kt", "return require(name)\n").stream().anyMatch(f -> f.rule().equals("R"))) {
            System.err.println("SELFTEST: R missed a literal require('tls') in js source, or flagged nodeModule or a non-literal require(name)");
            failures++;
        }
        if (ruleCauseDropped(prod, "fun a(f: Failure) = if (f is End) f else End.PeerFinished\nfun b(f: Failure) = f as? End ?: IDLE\nval c = when (f) {\n    is End -> f\n    else -> End.Lost(LossKind.Other)\n}\n").size() != 3) {
            System.err.println("SELFTEST: rule CE misses an end that drops its failure");
            failures++;
        }
        if (!ruleCauseDropped(prod, "val a = f.asEnd()\nif (f is End) stop(f)\nval b = when (f) {\n    is End -> f\n    else -> f.asEnd()\n}\nfun c(why: Failure): End = if (why is End) why else why.asEnd()\n").isEmpty()) {
            System.err.println("SELFTEST: rule CE hits an end that has its failure");
            failures++;
        }
        // The four shapes the line rule missed (one function each), and the two right forms, which must stay accepted.
        for (String missed : List.of(
                "fun a(why: Failure): End = if (why !is End) End.Lost(LossKind.Other) else why\n",
                "fun b(why: Failure): End = (why as? End) ?: End.PeerFinished\n",
                "fun c(why: Failure): End =\n    when (why) {\n        is End -> why\n        is DeadlinePassed -> LinkFailures.idle\n        else -> End.Lost(LossKind.Other)\n    }\n",
                "fun d(why: Failure): End {\n    if (why is End) return why\n    return End.PeerFinished\n}\n")) {
            if (ruleCauseDropped(prod, missed).size() != 1) {
                System.err.println("SELFTEST: rule CE misses a shape: " + missed.strip());
                failures++;
            }
        }
        for (String right : List.of(
                "fun e(why: Failure): End = if (why is End) why else why.asEnd()\n",
                "fun f(why: Failure): End =\n    when (why) {\n        is End -> why\n        is DeadlinePassed -> LinkFailures.idle\n        else -> why.asEnd(LossKind.Other)\n    }\n",
                "fun g(): End = End.Lost(LossKind.Other)\nfun h(why: Failure): Boolean = why is End\n")) {
            if (!ruleCauseDropped(prod, right).isEmpty()) {
                System.err.println("SELFTEST: rule CE hits a right form: " + right.strip());
                failures++;
            }
        }
        for (String caught : List.of(
                "suspend fun a() {\n    val _ = runCatching { response.close() }\n}\n",
                "private suspend inline fun <T> b(work: suspend () -> T): T {\n    val ran = runCatching { work() }\n    return ran.getOrThrow()\n}\n",
                "suspend fun c() {\n    for (x in xs) {\n        runCatching { channel.send(x) }\n    }\n}\n")) {
            if (ruleRunCatchingSuspend(prod, caught).size() != 1) {
                System.err.println("SELFTEST: rule RC misses a runCatching in a suspend function: " + caught.strip());
                failures++;
            }
        }
        for (String fine : List.of(
                "fun a() {\n    val _ = runCatching { file.delete() }\n}\n",
                "suspend fun b() {\n    // cancellation-ok: inside NonCancellable\n    withContext(NonCancellable) { runCatching { close() } }\n}\n",
                "suspend fun c() {\n    withContext(NonCancellable) { runCatching { close() } } // cancellation-ok: it cannot be cancelled\n}\n",
                "suspend fun d() = Unit\nfun e() {\n    runCatching { f() }\n}\n")) {
            if (!ruleRunCatchingSuspend(prod, fine).isEmpty()) {
                System.err.println("SELFTEST: rule RC flags a right form: " + fine.strip());
                failures++;
            }
        }
        if (ruleBlockingWait(prod, "fun close() {\n    if (runBlocking { answer.await() } == Released) { kotlinx.coroutines.runBlocking(ctx) { ended.await() } }\n}\n").size() != 2) {
            System.err.println("SELFTEST: rule BW misses a blocking wait");
            failures++;
        }
        if (ruleMainDelivery(prod, "import android.net.DnsResolver\nval h = Handler(Looper.getMainLooper())\nwithContext(Dispatchers.Main) { }\n"
            + "context.registerReceiver(receiver, filter)\nmanager.addThermalStatusListener(context.mainExecutor, l)\n").size() != 5) {
            System.err.println("SELFTEST: rule ML misses an answer on the main thread");
            failures++;
        }
        for (String missed : List.of(
                "val s = MainScope()\n",
                "import kotlinx.coroutines.MainScope as Ui\n",
                "import kotlinx.coroutines.Dispatchers as D\nval s = CoroutineScope(D.Main)\n",
                "import kotlinx.coroutines.Dispatchers.Main\n",
                "context.bindService(intent, connection, Context.BIND_AUTO_CREATE)\n",
                "manager.registerDefaultNetworkCallback(callback, handler)\n",
                "manager.registerNetworkCallback(\n    request,\n    callback(1, 2),\n    Handler(thread.looper),\n)\n",
                "manager.requestNetwork(request, callback, handler)\n",
                "manager.requestNetwork(request, callback, handler, 500)\n",
                "telephony.listen(object : PhoneStateListener() {}, 32)\n",
                "activity.runOnUiThread { }\n")) {
            if (ruleMainDelivery(prod, missed).size() != 1) {
                System.err.println("SELFTEST: rule ML misses a shape: " + missed.strip());
                failures++;
            }
        }
        for (String right : List.of(
                "import kotlinx.coroutines.Dispatchers as D\nval s = CoroutineScope(D.IO)\n",
                "context.bindService(intent, Context.BIND_AUTO_CREATE, executor, connection)\n",
                "manager.registerNetworkCallback(request, callback(1, 2))\nmanager.requestNetwork(request, callback, 500)\n",
                "server.listen(port)\n",
                "override fun registerDefaultNetworkCallback(callback: Callback, handler: Handler) = Unit\n")) {
            if (!ruleMainDelivery(prod, right).isEmpty()) {
                System.err.println("SELFTEST: rule ML hits an answer that comes elsewhere: " + right.strip());
                failures++;
            }
        }
        if (!ruleMainDelivery(prod, "// DnsResolver\nval t = Looper.getMainLooper().thread\nval u = Looper\n    .getMainLooper()\n    ?.thread\n"
            + "context.registerReceiver(null, filter)\nmanager.registerDefaultNetworkCallback(callback)\nval p = HandlerPool()\n").isEmpty()) {
            System.err.println("SELFTEST: rule ML hits a question about the main thread, or an answer that comes elsewhere");
            failures++;
        }
        if (ruleKindCompared(prod, "if (kind == FailureKind.noConnection) a()\nif (k !== FailureKind.busy(wait)) b()\nif (FailureKind.busy(w) == k) c()\nif (FailureKind.declined in said) d()\n").size() != 4) {
            System.err.println("SELFTEST: rule KE misses a kind compared with a value");
            failures++;
        }
        if (ruleKindCompared(prod, "when (kind) {\n    FailureKind.offline -> a()\n    FailureKind.tooSlow,\n    FailureKind.busy,\n    -> b()\n    else -> c()\n}\nif (kind ==\n    FailureKind.stopped\n) d()\nkind.equals(FailureKind.declined)\nkind in setOf(FailureKind.offline)\nif (FailureKind.busy(Wait.AtLeast(t)) == kind) e()\n").size() != 6) {
            System.err.println("SELFTEST: rule KE misses a kind matched with a value in a `when`, in a wrapped condition, with equals or in a set");
            failures++;
        }
        if (!ruleKindCompared(prod, "val k = when (n) {\n    1 -> FailureKind.offline\n    in 10..19 -> FailureKind.declined\n    2, 3 -> FailureKind.busy(wait)\n    in 4..9 -> FailureKind.stopped\n    !in KNOWN -> FailureKind.tooSlow\n    else -> FailureKind.unexpected\n}\nfun f(): FailureKind =\n    FailureKind.declined\n").isEmpty()) {
            System.err.println("SELFTEST: rule KE hits a kind that a `when` gives");
            failures++;
        }
        if (!ruleKindCompared(prod, "if (kind is FailureKind.NoConnection) FailureKind.declined else FailureKind.busy\nval kind get() = FailureKind.noConnection\n// kind == FailureKind.busy\n").isEmpty()) {
            System.err.println("SELFTEST: rule KE hits a kind asked with `is`, or given");
            failures++;
        }
        if (!ruleBlockingWait(prod, "// runBlocking { }\nval s = \"runBlocking { }\"\nfun f() = x.runBlockingWork { }\n").isEmpty()) {
            System.err.println("SELFTEST: rule BW hits a comment, a string or another name");
            failures++;
        }
        if (ruleNonCancellable(prod, "suspend fun g() {\n    withContext(NonCancellable) { done.await() }\n}\n").size() != 1) {
            System.err.println("SELFTEST: N missed an unbounded wait in an uncancellable block");
            failures++;
        }
        if (ruleNonCancellable(prod, "suspend fun g() {\n    withContext(NonCancellable + Dispatchers.IO) {\n        if (x) { y() }\n    }\n}\n").size() != 1) {
            System.err.println("SELFTEST: N missed a NonCancellable joined to a dispatcher, or stopped at a nested brace");
            failures++;
        }
        if (!ruleNonCancellable(prod, "suspend fun g(how: Shutdown.Graceful) {\n    withContext(NonCancellable) { close(how) }\n}\n").isEmpty()) {
            System.err.println("SELFTEST: N flagged a block in a function that keeps the shutdown limit");
            failures++;
        }
        if (!ruleNonCancellable(prod, "suspend fun g() {\n    withContext(NonCancellable) { closeAtBlockEnd(why) }\n}\n").isEmpty()) {
            System.err.println("SELFTEST: N flagged a block's end, which the close linger bounds");
            failures++;
        }
        if (!ruleNonCancellable(prod, "suspend fun g() {\n    // withContext(NonCancellable) { done.await() }\n}\nsuspend fun h() = withContext(NonCancellable) { 1 }\nfun bounded() = withTimeoutOrNull(1) { 2 }\n").stream().allMatch(x -> x.line() == 4)) {
            System.err.println("SELFTEST: N read a comment, or took another function's bound");
            failures++;
        }
        if (ruleFoldReturn(prod, "suspend inline fun f(): Outcome<R> {\n    val h = open().fold({ it }, { return Outcome.failed(it) })\n    try { return h.block() } finally { close() }\n}\n").size() != 1) {
            System.err.println("SELFTEST: X missed a folded suspend answer with a return, held across a try");
            failures++;
        }
        if (ruleFoldReturn(prod, "suspend fun f(): Outcome<R> {\n    while (true) {\n        val r = hop.send(q)\n            .orReturn { return Outcome.failed(it) }\n    }\n}\n").size() != 1) {
            System.err.println("SELFTEST: X missed an orReturn on the next line, held across a loop");
            failures++;
        }
        if (!ruleFoldReturn(prod, "suspend fun f(): Outcome<R> {\n    val h = open().fold({ it }, { return Outcome.failed(it) })\n    return Outcome.ok(h)\n}\nfun g() {\n    // val h = open().fold({ it }, { return x })\n    try { } finally { }\n}\n").isEmpty()) {
            System.err.println("SELFTEST: X flagged a fold with no try or loop after it, or read a comment, or took the next function's try");
            failures++;
        }
        String model = "tcp/src/jvmTest/kotlin/ALincheckTest.kt";
        if (!inModelScope(model) || !inModelScope("src/jvmTest/kotlin/ALincheckTest.kt") || inModelScope("tcp/src/jvmTest/kotlin/ATest.kt")) {
            System.err.println("SELFTEST: LC looks at the wrong files");
            failures++;
        }
        for (String bad : List.of("BufferFactory.Default.allocate(8.bytes)", "FixtureBuffers.allocate(1.bytes)", "BufferPool(ThreadingMode.MultiThreaded,\n    maxPoolSize = 1)")) {
            if (ruleModelMemory(model, "val a = " + bad + "\n").size() != 1) {
                System.err.println("SELFTEST: LC missed a direct buffer in a model: " + bad);
                failures++;
            }
        }
        if (!ruleModelMemory(model, "import com.ditchoom.testshared.FixtureBuffers\n// BufferFactory.Default\nval a = BufferFactory.managed().allocate(8.bytes)\nval p = BufferPool(ThreadingMode.MultiThreaded, factory = BufferFactory.managed())\n").isEmpty()) {
            System.err.println("SELFTEST: LC flagged heap buffers, an import or a comment");
            failures++;
        }
        String t = "tcp/src/commonTest/kotlin/B.kt";
        if (ruleSilentSkip(t, "fun t() {\n    if (isWindowsJvm()) return\n}\n").isEmpty()) {
            System.err.println("SELFTEST: S missed an early return per platform");
            failures++;
        }
        if (ruleSilentSkip(t, "fun t() {\n    if (isWindowsJvm()) {\n        return\n    }\n}\n").isEmpty()) {
            System.err.println("SELFTEST: S missed a braced early return per platform");
            failures++;
        }
        for (String wait : List.of("fun t() { Thread.sleep(100) }", "fun t() = runTestNoTimeSkipping { }", "fun t() { latch.await(5, TimeUnit.SECONDS) }",
            "fun t() = runBlocking { delay(50.milliseconds) }")) {
            if (ruleRealTimeWait(t, wait + "\n").isEmpty()) {
                System.err.println("SELFTEST: RT missed a real-clock wait: " + wait);
                failures++;
            }
        }
        for (String virtual : List.of("fun t() = recordedTest { delay(50.milliseconds) }", "val d = StandardTestDispatcher()\nfun t() = d.run { delay(5) }",
            "fun t() {\n    val s = FaultSchedule {\n        delay(20.milliseconds, jitter = 5.milliseconds)\n    }\n}", "fun t() { link.impair(End.Server) { delay(probability = 1.0, by = 25.milliseconds) } }")) {
            if (!ruleRealTimeWait(t, virtual + "\n").isEmpty()) {
                System.err.println("SELFTEST: RT flagged virtual time or a fault schedule's step: " + virtual);
                failures++;
            }
        }
        if (ruleRealTimeWait(t, "fun t() = runBlocking {\n    val s = FaultSchedule { dropEvery(4) }\n    delay(5)\n}\n").size() != 1) {
            System.err.println("SELFTEST: RT missed a wait after a fault schedule");
            failures++;
        }
        if (!ruleRealTimeWait(t, "fun t() = runTest { delay(50.milliseconds) }\n").isEmpty()
            || !ruleRealTimeWait(t, "// Thread.sleep(5)\nval s = \"delay(1)\"\nfun t() = clock.delay(1)\n").isEmpty()) {
            System.err.println("SELFTEST: RT flagged a virtual-time delay, a comment, a string or a method delay");
            failures++;
        }
        // The planted rigs: each takes the system's clock without saying so, in a way a compiler does not refuse.
        for (String rig : List.of("private val loops = LoopSet(1, clock = MonotonicClock, stack = testNetStack)", "val deadline = ConnectDeadline.after(1.seconds, Clocks.System)",
            "suspend fun rig(clock: LoopClock = MonotonicClock) = Unit", "val rig = Rig(System::nanoTime)", "val mark = TimeSource.Monotonic.markNow()",
            "val client = connectCore(held, port, loops = Loops.Shared)", "private val realClock = RealClock(RealTime.LoopbackSocket)")) {
            if (ruleTestClock(t, rig + "\n").size() != 1) {
                System.err.println("SELFTEST: TC missed a rig on the system's clock: " + rig);
                failures++;
            }
        }
        if (!ruleTestClock(t, "import com.ditchoom.io.MonotonicClock\n// Clocks.System\nval s = \"System.nanoTime\"\nval loops = LoopSet(1, clock = held, stack = testNetStack)\nval at = clock.now()\n").isEmpty()
            || !ruleTestClock("quic-quiche/src/quicheTest/kotlin/com/ditchoom/quic/quiche/core/testing/RealClock.kt", "val c = Clocks.System\n").isEmpty()) {
            System.err.println("SELFTEST: TC flagged an import, a comment, a string, a held clock or the door itself");
            failures++;
        }
        for (String quiet : List.of("    private val clock: LoopClock = MonotonicClock,", "    clocks: Clocks = Clocks.System,", "    timer: FeedTimer = FeedTimer.OnClock(clock = MonotonicClock),",
            "    clock: LoopClock = LoopClock.System,")) {
            if (ruleDefaultClock(prod, quiet + "\n").size() != 1) {
                System.err.println("SELFTEST: DC missed a default that hides the system's clock: " + quiet);
                failures++;
            }
        }
        if (!ruleDefaultClock(prod, "    private val clock: LoopClock,\n    clocks = Clocks.System,\n    ProcessEndHook { handOnAll(Clocks.System) }\n").isEmpty()) {
            System.err.println("SELFTEST: DC flagged a clock that is passed");
            failures++;
        }
        if (!inRealTimeScope("tcp/src/jvmTest/kotlin/A.kt") || !inRealTimeScope("quic-quiche/src/coreDeviceTest/kotlin/A.kt") || inRealTimeScope("tcp/src/commonMain/kotlin/A.kt")) {
            System.err.println("SELFTEST: RT scope is not the test source sets");
            failures++;
        }
        if (ruleSilentSkip(t, "expect val serverCloseEndsAccepted: Boolean\n").isEmpty()) {
            System.err.println("SELFTEST: S missed an expect test switch");
            failures++;
        }
        if (!ruleSilentSkip(t, "fun t() {\n    if (isWindowsJvm()) {\n        recordSkip(x)\n        return\n    }\n}\n").isEmpty()) {
            System.err.println("SELFTEST: S flagged a typed skip");
            failures++;
        }
        if (!ruleSilentSkip(t, "fun t() {\n    if (!tcpAvailable()) return\n}\n").isEmpty()) {
            System.err.println("SELFTEST: S flagged the browser-has-no-TCP exemption");
            failures++;
        }
        if (ruleStrict(prod, "val x: String? = null\nfun f() { synchronized(a) { } }\n").size() < 2) {
            System.err.println("SELFTEST: Z missed a nullable or a lock");
            failures++;
        }
        for (String bare : List.of("fun f(x: Int) { require(x > 0) }", "fun f(): Nothing = throw IllegalStateException()", "fun f(): Nothing = throw java.lang.RuntimeException(cause)",
            "fun f(): Nothing = error(\"x\")", "fun f(x: Int) { check(x > 0) }")) {
            if (ruleStrict(prod, bare + "\n").isEmpty()) {
                System.err.println("SELFTEST: Z missed a bare exception: " + bare);
                failures++;
            }
        }
        if (!ruleStrict(prod, "class StreamClosed(val id: Long) : Exception()\nfun f(): Nothing = throw StreamClosed(1)\nfun check(x: Int) = x\nfun g() = a.check(1)\n").isEmpty()) {
            System.err.println("SELFTEST: Z flagged a named project exception, a declaration or a method call");
            failures++;
        }
        if (!ruleStrict(prod, "override fun equals(other: Any?): Boolean = true\n").isEmpty()) {
            System.err.println("SELFTEST: Z flagged equals(other: Any?)");
            failures++;
        }
        List<String> stringCtors = List.of(
            "class Failed(message: String, cause: Throwable? = null) : SocketException(message, cause)\n",
            "class Failed(val fault: Fault) : Exception(\"\") {\n    constructor(message: String) : this(Fault.Text(message))\n}\n",
            "class Failed(\n    val detail: String,\n) : IllegalStateException(detail)\n");
        for (String planted : stringCtors) {
            if (ruleStringExceptionCtor("planted.kt", planted).isEmpty()) {
                System.err.println("SELFTEST: Z:string-exception-ctor missed " + planted);
                failures++;
            }
        }
        List<String> typedCtors = List.of(
            "class Failed(val fault: Fault, cause: Throwable? = null) : SocketException(cause)\n",
            "internal class Hidden(message: String) : Exception(message)\n",
            "class Dialed(val host: String) : Exception(\"\")\n",
            "data class Fault(val detail: String) : Reason\n",
            "class Failed private constructor(message: String) : Exception(message)\n");
        for (String clean : typedCtors) {
            if (!ruleStringExceptionCtor("clean.kt", clean).isEmpty()) {
                System.err.println("SELFTEST: Z:string-exception-ctor flagged " + clean);
                failures++;
            }
        }
        return failures;
    }

    static String pieceOf(Path file) {
        Path at = file;
        while (at.getParent() != null && !at.getParent().getFileName().toString().equals("core")) at = at.getParent();
        return at.getParent() == null || at.equals(file) ? "" : at.getFileName().toString();
    }

    static List<Finding> check(String name, String piece, String source) {
        return check(name, piece, source, Set.of());
    }

    /** The seven defaults, line by line; `skip` names rules a caller replaces with a stronger one. */
    static List<Finding> check(String name, String piece, String source, Set<String> skip) {
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        List<Finding> findings = new ArrayList<>();
        for (int i = 0; i < code.length; i++) {
            String line = code[i];
            for (Rule rule : LINE_RULES) {
                if (rule.exemptPieces().contains(piece) || skip.contains(rule.name())) continue;
                // `Any?` as a type argument is the top type a contravariant value is declared at (one `Reconnect<Any?>`
                // fits every code type), not a nullable value. `equals(other: Any?)` is the signature Any fixes for an override; `held`/`value` of :outcome's Outcome are its one untyped slot.
                String seen = rule.name().equals("nullable") ? line.replace("<Any?>", "<Any>").replace("fun equals(other: Any?)", "fun equals(other: Any)").replace("internal val held: Any?", "internal val held: Any").replace("internal val value: Any?", "internal val value: Any") : line;
                if (rule.pattern().matcher(seen).find()) findings.add(new Finding(name, i + 1, rule.name(), raw[i]));
            }
            if (BYTE_ARRAY.matcher(line).find() && !boundaryAbove(raw, i)) {
                findings.add(new Finding(name, i + 1, "byte-array", raw[i]));
            }
        }
        Matcher init = INIT_BLOCK.matcher(String.join("\n", code));
        String all = String.join("\n", code);
        while (init.find()) {
            int open = init.end() - 1;
            int close = matchingBrace(all, open);
            String body = all.substring(open, close);
            Matcher start = THREAD_START.matcher(body);
            if (start.find()) {
                int line = lineOf(all, open + start.start());
                findings.add(new Finding(name, line, "thread-in-initializer", raw[line - 1]));
            }
        }
        findings.addAll(literalExceptions(name, raw, all));
        findings.addAll(laneOnlyLoads(name, raw, code));
        return findings;
    }

    static final Pattern RUNTIME_LOAD = Pattern.compile("\\b(loadNetShim|loadQuicheApi|CinteropNetShim|CinteropQuicheApi)\\b(?!\\s*[:\\w])");
    static final Pattern LANE_RECEIVER = Pattern.compile("\\b(SetupLaneProof|OnSetupLane)\\.\\w+\\s*[(:]");
    static final Pattern LANE_PROOF_MADE = Pattern.compile(":\\s*SetupLaneProof\\s*\\(|\\bSetupLaneProof\\s*\\(\\s*\\)");

    /**
     * lane-only-load: what loads the process's native stack or quiche library is reached only from a declaration whose
     * receiver is the setup lane's proof (the declaration on the line or the two before it), and only the lane's own
     * class makes that proof, so no caller's thread, a main thread among them, can load either.
     */
    static List<Finding> laneOnlyLoads(String name, String[] raw, String[] code) {
        List<Finding> findings = new ArrayList<>();
        boolean laneFile = name.endsWith("SetupLane.kt");
        for (int i = 0; i < code.length; i++) {
            if (code[i].strip().startsWith("import ")) continue;
            if (RUNTIME_LOAD.matcher(code[i]).find()) {
                boolean onLane = false;
                for (int k = Math.max(0, i - 2); k <= i; k++) onLane |= LANE_RECEIVER.matcher(code[k]).find();
                if (!onLane) findings.add(new Finding(name, i + 1, "lane-only-load", raw[i]));
            }
            if (!laneFile && LANE_PROOF_MADE.matcher(code[i]).find()) findings.add(new Finding(name, i + 1, "lane-only-load", raw[i]));
        }
        return findings;
    }

    static final Pattern EXCEPTION_CALL = Pattern.compile("\\b\\w*(Exception|Error)\\s*\\(");
    static final Pattern MESSAGE_ASSIGN = Pattern.compile("\\bmessage\\s*=(?!=)|\\boverride\\s+val\\s+message\\b");
    static final Pattern MESSAGE_READ = Pattern.compile("\\.message\\b");

    /**
     * An exception's meaning lives in its type. Strings are stripped to `""`, so a literal or template argument
     * of an exception or error constructor, a message assigned from one, and any `.message` read are visible here.
     */
    static List<Finding> literalExceptions(String name, String[] raw, String all) {
        List<Finding> findings = new ArrayList<>();
        Matcher call = EXCEPTION_CALL.matcher(all);
        while (call.find()) {
            int open = call.end() - 1;
            int close = matchingParen(all, open);
            if (all.substring(open, close).contains("\"\"")) {
                int line = lineOf(all, call.start());
                findings.add(new Finding(name, line, "message-exception-literal", raw[line - 1]));
            }
        }
        String[] lines = all.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher assign = MESSAGE_ASSIGN.matcher(lines[i]);
            if (assign.find()) {
                String tail = lines[i].substring(assign.start()) + (i + 1 < lines.length ? lines[i + 1] : "");
                if (tail.contains("\"\"")) findings.add(new Finding(name, i + 1, "message-exception-literal", raw[i]));
            }
            if (MESSAGE_READ.matcher(lines[i]).find()) {
                findings.add(new Finding(name, i + 1, "message-exception-literal", raw[i]));
            }
        }
        return findings;
    }

    static int matchingParen(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            if (c == ')' && --depth == 0) return i;
        }
        return text.length();
    }

    static boolean boundaryAbove(String[] raw, int index) {
        for (int i = index; i >= Math.max(0, index - 3); i--) if (raw[i].contains(BOUNDARY)) return true;
        return false;
    }

    static int matchingBrace(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return i;
        }
        return text.length();
    }

    static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) if (text.charAt(i) == '\n') line++;
        return line;
    }

    /** Comments become blanks and string contents become nothing; line breaks are kept so line numbers hold. */
    static String strip(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            char next = i + 1 < n ? source.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                while (i < n && source.charAt(i) != '\n') i++;
            } else if (c == '/' && next == '*') {
                i += 2;
                while (i < n && !(source.charAt(i) == '*' && i + 1 < n && source.charAt(i + 1) == '/')) {
                    if (source.charAt(i) == '\n') out.append('\n');
                    i++;
                }
                i += 2;
            } else if (c == '"' && source.startsWith("\"\"\"", i)) {
                out.append("\"\"");
                i += 3;
                while (i < n && !source.startsWith("\"\"\"", i)) {
                    if (source.charAt(i) == '\n') out.append('\n');
                    i++;
                }
                i += 3;
            } else if (c == '"') {
                out.append("\"\"");
                i++;
                while (i < n && source.charAt(i) != '"' && source.charAt(i) != '\n') {
                    if (source.charAt(i) == '\\') i++;
                    i++;
                }
                // An unterminated string (a template's nested quote) stops at its line's end: the line break stays, so line numbers hold.
                if (i < n && source.charAt(i) == '"') i++;
            } else if (c == '\'' && i + 2 < n && (source.charAt(i + 2) == '\'' || source.charAt(i + 1) == '\\')) {
                out.append("' '");
                i += source.charAt(i + 1) == '\\' ? 4 : 3;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }


    // ------------------------------------------------------------------------------------------------------------
    // The composition rules (`--rules=all`). Each rule is one static method over a parsed file; findings carry the
    // rule's letter. The two scanner additions: `collect` (declared names, first pass over every file) and
    // `walkFrames` (a brace walk that labels each `{` as a class body or something else).
    // ------------------------------------------------------------------------------------------------------------

    record Source(String path, String text) {}

    /** A `{ ... }` region. A class body is one whose header's last declaration keyword is class, object or interface. */
    static final class Frame {
        int open;
        int close;
        boolean classBody;
        int kwOffset = -1;
        ClassDecl decl;
    }

    record Decl(String kw, int offset, Frame frame) {}

    static final class ClassDecl {
        String kind;
        String name;
        int kwOffset;
        String params;
        boolean sealed;
        boolean privateSealed;
        boolean isEnum;
        List<String> supers = new ArrayList<>();
        Frame frame;
    }

    static final class Parsed {
        String path;
        String pkg;
        String base;
        String[] raw;
        String code;
        int[] lineStart;
        boolean[] inParens;
        List<Frame> frames = new ArrayList<>();
        List<Decl> decls = new ArrayList<>();
        List<ClassDecl> classes = new ArrayList<>();

        int lineAt(int offset) {
            int lo = 0;
            int hi = lineStart.length - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (lineStart[mid] <= offset) lo = mid;
                else hi = mid - 1;
            }
            return lo + 1;
        }

        String lineText(int line) {
            return code.split("\n", -1)[line - 1];
        }

        Frame frameAt(int offset) {
            Frame best = null;
            for (Frame f : frames) if (f.open < offset && offset < f.close) best = f;
            return best;
        }
    }

    /** Names gathered over every file before any rule runs. */
    static final class Names {
        final Set<String> enumEntries = new HashSet<>(EXTERNAL_ENUM_ENTRIES);
        final Set<String> valueClasses = new HashSet<>(QUICHE_VALUE_TYPES);
        final Set<String> sealed = new HashSet<>();
        final Set<String> privateSealed = new HashSet<>();
        final Set<String> phaseVariants = new HashSet<>();
        final Set<String> openTypes = new HashSet<>();
        /** `@SingleOwner` types, each to the one file (`pkg/File.kt`) that may hold it mutably. */
        final Map<String, String> singleOwners = new HashMap<>();
    }

    /** Core packages and the packages each may import (section 2). `observe` is importable by every package. */
    static final Map<String, Set<String>> ADJACENCY = new LinkedHashMap<>();

    static {
        ADJACENCY.put("time", Set.of());
        ADJACENCY.put("observe", Set.of());
        ADJACENCY.put("udp", Set.of());
        ADJACENCY.put("ready", Set.of("time"));
        ADJACENCY.put("life", Set.of("udp", "time"));
        ADJACENCY.put("sched", Set.of("life", "udp", "ready", "time"));
        ADJACENCY.put("stream", Set.of("life"));
        ADJACENCY.put("path", Set.of("life", "udp", "time"));
        ADJACENCY.put("conn", Set.of("stream", "path", "life", "sched", "udp", "time"));
        ADJACENCY.put("demux", Set.of("conn", "life", "sched", "udp", "time"));
        ADJACENCY.put("loop", Set.of("demux", "conn", "life", "sched", "ready", "udp", "time"));
        ADJACENCY.put("edge", Set.copyOf(List.of("time", "observe", "udp", "ready", "life", "sched", "stream",
            "path", "conn", "demux", "loop", "edge")));
    }

    /** The complete allowlist of non-sealed interfaces and open or abstract classes (section 4.3). QuicheApi lives outside core. */
    static final Map<String, String> SEAMS = new LinkedHashMap<>();

    static {
        SEAMS.put("QuicheApi", "");
        SEAMS.put("LoopClock", "time");
        SEAMS.put("EndpointLinks", "udp");
        // The edges of a client's path machine, which knows no quiche, no socket and no connection: what it reads, who does what it says, and whose it is.
        SEAMS.put("PathFacts", "path");
        SEAMS.put("PathHands", "path");
        SEAMS.put("PathHome", "path");
        SEAMS.put("SetupLaneProof", "ready");
        SEAMS.put("LoopWork", "sched");
        SEAMS.put("ConnWork", "conn");
        // Work handed again and again: both its ways out of the queue clear its flag before the subclass runs.
        SEAMS.put("HandedOnceWork", "conn");
        SEAMS.put("Waiter", "stream");
        SEAMS.put("BatchWaiter", "conn");
        SEAMS.put("ConnSink", "conn");
        // A client's network feed acts on its connection through this, so a test can drive the feed alone.
        SEAMS.put("FeedTarget", "edge");
        // The feed's clock, which a test drives on virtual time.
        SEAMS.put("FeedTimer", "edge");
        // Who has a stream's read buffer: its moves, which a test drives in a chosen order and under a model checker.
        SEAMS.put("ReadHoldCell", "edge");
        // A stream's send queue of chunks, which the outbox extends and a model checker drives with model chunks.
        SEAMS.put("SendChunks", "edge");
        // The same queue as the sender encodes values into it, which a model checker drives with model chunks.
        SEAMS.put("ValueChunks", "edge");
        // A queued chunk, copy memory or sealed whole: the loop reads each through the same calls, never asking which it is; the
        // sender's open chunk is the one it may join, or none.
        SEAMS.put("SendChunk", "edge");
        SEAMS.put("OpenChunk", "edge");
        // What a stream's receive inbox takes from its connection, which a test drives in a forced order.
        SEAMS.put("InboxHost", "edge");
        // A stream's send queue as the stream and its sender gate use it, and what a queue takes from its connection: a
        // second, test-only queue runs the same contract suite.
        SEAMS.put("SendOutbox", "edge");
        SEAMS.put("OutboxHost", "edge");
        // Where a placed stream's steps should run, which a model checker drives with a steer that wants a move every step.
        // The slots of the process's idle read buffers, which a test drives with a pause between a thread's load and its swap.
        SEAMS.put("IdleCells", "edge");
        // A factory that counts what its buffers are for, which only a test's counting factory is: the connection takes its send chunks from it.
        SEAMS.put("PurposeFactory", "edge");
        // What a stream's one user inside its connection is told, and where it takes the bytes: a live stream, or what the end kept.
        SEAMS.put("StreamSink", "stream");
        SEAMS.put("StreamBytes", "stream");
        // The connection's coroutine steps as its turn runs them: the edge's lane, which the stream layer does not know.
        SEAMS.put("RunsInside", "stream");
        // What that lane takes from its connection, which a test drives in a forced order and under a model checker.
        SEAMS.put("LaneHost", "edge");
        // What a stream's link takes from its connection, which a model checker drives.
        SEAMS.put("LinkHost", "edge");
        // The loop's next pass, which the edge's lane asks for and a test gives.
        SEAMS.put("NextPass", "sched");
        // A protocol's frame reader over a stream's bytes: each protocol has its own.
        SEAMS.put("FrameReader", "edge");
        SEAMS.put("Steer", "sched");
        // What a stream's seat tells of its handler: the connection's trail in production, a list in the steer's tests.
        SEAMS.put("SeatReport", "sched");
        // Where the seats of a connection's streams write their handlers' moves and holds: the connection's trail (one for all its streams), nothing in the seat's tests.
        SEAMS.put("SeatLog", "sched");
        // Whether the line of connections waiting for an accept has a place, which the demux asks and the edge knows; a test's rig has no line.
        SEAMS.put("AcceptRoom", "demux");
    }

    /** Value classes that live outside core (QuicheHandles.kt, StreamRecvStep.kt, DeadlineQueue.kt). */
    static final Set<String> QUICHE_VALUE_TYPES = Set.of("QuicheConfig", "QuicheConn", "QuicheRecvInfo",
        "QuicheSendInfo", "QuicheStreamIter", "NextDue", "NextStream", "StreamRecvStep");

    /** Entries of enums declared outside core (`QuicRole`, `LinkClass`), so `QuicRole.Client ->` is not an object compared by equals. */
    static final Set<String> EXTERNAL_ENUM_ENTRIES = Set.of("Client", "Server", "Ethernet", "Wifi", "Cellular", "Satellite", "Unknown",
        // SocketRefusal (NetShim.kt): qnet's errno codes.
        "EAgain", "EMsgSize", "ENetUnreach", "EHostUnreach", "EConnRefused", "ENoBufs", "EAcces", "EBadF", "EIo",
        "EAddrInUse", "EAddrNotAvail", "EAfNoSupport", "ENoMem", "EInval", "ENoProtoOpt", "ENoSys", "EPerm", "EPipe", "EUnpinnable", "EPinRefused", "EMFile", "ENFile",
        "Unmapped",
        // UdpBatching (:quic-quiche).
        "Newest", "PublicCallsOnly", "WithoutSegments", "OneDatagramPerCall",
        // LowestOwnId, OwnIdRoom (OwnIdFacts.kt): quiche's own-id facts.
        "Carrying", "NotCarrying", "Open", "Full",
        // SleepPlan, WakeCause, WriteInterest, SelectedKeys (:io-loop): the shared loop's answers.
        // PeerFamily (:io).
        "V4", "V6",
        "Await", "Skip", "Readable", "Writable", "Woken", "Deadline", "None", "Wanted", "Alone", "ByConsumer", "BySet");

    /** `when` over an open platform type (Throwable, IOException) may keep its `else`. */
    static final List<String> OPEN_WHEN_FILES = List.of("udp/*Errors.kt", "edge/Failures.kt", "life/Tiers.kt");

    /** Files that may carry an intrusive `@Link` var, written by their queue. */
    static final List<String> LINK_FILES = List.of("sched/WorkInbox.kt", "sched/LoopPort.kt", "sched/CallerLanes.kt");

    static final List<String> WIRING_FILES = List.of("Turn.kt", "Compose.kt", "Slots.kt", "Rules.kt");

    /** Where a `catch` may sit: the three containment sites, the platform mapping in `udp`, and the JVM's refusal of a loop thread. */
    static final List<String> CATCH_SITES = List.of("edge/OpGuard.kt", "conn/Turn.kt", "loop/Loop.kt", "udp/*", "loop/LoopThread.jvm.kt", "observe/AndroidRuntime.android.kt");

    static final List<String> OWNERSHIP_KINDS = List.of("@Confined", "@LoopOnly", "@Published", "@Queue", "@Pool", "@CallerSide");

    /** Quiche function (regex alternatives) to the only files allowed to call it (section 3). `pkg/BasePrefix`. */
    static final Map<String, List<String>> QUICHE_OWNERS = new LinkedHashMap<>();

    static {
        QUICHE_OWNERS.put("connRecv", List.of("conn/Ingress"));
        QUICHE_OWNERS.put("connSend|connSendFrom|sendInfoAtNanos|sendInfoFromAddr|sendInfoFromAddrLen|sendInfoToAddr|sendInfoToAddrLen",
            List.of("conn/Egress"));
        QUICHE_OWNERS.put("connLossEvidence|connRecvGaps", List.of("conn/AckHold", "conn/AckCadence"));
        QUICHE_OWNERS.put("connTimeout|connOnTimeout", List.of("conn/ConnTimer"));
        QUICHE_OWNERS.put("connIsEstablished|connIsHandshakeConfirmed|connSetHandshakePtoCeiling|connHandshakePtoCeilingHeld|connApplicationProto|configSetInitialRtt",
            List.of("conn/Handshake"));
        QUICHE_OWNERS.put("connClose|connIsClosed|connIsDraining|connIsTimedOut|connPeerError|connLocalError", List.of("life/ConnLife"));
        QUICHE_OWNERS.put("connStreamDataUnacknowledged", List.of("life/Linger", "life/ConnLife", "stream/StreamIo"));
        QUICHE_OWNERS.put("connFree|recvInfoFree|sendInfoFree", List.of("conn/Release"));
        QUICHE_OWNERS.put("connReadable|connWritable|streamIterFree|streamIterNext|streamIterNextId|connPeerStreamsLeftBidi|connPeerStreamsLeftUni",
            List.of("stream/StreamTable"));
        QUICHE_OWNERS.put("configSetInitialMaxData|configSetInitialMaxStreamDataBidiLocal|configSetInitialMaxStreamDataBidiRemote"
            + "|configSetInitialMaxStreamDataUni|configSetInitialMaxStreamsBidi|configSetInitialMaxStreamsUni"
            + "|configSetMaxConnectionWindow|configSetMaxStreamWindow", List.of("stream/FlowWindows"));
        QUICHE_OWNERS.put("connStreamSend|connStreamRecvStep|connStreamShutdown|connStreamPriority|connStreamCapacity|connStreamSendCount", List.of("stream/StreamIo"));
        QUICHE_OWNERS.put("connProbePath|connMigrate|connMigrateSource|connNewScid|connRetireDcid|connRequeuePath|connPathEventNext|connPathStats"
            + "|connActivePathProbes|connAckedBytes|connPathAnswers|recvInfoNew|sendInfoNew", List.of("path/Paths"));
        QUICHE_OWNERS.put("connSetSession|connSession|connIsResumed|connIsInEarlyData|connEarlyDataReason", List.of("conn/Resumption"));
        QUICHE_OWNERS.put("connSetToken|connTakeNewToken", List.of("conn/Resumption", "conn/TokenKeeping"));
        QUICHE_OWNERS.put("connSendNewToken|connSetPeerAddressValidated", List.of("demux/Stateless"));
        QUICHE_OWNERS.put("connDgramSend|connDgramRecv|connDgramRecvStep|connDgramMaxWritableBytes|hasReadableDgram", List.of("conn/Datagrams"));
        QUICHE_OWNERS.put("connSendAckEliciting", List.of("conn/KeepAlive", "path/PathsClient"));
        QUICHE_OWNERS.put("headerInfo", List.of("demux/Demux"));
        QUICHE_OWNERS.put("accept", List.of("demux/Admission"));
        QUICHE_OWNERS.put("negotiateVersion", List.of("demux/Stateless"));
        QUICHE_OWNERS.put("retry", List.of("demux/Stateless"));
        QUICHE_OWNERS.put("refuse", List.of("demux/Stateless"));
    }

    static final Set<String> GENERIC_QUICHE_NAMES = Set.of("accept", "retry", "refuse");

    static final Pattern CORE_REF = Pattern.compile("com\\.ditchoom\\.quic\\.quiche\\.core\\.([a-z]\\w*)\\.");
    static final Pattern DECL_WORD = Pattern.compile("\\b(var|val|fun)\\b");
    static final Pattern CLASS_WORD = Pattern.compile("(?<!::)\\b(class|object|interface)\\s+([A-Za-z_]\\w*)");
    static final Pattern HEADER_KEYWORD = Pattern.compile("(?<!::)\\b(class|object|interface|fun)\\b");
    static final Pattern UPPER_SNAKE = Pattern.compile("[A-Z][A-Z0-9_]*");
    static final Pattern CAP_PATH = Pattern.compile("[A-Z]\\w*(\\.[A-Za-z_]\\w*)*");

    static String pkgOf(String path) {
        String p = "/" + path.replace('\\', '/');
        int at = p.indexOf("/core/");
        if (at < 0) return "";
        String rest = p.substring(at + 6);
        int slash = rest.indexOf('/');
        return slash < 0 ? "" : rest.substring(0, slash);
    }

    static String baseOf(String path) {
        return path.substring(path.replace('\\', '/').lastIndexOf('/') + 1);
    }

    /** `pkg/File.kt` exactly, or a pattern with `*` standing for any run of characters inside one path (`udp/*Errors.kt`, `udp/*`). */
    static boolean pathMatches(Parsed p, List<String> patterns) {
        String here = p.pkg + "/" + p.base;
        for (String pattern : patterns) {
            String regex = ("\\Q" + pattern + "\\E").replace("*", "\\E[^/]*\\Q");
            if (here.matches(regex)) return true;
        }
        return false;
    }

    static Parsed parse(Source source) {
        Parsed p = new Parsed();
        p.path = source.path();
        p.pkg = pkgOf(source.path());
        p.base = baseOf(source.path());
        p.raw = source.text().split("\n", -1);
        p.code = strip(source.text());
        String code = p.code;
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < code.length(); i++) if (code.charAt(i) == '\n') starts.add(i + 1);
        p.lineStart = starts.stream().mapToInt(Integer::intValue).toArray();
        p.inParens = new boolean[code.length() + 1];
        walkFrames(p);
        Matcher cm = CLASS_WORD.matcher(code);
        while (cm.find()) p.classes.add(classDecl(p, cm));
        Matcher dm = DECL_WORD.matcher(code);
        while (dm.find()) {
            if (p.inParens[dm.start()]) continue;
            p.decls.add(new Decl(dm.group(1), dm.start(), p.frameAt(dm.start())));
        }
        for (ClassDecl d : p.classes) {
            for (Frame f : p.frames) if (f.kwOffset == d.kwOffset) d.frame = f;
            if (d.frame != null) d.frame.decl = d;
        }
        return p;
    }

    /** The brace walk: every `{` is labelled a class body or not, and `inParens` marks text inside parentheses. */
    static void walkFrames(Parsed p) {
        String code = p.code;
        Deque<Frame> stack = new ArrayDeque<>();
        Deque<Integer> parens = new ArrayDeque<>();
        int paren = 0;
        int boundary = 0;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') paren++;
            if (c == ')') paren = Math.max(0, paren - 1);
            p.inParens[i] = paren > 0;
            if (c == '{') {
                Frame f = new Frame();
                f.open = i;
                f.close = code.length();
                String lastKw = "";
                int lastAt = -1;
                Matcher m = HEADER_KEYWORD.matcher(code.substring(boundary, i));
                while (m.find()) {
                    lastKw = m.group(1);
                    lastAt = m.start();
                }
                if (lastAt >= 0 && !lastKw.equals("fun")) {
                    f.classBody = true;
                    f.kwOffset = boundary + lastAt;
                }
                p.frames.add(f);
                stack.push(f);
                parens.push(paren);
                paren = 0;
                boundary = i + 1;
            } else if (c == '}') {
                if (!stack.isEmpty()) {
                    stack.pop().close = i;
                    paren = parens.pop();
                }
                boundary = i + 1;
            } else if (c == ';' && paren == 0) {
                boundary = i + 1;
            }
        }
    }

    static ClassDecl classDecl(Parsed p, Matcher m) {
        String code = p.code;
        ClassDecl d = new ClassDecl();
        d.kind = m.group(1);
        d.name = m.group(2);
        d.kwOffset = m.start();
        int lineStart = code.lastIndexOf('\n', m.start()) + 1;
        String prefix = code.substring(lineStart, m.start());
        d.sealed = prefix.matches(".*\\bsealed\\s+(fun\\s+)?");
        d.privateSealed = d.sealed && prefix.contains("private");
        d.isEnum = prefix.matches(".*\\benum\\s+");
        int at = m.end();
        while (at < code.length() && Character.isWhitespace(code.charAt(at))) at++;
        if (at < code.length() && code.charAt(at) == '<') at = matchingAngle(code, at) + 1;
        Matcher ctor = Pattern.compile("\\G\\s*(?:(?:private|internal|protected|public)\\s+)?(?:constructor\\s*)?\\(").matcher(code);
        if (ctor.region(at, code.length()).find()) {
            int open = ctor.end() - 1;
            int close = matchingParen(code, open);
            d.params = code.substring(open + 1, Math.min(close, code.length()));
            at = Math.min(close + 1, code.length());
        }
        int end = at;
        while (end < code.length() && code.charAt(end) != '{' && code.charAt(end) != '\n') end++;
        String tail = code.substring(at, end);
        int colon = tail.indexOf(':');
        if (colon >= 0) {
            Matcher w = Pattern.compile("[A-Za-z_]\\w*").matcher(tail.substring(colon + 1).replaceAll("<[^<>]*>", ""));
            while (w.find()) if (!w.group().equals("by") && !w.group().equals("where")) d.supers.add(w.group());
        }
        return d;
    }

    static int matchingAngle(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            if (text.charAt(i) == '<') depth++;
            if (text.charAt(i) == '>' && --depth == 0) return i;
        }
        return text.length();
    }

    /** The first pass: enum entries, value classes, sealed types, phase instances and declared open types. */
    static Names collect(List<Parsed> files) {
        Names n = new Names();
        for (Parsed p : files) {
            Matcher vc = Pattern.compile("\\bvalue\\s+class\\s+(\\w+)").matcher(p.code);
            while (vc.find()) n.valueClasses.add(vc.group(1));
            for (ClassDecl d : p.classes) {
                if (d.sealed) n.sealed.add(d.name);
                if (d.privateSealed) n.privateSealed.add(d.name);
                if (d.isEnum && d.frame != null) collectEntries(p, d.frame, n.enumEntries);
            }
        }
        for (Parsed p : files) {
            for (ClassDecl d : p.classes) {
                boolean extendsSealed = d.supers.stream().anyMatch(n.sealed::contains);
                if (extendsSealed && d.frame != null && hasDirect(p, d.frame, "var")) n.phaseVariants.add(d.name);
            }
            for (ClassDecl d : p.classes) {
                String owner = singleOwnerOf(p, d);
                if (!owner.isEmpty()) n.singleOwners.put(d.name, owner);
            }
        }
        return n;
    }

    static final Pattern SINGLE_OWNER = Pattern.compile("@SingleOwner\\s*\\(\\s*(?:owner\\s*=\\s*)?\"([^\"]+)\"\\s*\\)");

    /** The file a class's `@SingleOwner` names, read from the raw text (strings are stripped from the code); empty when none. */
    static String singleOwnerOf(Parsed p, ClassDecl d) {
        int line = p.lineAt(d.kwOffset);
        for (int l = line; l >= 1 && (l == line || p.raw[l - 1].strip().startsWith("@")); l--) {
            Matcher m = SINGLE_OWNER.matcher(p.raw[l - 1]);
            if (m.find()) return m.group(1);
        }
        return "";
    }

    /**
     * H: a mutable holder of a `@SingleOwner` state outside the file its annotation names. A holder is a `var` field,
     * a `var` constructor parameter or a top-level `var` whose declared type, or initializer, names the type (or one
     * of its nested states), or an atomic cell of it. A `var` with an accessor and no backing field holds nothing.
     * Values passed, `val` snapshots, published readings of other types and tickets stay allowed; locals are not held.
     */
    static void ruleSingleOwner(Parsed p, Names n, List<Finding> out) {
        if (n.singleOwners.isEmpty()) return;
        // A file that declares its own type of the name holds that one, not the single-owner state.
        String here = p.pkg + "/" + p.base;
        Names seen = new Names();
        seen.singleOwners.putAll(n.singleOwners);
        for (ClassDecl own : p.classes) if (!here.equals(n.singleOwners.get(own.name))) seen.singleOwners.remove(own.name);
        n = seen;
        Pattern typed = Pattern.compile("\\Gvar\\s+`?\\w+`?\\s*(?::\\s*([A-Z]\\w*))?\\s*(?:=\\s*([A-Z]\\w*))?");
        for (Decl d : p.decls) {
            if (!d.kw().equals("var") || (d.frame() != null && !d.frame().classBody)) continue;
            Matcher m = typed.matcher(p.code);
            if (!m.region(d.offset(), p.code.length()).find()) continue;
            String type = m.group(1) != null ? m.group(1) : m.group(2);
            if (type == null || !heldElsewhere(n, type, here)) continue;
            int line = p.lineAt(d.offset());
            boolean accessor = false;
            for (int l = line + 1; l <= Math.min(line + 2, p.raw.length); l++) accessor |= p.lineText(l).matches("\\s*get\\(\\).*");
            if (!accessor) add(out, p, line, "H");
        }
        for (ClassDecl c : p.classes) {
            if (c.params == null) continue;
            Matcher v = Pattern.compile("\\bvar\\s+`?\\w+`?\\s*:\\s*([A-Z]\\w*)").matcher(c.params);
            while (v.find()) if (heldElsewhere(n, v.group(1), here)) add(out, p, p.lineAt(c.kwOffset), "H");
        }
        // Any field, val or var: a mutable container or cell of the type, by its type arguments or its initializer.
        for (Decl d : p.decls) {
            if (d.kw().equals("fun") || (d.frame() != null && !d.frame().classBody)) continue;
            int line = p.lineAt(d.offset());
            String text = p.lineText(line).substring(d.offset() - p.lineStart[line - 1]);
            if (text.strip().endsWith("=") && line < p.raw.length) text += " " + p.lineText(line + 1);
            if (holdsInside(n, text, here, d.kw().equals("var"))) add(out, p, line, "H");
        }
        for (ClassDecl c : p.classes) {
            if (c.params == null) continue;
            Matcher param = Pattern.compile("\\b(val|var)\\s+`?\\w+`?\\s*:\\s*([^,]*(?:<[^>]*>[^,]*)?)").matcher(c.params);
            while (param.find()) {
                if (holdsInside(n, param.group(2), here, param.group(1).equals("var"))) add(out, p, p.lineAt(c.kwOffset), "H");
            }
        }
    }

    /** Mutable containers and cells: a holder whatever the field's own kind. */
    static final String CELLS = "(?:Atomic\\w*|Mutable\\w*|StateFlow|SharedFlow|ArrayDeque|ArrayList|HashMap|HashSet|LinkedHashMap"
        + "|LinkedHashSet|Array)";

    /**
     * Whether a field's declaration [text] holds a single-owner type outside its owner: as a type argument of a mutable
     * container or cell, as an initializer of one (`AtomicReference(Carriage.Unplaced)`), or, in a `var`, as any type
     * argument (`Pair<Move, Int>`).
     */
    static boolean holdsInside(Names n, String text, String here, boolean isVar) {
        for (String type : n.singleOwners.keySet()) {
            if (!heldElsewhere(n, type, here)) continue;
            String t = "\\b" + Pattern.quote(type) + "\\b";
            if (Pattern.compile("\\b" + CELLS + "\\s*<[^=]*" + t).matcher(text).find()) return true;
            if (Pattern.compile("\\b" + CELLS + "\\s*\\(\\s*" + t + "\\s*[.(]").matcher(text).find()) return true;
            if (isVar && Pattern.compile("<[^=]*" + t).matcher(text).find()) return true;
        }
        return false;
    }

    static boolean heldElsewhere(Names n, String type, String here) {
        String owner = n.singleOwners.get(type);
        return owner != null && !owner.equals(here);
    }

    static void collectEntries(Parsed p, Frame body, Set<String> into) {
        String text = p.code.substring(body.open + 1, Math.min(body.close, p.code.length()));
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : ';';
            if ("({[<".indexOf(c) >= 0) depth++;
            if (")}]>".indexOf(c) >= 0) depth--;
            if (depth == 0 && (c == ',' || c == ';')) {
                Matcher name = Pattern.compile("^\\s*(?:@\\w+\\s+)*([A-Za-z_]\\w*)").matcher(text.substring(start, i));
                if (name.find()) into.add(name.group(1));
                if (c == ';') return;
                start = i + 1;
            }
        }
    }

    static boolean hasDirect(Parsed p, Frame f, String kw) {
        for (Decl d : p.decls) if (d.frame == f && d.kw().equals(kw)) return true;
        return false;
    }

    static boolean variantOfPrivateSealed(ClassDecl d, Names n) {
        return d != null && d.supers.stream().anyMatch(n.privateSealed::contains);
    }

    static void add(List<Finding> out, Parsed p, int line, String rule) {
        out.add(new Finding(p.path, line, rule, p.raw[Math.min(line, p.raw.length) - 1]));
    }

    /** Every rule of the design's section 11, plus the seven defaults except the throw rule that F subsumes. */
    static List<Finding> analyzeAll(List<Source> sources, boolean wholeTree) {
        List<Parsed> files = new ArrayList<>();
        for (Source s : sources) files.add(parse(s));
        Names names = collect(files);
        List<Finding> out = new ArrayList<>();
        for (Parsed p : files) {
            for (Finding f : check(p.path, p.pkg, String.join("\n", p.raw), Set.of("throw-outside-edge"))) {
                String rule = f.rule().equals("boolean-property") ? "B" : f.rule().equals("nullable") ? "N" : f.rule();
                out.add(new Finding(f.file(), f.line(), rule, f.text()));
            }
            ruleDirection(p, out);
            ruleStatePrivacy(p, names, out);
            ruleWiring(p, out);
            ruleElseAndObjects(p, names, out);
            ruleSeams(p, out);
            ruleBooleanState(p, out);
            ruleValueBoxing(p, names, out);
            ruleFailures(p, out);
            ruleQuicheOwnership(p, out);
            ruleOwnershipKind(p, names, out);
            rulePhaseInstances(p, names, out);
            ruleMagicNumbers(p, out);
            ruleCasts(p, out);
            ruleSize(p, out);
            ruleSingleOwner(p, names, out);
        }
        if (wholeTree) missingSeams(files, out);
        return out;
    }

    /** D: an import the adjacency table does not allow. Comments and strings are already stripped. */
    static void ruleDirection(Parsed p, List<Finding> out) {
        if (!ADJACENCY.containsKey(p.pkg)) return;
        Matcher m = CORE_REF.matcher(p.code);
        while (m.find()) {
            String target = m.group(1);
            if (!ADJACENCY.containsKey(target) || target.equals(p.pkg) || target.equals("observe") || p.pkg.equals("edge")) continue;
            if (!ADJACENCY.get(p.pkg).contains(target)) add(out, p, p.lineAt(m.start()), "D");
        }
    }

    /** S: state writable from outside its owner. */
    static void ruleStatePrivacy(Parsed p, Names n, List<Finding> out) {
        for (Decl d : p.decls) {
            if (d.frame() == null || !d.frame().classBody || d.kw().equals("fun")) continue;
            if (variantOfPrivateSealed(d.frame().decl, n)) continue;
            int line = p.lineAt(d.offset());
            String before = p.code.substring(p.lineStart[line - 1], d.offset());
            String lineText = p.lineText(line);
            boolean isPrivate = before.matches(".*\\bprivate\\b.*");
            if (d.kw().equals("var")) {
                boolean privateSet = false;
                for (int l = line; l <= Math.min(line + 2, p.raw.length); l++) privateSet |= p.lineText(l).contains("private set");
                boolean link = (before + (line > 1 ? p.lineText(line - 1) : "")).contains("@Link") && pathMatches(p, LINK_FILES);
                if (!isPrivate && !privateSet && !link) add(out, p, line, "S");
            } else if (!isPrivate && lineText.substring(Math.max(0, d.offset() - p.lineStart[line - 1])).matches(
                ".*=\\s*(?:\\w*Array\\s*[(<]|arrayOf\\s*\\(|\\w*ArrayOf\\s*\\(|(?:Array|Hash|LinkedHash|Linked|Concurrent)\\w*\\s*[(<]"
                    + "|mutable\\w+Of\\s*[(<]|ArrayDeque\\s*[(<]|Atomic\\w+\\s*[(<]).*")) {
                add(out, p, line, "S");
            }
        }
        for (ClassDecl c : p.classes) {
            if (c.params == null || variantOfPrivateSealed(c, n)) continue;
            Matcher v = Pattern.compile("\\bvar\\b").matcher(c.params);
            while (v.find()) {
                int comma = c.params.lastIndexOf(',', v.start());
                if (!c.params.substring(comma + 1, v.start()).contains("private")) add(out, p, p.lineAt(c.kwOffset), "S");
            }
        }
    }

    /** W: no two-phase wiring, no state in wiring files, no component shared between two owners. */
    static void ruleWiring(Parsed p, List<Finding> out) {
        Matcher m = Pattern.compile("\\b(lateinit|typealias)\\b").matcher(p.code);
        while (m.find()) add(out, p, p.lineAt(m.start()), "W");
        if (!WIRING_FILES.contains(p.base)) return;
        Matcher v = Pattern.compile("\\bvar\\b").matcher(p.code);
        while (v.find()) add(out, p, p.lineAt(v.start()), "W");
        if (!p.base.equals("Compose.kt")) return;
        for (Decl d : p.decls) {
            if (!d.kw().equals("val") || d.frame() == null || d.frame().classBody) continue;
            Matcher name = Pattern.compile("\\Gval\\s+`?(\\w+)`?\\s*[=:]").matcher(p.code);
            if (!name.region(d.offset(), p.code.length()).find()) continue;
            int from = p.code.indexOf('\n', d.offset());
            if (from < 0) continue;
            String rest = p.code.substring(from, Math.min(d.frame().close, p.code.length()));
            Matcher use = Pattern.compile("\\b" + Pattern.quote(name.group(1)) + "\\b").matcher(rest);
            int uses = 0;
            while (use.find()) uses++;
            if (uses > 1) add(out, p, p.lineAt(d.offset()), "W");
        }
    }

    record Branch(int offset, boolean isElse, List<String> items) {}

    static List<Branch> branches(String code, int open, int close) {
        String body = code.substring(open + 1, Math.min(close, code.length()));
        List<Branch> out = new ArrayList<>();
        int depth = 0;
        int prevEnd = 0;
        int lastNl = -1;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if ("({[".indexOf(c) >= 0) depth++;
            else if (")}]".indexOf(c) >= 0) depth--;
            else if (depth == 0 && c == '\n') {
                if (!body.substring(prevEnd, i).stripTrailing().endsWith(",")) lastNl = i;
            } else if (depth == 0 && c == '-' && i + 1 < body.length() && body.charAt(i + 1) == '>') {
                String segment = body.substring(prevEnd, i);
                String cond = lastNl >= prevEnd ? body.substring(lastNl + 1, i) : segment;
                boolean isElse = segment.stripTrailing().matches("(?s).*(^|\\s)else");
                out.add(new Branch(open + 1 + i, isElse, isElse ? List.of() : splitItems(cond)));
                prevEnd = i + 2;
                lastNl = -1;
                i++;
            }
        }
        return out;
    }

    static List<String> splitItems(String cond) {
        List<String> items = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= cond.length(); i++) {
            char c = i < cond.length() ? cond.charAt(i) : ',';
            if ("({[".indexOf(c) >= 0) depth++;
            if (")}]".indexOf(c) >= 0) depth--;
            if (depth == 0 && c == ',') {
                items.add(cond.substring(start, i).strip());
                start = i + 1;
            }
        }
        return items;
    }

    static boolean isTypeTest(String item) {
        return item.matches("(?s)!?is\\b.*");
    }

    static boolean isCapPath(String item) {
        return CAP_PATH.matcher(item).matches() && !UPPER_SNAKE.matcher(item).matches();
    }

    /** E: `else` in a `when` over a sealed or enum type. O: an object variant matched by equals; a data-less class variant. */
    static void ruleElseAndObjects(Parsed p, Names n, List<Finding> out) {
        Matcher w = Pattern.compile("\\bwhen\\s*\\(").matcher(p.code);
        while (w.find()) {
            int close = matchingParen(p.code, w.end() - 1);
            int open = close + 1;
            while (open < p.code.length() && Character.isWhitespace(p.code.charAt(open))) open++;
            if (open >= p.code.length() || p.code.charAt(open) != '{') continue;
            List<Branch> bs = branches(p.code, open, matchingBrace(p.code, open));
            boolean closedKind = false;
            for (Branch b : bs) {
                for (String item : b.items()) {
                    if (isTypeTest(item) || isCapPath(item)) closedKind = true;
                    if (!isTypeTest(item) && isCapPath(item)) {
                        String last = item.substring(item.lastIndexOf('.') + 1);
                        if (!n.enumEntries.contains(last)) add(out, p, p.lineAt(b.offset()), "O");
                    }
                }
            }
            if (closedKind && !pathMatches(p, OPEN_WHEN_FILES)) {
                for (Branch b : bs) if (b.isElse()) add(out, p, p.lineAt(b.offset()), "E");
            }
        }
        for (ClassDecl d : p.classes) {
            if (!d.kind.equals("class") || d.params != null || d.sealed || d.isEnum) continue;
            Frame inside = p.frameAt(d.kwOffset);
            if (inside == null || inside.decl == null || !inside.decl.sealed || !d.supers.stream().anyMatch(s -> s.equals(inside.decl.name))) continue;
            int end = d.kwOffset;
            while (end < p.code.length() && p.code.charAt(end) != '\n' && p.code.charAt(end) != '{') end++;
            boolean hasBody = end < p.code.length() && p.code.charAt(end) == '{';
            if (!hasBody) add(out, p, p.lineAt(d.kwOffset), "O");
        }
    }

    /** I: open types outside the seam allowlist; members on sealed slot types. */
    static void ruleSeams(Parsed p, List<Finding> out) {
        Matcher m = Pattern.compile("(?<!sealed )\\b(?:fun\\s+)?interface\\s+(\\w+)|\\b(?:open|abstract)\\s+class\\s+(\\w+)").matcher(p.code);
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(2);
            String before = p.code.substring(Math.max(0, m.start() - 8), m.start());
            if (before.matches("(?s).*\\bsealed\\s*")) continue;
            if (!SEAMS.containsKey(name)) add(out, p, p.lineAt(m.start()), "I");
        }
        for (Decl d : p.decls) {
            Frame f = d.frame();
            if (f != null && f.classBody && f.decl != null && f.decl.sealed && f.decl.kind.equals("interface")) {
                add(out, p, p.lineAt(d.offset()), "I");
            }
        }
    }

    /** The other half of I: every allowlisted seam must be declared somewhere in core. */
    static void missingSeams(List<Parsed> files, List<Finding> out) {
        Set<String> found = new HashSet<>();
        Set<String> built = new HashSet<>();
        for (Parsed p : files) {
            built.add(p.pkg);
            Matcher m = Pattern.compile("(?<!sealed )\\b(?:fun\\s+)?interface\\s+(\\w+)|\\b(?:open|abstract)\\s+class\\s+(\\w+)").matcher(p.code);
            while (m.find()) found.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        for (Map.Entry<String, String> seam : SEAMS.entrySet()) {
            // A seam of a package the rebuild has not reached yet is not missing, the package is.
            if (seam.getValue().isEmpty() || found.contains(seam.getKey()) || !built.contains(seam.getValue())) continue;
            out.add(new Finding("<seams>", 0, "I", "allowlisted seam " + seam.getKey() + " is declared nowhere in core"));
        }
    }

    /** B: stored Booleans beyond the typed ones the line rule sees. */
    static void ruleBooleanState(Parsed p, List<Finding> out) {
        Matcher a = Pattern.compile("\\bAtomicBoolean\\b").matcher(p.code);
        while (a.find()) add(out, p, p.lineAt(a.start()), "B");
        for (Decl d : p.decls) {
            if (d.kw().equals("fun") || d.frame() == null || !d.frame().classBody) continue;
            Matcher m = Pattern.compile("\\G(?:val|var)\\s+`?\\w+`?\\s*=\\s*(?:true|false)\\b").matcher(p.code);
            if (m.region(d.offset(), p.code.length()).find()) add(out, p, p.lineAt(d.offset()), "B");
        }
    }

    /** V: a value class used as a type argument or in a function type boxes on every use. */
    static void ruleValueBoxing(Parsed p, Names n, List<Finding> out) {
        String[] lines = p.code.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            for (String name : n.valueClasses) {
                if (lines[i].matches(".*<[^>]*\\b" + name + "\\b[^>]*>.*") || lines[i].matches(".*\\(\\s*" + name + "\\s*\\)\\s*->.*")) {
                    if (lines[i].matches(".*\\bvalue\\s+class\\s+" + name + "\\b.*")) continue;
                    add(out, p, i + 1, "V");
                    break;
                }
            }
        }
    }

    /** F: meaning lives in the end, not in `cause`; one mapping builds the caller-facing failure; three catch sites. */
    static void ruleFailures(Parsed p, List<Finding> out) {
        Matcher cause = Pattern.compile("\\.cause\\b|\\b(?:val|var)\\s+cause\\b").matcher(p.code);
        while (cause.find()) add(out, p, p.lineAt(cause.start()), "F");
        boolean failures = p.pkg.equals("edge") && p.base.equals("Failures.kt");
        if (!failures) {
            // A call on a receiver (`api.connPeerError(h)`) is a method, not a constructor.
            Matcher m = Pattern.compile("(?<![.\\w])\\w*(?:Exception|Error)\\s*\\(|\\bthrow\\b|\\bresumeWithException\\b").matcher(p.code);
            while (m.find()) add(out, p, p.lineAt(m.start()), "F");
        } else {
            // A connection's end is what a close exception reports; a stream's own failure has no end to begin with.
            Matcher m = Pattern.compile("(?<!class )\\bQuicCloseException\\s*\\(").matcher(p.code);
            while (m.find()) {
                int open = m.end() - 1;
                String args = p.code.substring(open + 1, Math.min(matchingParen(p.code, open), p.code.length()));
                if (!args.matches("(?s)\\s*end\\b.*")) add(out, p, p.lineAt(m.start()), "F");
            }
        }
        if (!pathMatches(p, CATCH_SITES)) {
            Matcher c = Pattern.compile("\\bcatch\\s*\\(").matcher(p.code);
            while (c.find()) add(out, p, p.lineAt(c.start()), "F");
        }
    }

    /** Q: a quiche call outside the one file that decides it. */
    static void ruleQuicheOwnership(Parsed p, List<Finding> out) {
        // It decides no call: it stands before the api of a traced connection and passes each owner's call on, recorded.
        if (p.pkg.equals("conn") && p.base.equals("RecordedCalls.kt")) return;
        for (Map.Entry<String, List<String>> owner : QUICHE_OWNERS.entrySet()) {
            boolean allowed = false;
            String here = p.pkg + "/" + p.base;
            for (String prefix : owner.getValue()) allowed |= here.startsWith(prefix);
            if (allowed) continue;
            // `accept`, `retry` and `refuse` are ordinary words (Consumer.accept): only a call on the quiche api counts.
            String receiver = GENERIC_QUICHE_NAMES.contains(owner.getKey()) ? "(?i:api|quiche)" : "";
            Matcher m = Pattern.compile(receiver + "\\.(?:" + owner.getKey() + ")\\s*\\(").matcher(p.code);
            while (m.find()) add(out, p, p.lineAt(m.start()), "Q");
        }
    }

    static String annotationsAbove(Parsed p, int kwOffset) {
        int line = p.lineAt(kwOffset);
        StringBuilder sb = new StringBuilder(p.code.substring(p.lineStart[line - 1], kwOffset));
        for (int l = line - 1; l >= 1 && p.lineText(l).strip().startsWith("@"); l--) sb.append(' ').append(p.lineText(l));
        return sb.toString();
    }

    /** T: a class with a var or an atomic carries one of the six ownership annotations; `@Published` holds one atomic and no var. */
    static void ruleOwnershipKind(Parsed p, Names n, List<Finding> out) {
        for (ClassDecl d : p.classes) {
            if (d.kind.equals("interface") || variantOfPrivateSealed(d, n)) continue;
            int vars = 0;
            int atomics = 0;
            if (d.params != null) {
                Matcher v = Pattern.compile("\\bvar\\b").matcher(d.params);
                while (v.find()) vars++;
            }
            if (d.frame != null) {
                for (Decl x : p.decls) if (x.frame() == d.frame && x.kw().equals("var")) vars++;
                String body = directBody(p, d.frame);
                Matcher a = Pattern.compile("\\bAtomic\\w+").matcher(body);
                while (a.find()) atomics++;
            }
            if (vars == 0 && atomics == 0) continue;
            String ann = annotationsAbove(p, d.kwOffset);
            boolean annotated = OWNERSHIP_KINDS.stream().anyMatch(k -> ann.matches("(?s).*" + k + "\\b.*"));
            boolean published = ann.contains("@Published");
            if (!annotated || (published && (vars > 0 || atomics > 1))) add(out, p, p.lineAt(d.kwOffset), "T");
        }
    }

    /** The frame's own text with nested braces removed. */
    static String directBody(Parsed p, Frame f) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (int i = f.open + 1; i < Math.min(f.close, p.code.length()); i++) {
            char c = p.code.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') depth--;
            else if (depth == 0) sb.append(c);
        }
        return sb.toString();
    }

    /** P: a state-machine phase (a sealed variant with a var) is built once, into a `private val` of its owner. */
    static void rulePhaseInstances(Parsed p, Names n, List<Finding> out) {
        for (String name : n.phaseVariants) {
            Matcher m = Pattern.compile("(?<!class )(?<!object )\\b" + Pattern.quote(name) + "\\s*\\(").matcher(p.code);
            while (m.find()) {
                int line = p.lineAt(m.start());
                Frame f = p.frameAt(m.start());
                boolean ok = f != null && f.classBody && p.lineText(line).matches(".*\\bprivate\\s+val\\s+\\w+\\s*=.*");
                if (!ok) add(out, p, line, "P");
            }
        }
    }

    /** M: a sentinel standing for "none". Quiche's C result codes live in stream/QuicheCodes.kt, which is exempt. */
    static void ruleMagicNumbers(Parsed p, List<Finding> out) {
        if (p.pkg.equals("stream") && p.base.equals("QuicheCodes.kt")) return;
        Matcher m = Pattern.compile("\\b(?:Long|Int)\\.(?:MIN|MAX)_VALUE\\b|(?:=|==|!=|\\breturn|\\(|,)\\s*-1L?\\b").matcher(p.code);
        while (m.find()) add(out, p, p.lineAt(m.start()), "M");
    }

    /** C: a buffer or type assumed instead of proven. Only udp/NativeBytes.kt looks inside a buffer. */
    static void ruleCasts(Parsed p, List<Finding> out) {
        if (p.pkg.equals("udp") && p.base.equals("NativeBytes.kt")) return;
        Matcher m = Pattern.compile("\\bas\\s+[A-Z]|!!").matcher(p.code);
        while (m.find()) add(out, p, p.lineAt(m.start()), "C");
    }

    /**
     * L: a file over 600 lines. A tripwire, not a target: a long file usually holds more than one job, so the fix is a split by
     * responsibility, never trimming or packing to fit.
     */
    static void ruleSize(Parsed p, List<Finding> out) {
        out.addAll(sizeFindings(p.path, String.join("\n", p.raw)));
    }

    /** Rule L's tripwire. */
    static final int MAX_LINES = 600;

    /** L on its own, for the owned loop (:io-loop) and the TCP seat, which the composition rules do not parse. */
    static List<Finding> sizeFindings(String path, String text) {
        int lines = text.isEmpty() ? 0 : (int) text.chars().filter(c -> c == '\n').count() + (text.endsWith("\n") ? 0 : 1);
        return lines > MAX_LINES ? List.of(new Finding(path, MAX_LINES + 1, "L", lines + " lines: more than one job? split by responsibility")) : List.of();
    }

    /** The owned loop's line rules (the seven defaults, loop/edge/ as the edge) and L. */
    static List<Finding> checkLoopFile(String path, String text) {
        // The Linux epoll poller raises a typed failure when the kernel refuses to make it, as the ring does: an edge too.
        String piece = path.contains("/loop/edge/") || path.contains("/loop/uring/") || path.endsWith("/loop/EpollSeatPoller.kt") ? "edge" : "";
        List<Finding> out = new ArrayList<>(check(path, piece, text));
        out.addAll(sizeFindings(path, text));
        return out;
    }

    /** L reaches the owned loop and the TCP seat: a file over the limit there is caught, one at it is not. */
    static int selfTestLoopSize() {
        int failures = 0;
        String big = "val a = 1\n".repeat(MAX_LINES) + "val b = 2\n";
        String fits = "val a = 1\n".repeat(MAX_LINES - 1) + "val b = 2\n";
        for (String path : List.of(
                "io-loop/src/commonMain/kotlin/com/ditchoom/io/loop/Big.kt",
                "io-loop/src/commonJvmMain/kotlin/com/ditchoom/io/loop/edge/Big.kt")) {
            if (checkLoopFile(path, big).stream().noneMatch(f -> f.rule().equals("L"))) {
                System.err.println("SELFTEST: rule L missed an over-limit loop file " + path);
                failures++;
            }
            if (checkLoopFile(path, fits).stream().anyMatch(f -> f.rule().equals("L"))) {
                System.err.println("SELFTEST: rule L flagged an at-limit loop file " + path);
                failures++;
            }
        }
        String seat = "tcp/src/commonJvmMain/kotlin/com/ditchoom/tcp/internal/seat/Big.kt";
        if (sizeFindings(seat, big).isEmpty() || !sizeFindings(seat, fits).isEmpty()) {
            System.err.println("SELFTEST: rule L does not hold the TCP seat to the limit");
            failures++;
        }
        // The Linux engine's verbs suspend and throw by design (an edge); its text is held to every other default.
        String uring = "io-loop/src/linuxMain/kotlin/com/ditchoom/io/loop/uring/Engine.kt";
        if (!checkLoopFile(uring, "suspend fun submit(): Int = 0\nfun f() { throw IllegalStateException() }\n").isEmpty()
            || checkLoopFile(uring, "fun f(deadline: Long?) = deadline\n").stream().noneMatch(f -> f.rule().equals("nullable"))
            || checkLoopFile("io-loop/src/linuxMain/kotlin/com/ditchoom/io/loop/Loop.kt", "suspend fun submit(): Int = 0\n").isEmpty()) {
            System.err.println("SELFTEST: the Linux engine is not held as an edge, or the loop around it is");
            failures++;
        }
        if (failures == 0) System.out.println("  rule L (owned loop and TCP seat): planted 3/3, clean 4/4; Linux engine edge: 3/3");
        return failures;
    }

    static final Pattern PACKAGE = Pattern.compile("^package\\s+([\\w.]+)", Pattern.MULTILINE);
    static final Pattern HIDDEN_PACKAGE = Pattern.compile("\\.(internal|core)(\\.|$)");

    /** A declaration at column 0 (what Kotlin's layout makes top-level), with the annotations and modifiers before it. */
    static final Pattern TOP_LEVEL = Pattern.compile(
        "^((?:@[\\w.:]+(?:\\([^()\\n]*\\))?\\s+|[a-z]+\\s+)*)(?:class|interface|object|fun|val|var|typealias)\\b.*$", Pattern.MULTILINE);

    /** The production sources of every published module: *Main, and the sets some modules add by directory (*Impl, *Shared). */
    static boolean inPackageScope(String path) {
        String[] parts = path.split("/");
        if (UNPUBLISHED.contains(parts[0]) || !path.endsWith(".kt")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        if (parts[0].equals("docs") || parts[0].equals("scripts") || parts[0].equals("tools") || parts[0].startsWith(".")) return false;
        // The same source sets as the layering plugin's checkSplitPackages: every set but a test one and its few non-shipping helpers.
        return parts.length >= src + 4 && parts[src].equals("src") && parts[src + 2].equals("kotlin")
            && isProductionSet(parts[src + 1]);
    }

    static List<Source> packageScope(Path root) throws IOException {
        List<Source> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>(List.of(root.resolve("src")));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    if (inPackageScope(rel)) out.add(new Source(rel, Files.readString(p)));
                }
            }
        }
        return out;
    }

    /**
     * package: an `.internal` or `.core` package holds no public top-level declaration. An opt-in marker does not make a
     * declaration less public here: it is in the ABI, so its package is too. That one module owns a package is not checked
     * here: the layering plugin's `checkSplitPackages` task (build-logic/conventions) does, over the same source sets.
     */
    /** The files :http3 had before :socket-http3 merged into it: frames, error codes, field sections and QPACK's state. */
    static final Set<String> HTTP3_WIRE = Set.of(
        "CriticalStreamGuard.kt", "Http3ErrorCode.kt", "Http3Frame.kt", "Http3FrameHead.kt",
        "Http3LengthCodec.kt", "Http3StreamId.kt", "Http3Violation.kt", "Qpack.kt", "QpackAcknowledgments.kt",
        "QpackBlockedStreams.kt", "QpackDecoder.kt", "QpackDynamicTable.kt", "QpackEncoder.kt", "QpackFieldSectionCodec.kt",
        "QpackFieldSectionPrefix.kt", "QpackHuffman.kt", "QpackInsertCount.kt", "QpackInstructions.kt",
        "QpackPrefixedInteger.kt", "QpackStaticTable.kt", "QpackStringLiteral.kt", "ReadBufferViewCodec.kt", "VarIntCodec.kt");

    static List<Finding> rulePackage(List<Source> sources) {
        List<Finding> out = new ArrayList<>();
        for (Source source : sources) {
            if (!inPackageScope(source.path())) continue;
            String code = strip(source.text());
            Matcher named = PACKAGE.matcher(code);
            if (!named.find()) continue;
            String pkg = named.group(1);
            if (!HIDDEN_PACKAGE.matcher(pkg).find()) continue;
            Matcher m = TOP_LEVEL.matcher(code);
            while (m.find()) {
                if (Pattern.compile("\\b(private|internal)\\b").matcher(m.group(1)).find()) continue;
                int at = 1 + (int) code.substring(0, m.start()).chars().filter(c -> c == '\n').count();
                out.add(new Finding(source.path(), at, "package", "public in " + pkg + ": " + m.group()));
            }
        }
        return out;
    }

    static int selfTestPackage() {
        int failures = 0;
        String in = "src/commonMain/kotlin/A.kt";
        String hidden = "package com.ditchoom.socket.internal.io\n";
        List<List<Source>> planted = List.of(
            List.of(new Source(in, hidden + "class Open")),
            List.of(new Source(in, hidden + "fun interface Open {\n}")),
            List.of(new Source(in, hidden + "@InternalSocketApi\nsuspend inline fun <T> ByteIn.open() = 1")),
            List.of(new Source(in, hidden + "@InternalSocketApi object Open")),
            List.of(new Source("src/seatShared/kotlin/A.kt", "package com.ditchoom.socket.internal\nconst val OPEN = 1")),
            List.of(new Source("network-monitor/src/appleNativeImpl/kotlin/A.kt", "package com.ditchoom.network.internal\nactual val open = 1")),
            List.of(new Source("quic-quiche/src/quicheMain/kotlin/A.kt", "package com.ditchoom.quic.quiche.core.edge\ndata class Open(val a: Int)")));
        for (List<Source> sources : planted) {
            if (rulePackage(sources).stream().noneMatch(f -> f.rule().equals("package"))) {
                System.err.println("SELFTEST: rule package missed " + sources);
                failures++;
            }
        }
        List<List<Source>> clean = List.of(
            List.of(new Source(in, hidden + "internal class Hidden {\n    class Nested\n    fun f() = 1\n}\nprivate fun g() = 2\n@PublishedApi\ninternal val h = 3")),
            List.of(new Source(in, hidden + "/**\nclass InAComment\n*/\ninternal sealed interface Hidden\n@Suppress(\"x\") internal expect fun f(): Int")),
            List.of(new Source(in, "package com.ditchoom.socket.internals\nclass Open")),
            List.of(new Source("src/jvmTest/kotlin/A.kt", hidden + "class ATest")));
        for (List<Source> sources : clean) {
            List<Finding> found = rulePackage(sources);
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: rule package flagged " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule package: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /** Every Kotlin source of a module, production and test, wherever a build file puts it. */
    static List<Source> kotlinSources(Path root) throws IOException {
        List<Source> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>(List.of(root.resolve("src")));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                if (!NOT_MODULES.contains(module.getFileName().toString())) tops.add(module.resolve("src"));
            }
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path p : walk.filter(f -> f.toString().endsWith(".kt") && Files.isRegularFile(f)).sorted().toList()) {
                    out.add(new Source(root.relativize(p).toString().replace('\\', '/'), Files.readString(p)));
                }
            }
        }
        return out;
    }

    static final Pattern TOP_LEVEL_CLASS = Pattern.compile(
        "^(?:@[\\w.:]+(?:\\([^()\\n]*\\))?\\s+|[a-z]+\\s+)*(?:class|interface|object)\\s+(\\w+)", Pattern.MULTILINE);
    static final Pattern NATIVE_SET = Pattern.compile("^(?:apple|ios|macos|tvos|watchos|posix|linux|mingw|native|qnetNative)");
    static final Pattern JS_SET = Pattern.compile("^(?:js|wasm|web|browser)");
    static final Pattern JVM_SET = Pattern.compile("^(?:jvm|android|commonJvm)");

    /** Whether some target compiles both sets. A set whose name does not say its targets may be in any. */
    static boolean mayMeet(String a, String b) {
        List<Pattern> families = List.of(NATIVE_SET, JS_SET, JVM_SET);
        for (Pattern family : families) {
            if (family.matcher(a).find()) return families.stream().allMatch(f -> f == family || !f.matcher(b).find());
        }
        return true;
    }

    // ── LC ──
    //
    // LC: a Lincheck model holds heap buffers (`BufferFactory.managed()`), or `deterministic()` ones, which have no Cleaner, where the code
    //     under test asks for an address. Lincheck writes back every object its snapshot reaches, and from a
    //     direct buffer it reaches the Cleaner, from there every Cleaner of the process: the JVM died in the collector (0x18 in
    //     process_phantom_refs), or the model failed with a ConcurrentModificationException or for want of heap. A text rule: it sees the
    //     factories a model names, not one that a class under test takes by itself.
    static final Pattern MODEL_NATIVE_MEMORY =
        Pattern.compile("\\bBufferFactory\\.Default\\b|\\bFixtureBuffers\\b|\\ballocateDirect\\b|\\bBufferPool\\((?![^)]*\\bfactory\\b)");

    static boolean inModelScope(String path) {
        return path.matches(".*/?src/[A-Za-z0-9]*Test/.*Lincheck[^/]*\\.kt");
    }

    static List<Finding> ruleModelMemory(String path, String source) {
        List<Finding> out = new ArrayList<>();
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = MODEL_NATIVE_MEMORY.matcher(code);
        while (m.find()) {
            int line = (int) code.substring(0, m.start()).chars().filter(c -> c == '\n').count();
            if (raw[line].startsWith("import ")) continue;
            out.add(new Finding(path, line + 1, "LC", "a model with a direct buffer, whose Cleaner Lincheck writes over; take BufferFactory.managed(): " + raw[line].strip()));
        }
        return out;
    }

    /**
     * twin: a test source declares no top-level class with the full name of a production one, a private one included. The two are
     * compiled apart, so no compiler sees it; on the JVM both make one class file, and the code that meets the other's fails
     * at run time only (`NoSuchFieldError`).
     */
    static List<Finding> ruleTwin(List<Source> sources) {
        Map<String, List<String>> production = new HashMap<>();
        for (Source source : sources) {
            if (!isProductionSet(setOf(source.path()))) continue;
            for (String name : topLevelClasses(source)) production.computeIfAbsent(name, n -> new ArrayList<>()).add(source.path());
        }
        List<Finding> out = new ArrayList<>();
        for (Source source : sources) {
            String set = setOf(source.path());
            if (kindOfSet(set) != Kind.TEST) continue;
            for (String name : topLevelClasses(source)) {
                for (String twin : production.getOrDefault(name, List.of())) {
                    if (mayMeet(set, setOf(twin))) out.add(new Finding(source.path(), 0, "twin", name + " is also a class of " + twin + ": rename one"));
                }
            }
        }
        return out;
    }

    static Set<String> topLevelClasses(Source source) {
        String code = strip(source.text());
        Matcher named = PACKAGE.matcher(code);
        String pkg = named.find() ? named.group(1) + "." : "";
        Set<String> out = new java.util.TreeSet<>();
        Matcher m = TOP_LEVEL_CLASS.matcher(code);
        while (m.find()) out.add(pkg + m.group(1));
        return out;
    }

    static int selfTestTwin() {
        int failures = 0;
        String test = "package com.ditchoom.x\ninternal class Arrivals\n";
        List<Source> planted = List.of(
            new Source("quic-quiche/src/quicheMain/kotlin/A.kt", "package com.ditchoom.x\n/** Whether */\nprivate enum class Arrivals { Dry, Maybe }\n"),
            new Source("quic-quiche/src/coreTest/kotlin/B.kt", test));
        if (ruleTwin(planted).size() != 1) {
            System.err.println("SELFTEST: rule twin missed a test class with a production class's full name: " + ruleTwin(planted));
            failures++;
        }
        List<Source> clean = List.of(
            new Source("quic-quiche/src/coreTest/kotlin/B.kt", test),
            new Source("quic-quiche/src/jvmTest/kotlin/B.kt", test),
            new Source("quic-quiche/src/quicheMain/kotlin/A.kt", "package com.ditchoom.y\nclass Arrivals\n"),
            new Source("quic-quiche/src/quicheMain/kotlin/C.kt", "package com.ditchoom.x\nclass Outer {\n    class Arrivals\n}\n// class Arrivals\n"),
            new Source("udp/src/jvmTest/kotlin/D.kt", "package com.ditchoom.z\nclass Apart\n"),
            new Source("udp/src/appleMain/kotlin/D.kt", "package com.ditchoom.z\nclass Apart\n"));
        if (!ruleTwin(clean).isEmpty()) {
            System.err.println("SELFTEST: rule twin flagged " + ruleTwin(clean));
            failures++;
        }
        if (failures == 0) System.out.println("  rule twin: planted 1/1, clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /**
     * Z: `== QuicConnectionEnd.TimedOut.Idle` (or `!=`, either side). `Idle` is a class that carries what the loop showed, so
     * an equality against the bare name is never what it reads as; `is QuicConnectionEnd.TimedOut.Idle` is.
     */
    static List<Finding> ruleIdleEquality(String path, String text) {
        List<Finding> out = new ArrayList<>();
        String code = Pattern.compile("^\\s*(?:\\*|/\\*|//).*$", Pattern.MULTILINE).matcher(text).replaceAll("");
        Matcher m = Pattern.compile("(?:[=!]=\\s*(?:[\\w.]*\\.)?TimedOut\\.Idle\\b(?!\\s*\\()|\\bTimedOut\\.Idle\\b(?!\\s*\\()\\s*[=!]=)").matcher(code);
        while (m.find()) {
            int line = 1 + (int) code.substring(0, m.start()).chars().filter(c -> c == '\n').count();
            out.add(new Finding(path, line, "Z", "equality against TimedOut.Idle; match with `is`"));
        }
        return out;
    }

    static int selfTestIdleEquality() {
        int failures = 0;
        List<String> planted = List.of(
            "val a = end == QuicConnectionEnd.TimedOut.Idle",
            "val a = end != TimedOut.Idle",
            "val a = QuicConnectionEnd.TimedOut.Idle == end",
            "check(ended.end == QuicConnectionEnd.TimedOut.Idle)");
        List<String> clean = List.of(
            "val a = end is QuicConnectionEnd.TimedOut.Idle",
            "val a = end == QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)",
            "val a = end == QuicConnectionEnd.TimedOut.Handshake(p)");
        for (String text : planted) {
            if (ruleIdleEquality("planted.kt", text + "\n").isEmpty()) {
                System.err.println("SELFTEST: rule Z missed " + text);
                failures++;
            }
        }
        for (String text : clean) {
            if (!ruleIdleEquality("clean.kt", text + "\n").isEmpty()) {
                System.err.println("SELFTEST: rule Z flagged " + text);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule Z (TimedOut.Idle equality): planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /**
     * The sealed answers of :quic whose groups are closed for good and whose details may grow in any version: a detail of each. A name of a
     * group inside a group (`Network.Gone`) is no detail.
     */
    static final String GROWING_DETAIL =
        "(?:QuicConnectionEnd\\.(?:Closed\\.(?:ByUs|ByPeer)\\.[A-Z]\\w*|Network\\.Gone\\.[A-Z]\\w*|Network\\.(?!Gone\\b)[A-Z]\\w*"
            + "|Refused\\.(?:Certificate|BySystem)\\.[A-Z]\\w*|Refused\\.(?!(?:Certificate|BySystem)\\b)[A-Z]\\w*|TimedOut\\.[A-Z]\\w*)"
            + "|QuicRefusal\\.Option\\.(?:Trust|ClientAuth)\\.[A-Z]\\w*|QuicRefusal\\.Option\\.(?!(?:Trust|ClientAuth)\\b)[A-Z]\\w*"
            + "|QuicRefusal\\.(?!Option\\b)[A-Z]\\w*\\.[A-Z]\\w*|QuicError\\.[A-Z]\\w*)";
    static final Pattern DETAIL_BRANCH = Pattern.compile("(?:(?<![!\\w])is\\s+" + GROWING_DETAIL + "\\b|(?:^|[\\n,])\\s*" + GROWING_DETAIL + "\\s*(?=,|->))");
    static final Pattern WHEN_BODY = Pattern.compile("\\bwhen\\s*(?:\\([^{}]*\\)\\s*)?\\{");
    static final Pattern ELSE_BRANCH = Pattern.compile("\\belse\\s*->");

    /**
     * Z: a published module other than :quic that names a detail of a growing answer in a `when` without `else`. A module is not compiled
     * again with the app that uses it, so a detail added later would reach a `when` that has no branch for it. Match groups, or keep an `else`.
     */
    static List<Finding> ruleDetailWithoutElse(String path, String text) {
        List<Finding> out = new ArrayList<>();
        if (path.startsWith("quic/") || !path.matches("(?:[^/]+/)?src/\\w*[mM]ain/.*") || !text.contains("Quic")) return out;
        String code = strip(text);
        Matcher when = WHEN_BODY.matcher(code);
        while (when.find()) {
            StringBuilder own = new StringBuilder();
            int depth = 1;
            for (int i = when.end(); i < code.length() && depth > 0; i++) {
                char c = code.charAt(i);
                if (c == '{' || c == '(') depth++;
                if (depth == 1) own.append(c);
                if (c == '}' || c == ')') depth--;
            }
            if (!DETAIL_BRANCH.matcher(own).find() || ELSE_BRANCH.matcher(own).find()) continue;
            int line = 1 + (int) code.substring(0, when.start()).chars().filter(c -> c == '\n').count();
            out.add(new Finding(path, line, "Z", "a `when` over details that may grow, without `else`: match the groups or keep an `else`"));
        }
        return out;
    }

    static int selfTestDetailWithoutElse() {
        int failures = 0;
        List<String> planted = List.of(
            "val a = when (end) {\n    is QuicConnectionEnd.TimedOut.Idle -> 1\n    is QuicConnectionEnd.Network -> 2\n}",
            "val a = when (end) {\n    QuicConnectionEnd.Network.Gone.NoNetwork, QuicConnectionEnd.Network.Gone.NoPathLeft -> 1\n    is QuicConnectionEnd.Closed -> 2\n}",
            "val a = when (why) {\n    is QuicRefusal.InUse.Channel -> when (x) {\n        else -> 1\n    }\n    is QuicRefusal.Option -> 2\n}");
        List<String> clean = List.of(
            "val a = when (end) {\n    is QuicConnectionEnd.TimedOut.Idle -> 1\n    else -> 2\n}",
            "val a = when (end) {\n    is QuicConnectionEnd.Network.Gone -> 1\n    is QuicConnectionEnd.Refused.Certificate -> 2\n    is QuicConnectionEnd.Crashed -> 3\n}",
            "val a = when (why) {\n    is Cause.Lost -> QuicConnectionEnd.Network.Gone.NoNetwork\n    is Cause.Idle -> f(QuicConnectionEnd.TimedOut.Idle(x))\n}",
            "val a = when (end) {\n    is Cause.Close -> error !is QuicError.NoError\n    is Cause.Idle -> true\n}");
        for (String text : planted) {
            if (ruleDetailWithoutElse("http3/src/commonMain/kotlin/A.kt", text + "\n").size() != 1) {
                System.err.println("SELFTEST: rule Z (detail without else) missed " + text);
                failures++;
            }
        }
        for (String text : clean) {
            if (!ruleDetailWithoutElse("http3/src/commonMain/kotlin/A.kt", text + "\n").isEmpty()) {
                System.err.println("SELFTEST: rule Z (detail without else) flagged " + text);
                failures++;
            }
        }
        if (!ruleDetailWithoutElse("http3/src/commonTest/kotlin/A.kt", planted.get(0)).isEmpty() || !ruleDetailWithoutElse("quic/src/commonMain/kotlin/A.kt", planted.get(0)).isEmpty()) {
            System.err.println("SELFTEST: rule Z (detail without else) read a test or :quic itself");
            failures++;
        }
        if (failures == 0) System.out.println("  rule Z (a growing detail without else): planted 3/3, clean 4/4");
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------
    // fact: an observable event is a Fact. `Observed` (com.ditchoom.sansio) is what an Observer sees; every class or object
    // that implements it, directly or through a sealed parent (`SocketObserved`, `QuicObserved`, an app's `ChatObserved`),
    // extends `Fact`, whose toString is final and goes through a FactWriter that takes no plain String, and declares no
    // toString of its own. Any source set, tests included: a test event printing itself bypasses the same rule.
    // ------------------------------------------------------------------------------------------------------------

    /** One class, object or interface of a source: its direct supertypes (simple names) and whether its own body declares toString. */
    record FactDecl(String path, int line, String kind, String name, List<String> supers, boolean ownToString, boolean seesObserved) {}

    static final Pattern DECL_START = Pattern.compile("(?<![\\w.])(?:(class|object|interface)\\s+(\\w+)|object\\s*(?=:))");
    static final Pattern OBSERVED_IMPORT = Pattern.compile("(?m)^import\\s+com\\.ditchoom\\.sansio\\.(Observed|Traced)\\s*$");
    static final Pattern SANSIO_PACKAGE = Pattern.compile("(?m)^package\\s+com\\.ditchoom\\.sansio\\s*$");
    static final Pattern OWN_TO_STRING = Pattern.compile("override\\s+fun\\s+toString\\s*\\(");

    static List<FactDecl> declsOf(Source source) {
        String code = strip(source.text());
        boolean sees = OBSERVED_IMPORT.matcher(code).find() || SANSIO_PACKAGE.matcher(code).find();
        List<FactDecl> out = new ArrayList<>();
        Matcher m = DECL_START.matcher(code);
        while (m.find()) {
            String kind = m.group(1) == null ? "object" : m.group(1);
            String name = m.group(2) == null ? "<anonymous>" : m.group(2);
            int i = m.end();
            int parens = 0;
            int angles = 0;
            int colon = -1;
            int end = code.length();
            boolean body = false;
            for (int k = i; k < code.length(); k++) {
                char c = code.charAt(k);
                if (c == '(') parens++;
                else if (c == ')') parens--;
                else if (c == '<') angles++;
                else if (c == '>' && angles > 0 && code.charAt(k - 1) != '-') angles--;
                else if (parens == 0 && angles == 0) {
                    if (c == ':' && colon < 0 && code.charAt(k + 1) != ':') colon = k + 1;
                    else if (c == '{') { end = k; body = true; break; }
                    else if (c == '}' || c == '=') { end = k; break; }
                    else if (c == '\n' && code.startsWith("\n", k + 1) || c == '\n' && code.substring(k + 1).matches("(?s)\\s*\\n.*")) { end = k; break; }
                }
                if (parens < 0) { end = k; break; }
            }
            List<String> supers = new ArrayList<>();
            if (colon >= 0 && colon < end) {
                int depth = 0;
                StringBuilder piece = new StringBuilder();
                String list = code.substring(colon, end);
                for (int k = 0; k <= list.length(); k++) {
                    char c = k < list.length() ? list.charAt(k) : ',';
                    if (c == '(' || c == '<') depth++;
                    else if ((c == ')' || c == '>') && depth > 0) depth--;
                    if (c == ',' && depth == 0) {
                        String t = piece.toString().strip().split("[\\s(<]")[0];
                        if (!t.isEmpty()) supers.add(t.substring(t.lastIndexOf('.') + 1));
                        piece.setLength(0);
                    } else piece.append(c);
                }
            }
            boolean own = false;
            if (body) {
                int depth = 0;
                for (int k = end; k < code.length(); k++) {
                    char c = code.charAt(k);
                    if (c == '{') depth++;
                    else if (c == '}') {
                        depth--;
                        if (depth == 0) break;
                    } else if (depth == 1 && c == 'o' && OWN_TO_STRING.matcher(code).region(k, code.length()).lookingAt()) {
                        own = true;
                        break;
                    }
                }
            }
            out.add(new FactDecl(source.path(), lineOf(code, m.start()), kind, name, supers, own, sees));
        }
        return out;
    }

    static List<Finding> ruleFacts(List<Source> sources) {
        List<FactDecl> decls = new ArrayList<>();
        for (Source source : sources) decls.addAll(declsOf(source));
        Set<String> family = new HashSet<>();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (FactDecl d : decls) {
                if (!d.kind().equals("interface") || family.contains(d.name())) continue;
                if (d.supers().stream().anyMatch(t -> t.equals("Observed") || t.equals("Traced") ? d.seesObserved() : family.contains(t))) grew |= family.add(d.name());
            }
        }
        List<Finding> out = new ArrayList<>();
        for (FactDecl d : decls) {
            if (d.kind().equals("interface") || d.name().equals("Fact") || d.name().equals("TraceFact")) continue;
            boolean observable = d.supers().stream().anyMatch(t -> t.equals("Observed") || t.equals("Traced") ? d.seesObserved() : family.contains(t));
            if (!observable) continue;
            if (!d.supers().contains("Fact") && !d.supers().contains("TraceFact")) out.add(new Finding(d.path(), d.line(), "fact", d.name() + " is observable and not a Fact or a TraceFact"));
            if (d.ownToString()) out.add(new Finding(d.path(), d.line(), "fact", d.name() + " writes its own toString; a Fact prints through write"));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------
    // failure: every concrete type that is a `Failure` (directly, or through a sealed parent such as `HttpFailure`)
    // prints itself: a fact prints a failure through its toString, so a leaf without one prints `Name@1f3a`, and a toString
    // that interpolates a message or a cause prints whatever that text names. Production sources only. A leaf that holds
    // foreign text implements `Described` and puts it as a `Foreign`, which the line's disclosure decides.
    // ------------------------------------------------------------------------------------------------------------

    static final Set<String> FAILURE_ROOTS = Set.of("Failure", "RefusedDial");
    static final Pattern FAILURE_IMPORT = Pattern.compile("(?m)^import\\s+com\\.ditchoom\\.outcome\\.(Failure|RefusedDial)\\s*$");
    static final Pattern OUTCOME_PACKAGE = Pattern.compile("(?m)^package\\s+com\\.ditchoom\\.outcome\\s*$");
    static final Pattern TEXT_IN_TO_STRING = Pattern.compile("\\$\\{?\\w*(message|cause|detail|raw)\\b(?!::)|\\.message\\b");

    static boolean isProductionPath(String path) {
        String[] parts = path.split("/");
        return parts.length >= 4 && parts[1].equals("src") && isProductionSet(parts[2]) && path.endsWith(".kt")
            || parts.length >= 3 && parts[0].equals("src") && isProductionSet(parts[1]) && path.endsWith(".kt");
    }

    static String keyOf(FactDecl d) {
        return d.path() + "#" + d.name() + ":" + d.line();
    }

    /** The declarations a parent name means to [d]: the one in its own file if there is one, else every one of that name. */
    static List<FactDecl> resolve(String parent, FactDecl d, List<FactDecl> decls) {
        List<FactDecl> same = new ArrayList<>();
        List<FactDecl> all = new ArrayList<>();
        for (FactDecl p : decls) {
            if (!p.name().equals(parent)) continue;
            all.add(p);
            if (p.path().equals(d.path())) same.add(p);
        }
        return same.isEmpty() ? all : same;
    }

    static boolean isFailure(FactDecl d, List<FactDecl> decls, Set<String> family) {
        for (String parent : d.supers()) {
            if (FAILURE_ROOTS.contains(parent) && d.seesObserved()) return true;
            for (FactDecl p : resolve(parent, d, decls)) if (family.contains(keyOf(p))) return true;
        }
        return false;
    }

    /** Whether a class above [d] (a sealed or abstract class, not an interface) declares the toString [d] prints with. */
    static boolean inheritsToString(FactDecl d, List<FactDecl> decls, Set<String> seen) {
        for (String parent : d.supers()) {
            if (!seen.add(parent)) continue;
            for (FactDecl p : decls) {
                if (!p.name().equals(parent)) continue;
                if (p.kind().equals("class") && p.ownToString() || inheritsToString(p, decls, seen)) return true;
            }
        }
        return false;
    }

    /** Whether the declaration on 1-based [line] of [lines] carries `@Value`, on its own line or among the annotations directly above it. */
    static boolean valueAnnotated(String[] lines, int line) {
        Pattern p = Pattern.compile("@Value\\b(?!\\.)");
        if (Pattern.compile("@Value\\b(?!\\.).*\\b(class|object)\\b").matcher(lines[line - 1]).find()) return true;
        for (int i = line - 2; i >= 0 && lines[i].strip().startsWith("@"); i--) if (p.matcher(lines[i]).find()) return true;
        return false;
    }

    static List<Finding> ruleFailures(List<Source> sources) {
        List<FactDecl> decls = new ArrayList<>();
        Map<String, String[]> lines = new HashMap<>();
        for (Source source : sources) {
            if (!isProductionPath(source.path())) continue;
            String code = strip(source.text());
            boolean outcome = FAILURE_IMPORT.matcher(code).find() || OUTCOME_PACKAGE.matcher(code).find();
            for (FactDecl d : declsOf(source)) decls.add(new FactDecl(d.path(), d.line(), d.kind(), d.name(), d.supers(), d.ownToString(), outcome));
            lines.put(source.path(), source.text().split("\n", -1));
        }
        Set<String> family = new HashSet<>();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (FactDecl d : decls) {
                if (family.contains(keyOf(d))) continue;
                if (isFailure(d, decls, family)) grew |= family.add(keyOf(d));
            }
        }
        List<Finding> out = new ArrayList<>();
        for (FactDecl d : decls) {
            if (d.kind().equals("interface") || FAILURE_ROOTS.contains(d.name())) continue;
            if (!family.contains(keyOf(d))) continue;
            String[] own = lines.get(d.path());
            if (own[d.line() - 1].matches(".*\\bdata\\s+(class|object)\\b.*") || d.kind().equals("class") && own[d.line() - 1].contains("enum class")) continue;
            // A `@Value` class has the toString Poko generates, as a data class has its own.
            if (valueAnnotated(own, d.line())) continue;
            if (!d.ownToString() && inheritsToString(d, decls, new HashSet<>())) continue;
            if (!d.ownToString()) {
                out.add(new Finding(d.path(), d.line(), "failure", d.name() + " is a Failure and declares no toString: a fact prints it through toString"));
                continue;
            }
            String[] raw = lines.get(d.path());
            for (int i = d.line() - 1; i < raw.length; i++) {
                if (!raw[i].contains("override fun toString")) continue;
                String text = raw[i] + (i + 1 < raw.length ? raw[i + 1] : "");
                if (TEXT_IN_TO_STRING.matcher(text).find()) {
                    out.add(new Finding(d.path(), i + 1, "failure", d.name() + " prints a message or a cause from toString: put it as a Foreign in describe"));
                }
                break;
            }
        }
        return out;
    }

    static int selfTestFailures() {
        int failures = 0;
        String outcome = "import com.ditchoom.outcome.Failure\n";
        String path = "http/src/commonMain/kotlin/F.kt";
        List<List<Source>> planted = List.of(
            List.of(new Source(path, outcome + "class Bare : Failure")),
            List.of(new Source(path, outcome + "sealed interface HttpFailure : Failure\n\nclass Leaf(val a: Int) : HttpFailure {\n}")),
            List.of(new Source(path, "import com.ditchoom.outcome.RefusedDial\nclass Leaf(val cause: Throwable) : RefusedDial {\n    override fun toString(): String = \"Failure/Leaf(cause=$cause)\"\n}")),
            List.of(new Source("outcome/src/commonMain/kotlin/O.kt", "package com.ditchoom.outcome\nclass Leaf : Failure")),
            List.of(new Source(path, outcome + "@Value\nclass Gone(val n: Int) : Failure\nclass Leaf(val n: Int) : Failure")));
        List<List<Source>> clean = List.of(
            List.of(new Source(path, outcome + "class Leaf(val n: Int) : Failure {\n    override fun toString(): String = \"Failure/Leaf(n=$n)\"\n}")),
            List.of(new Source(path, "class Leaf : Failure")),
            List.of(new Source("http/src/commonTest/kotlin/F.kt", outcome + "class Bare : Failure")),
            List.of(new Source(path, outcome + "interface Parent : Failure")),
            List.of(new Source(path, outcome + "sealed interface P : Failure\n\nobject Leaf : P {\n    override fun toString(): String = \"Failure/Leaf\"\n}")),
            List.of(new Source(path, outcome + "@Value\nclass Leaf(val n: Int) : Failure")),
            List.of(new Source(path, outcome + "@Value\n@ConsistentCopyVisibility\nclass Leaf internal constructor(val n: Int) : Failure")));
        for (int i = 0; i < planted.size(); i++) {
            if (ruleFailures(planted.get(i)).isEmpty()) {
                System.err.println("SELFTEST: rule failure missed " + planted.get(i));
                failures++;
            }
        }
        for (List<Source> sources : clean) {
            List<Finding> found = ruleFailures(sources);
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: rule failure flagged " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule failure: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    static List<Source> factScope(Path root) throws IOException {
        List<Source> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".kt")).sorted().toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                boolean skipped = false;
                for (String part : rel.split("/")) {
                    if (part.startsWith(".") || part.equals("build") || part.equals("node_modules") || part.equals("kotlin-js-store")) skipped = true;
                }
                if (!skipped) out.add(new Source(rel, Files.readString(p)));
            }
        }
        return out;
    }

    static int selfTestFacts() {
        int failures = 0;
        String sees = "import com.ditchoom.sansio.Observed\n";
        String family = sees + "sealed interface HttpObserved : Observed\n";
        List<List<Source>> planted = List.of(
            List.of(new Source("a/A.kt", sees + "class A : Observed {\n    override val level = 1\n}")),
            List.of(new Source("a/A.kt", sees + "data object A : Observed")),
            List.of(new Source("a/A.kt", family + "\ndata class CallStarted(val a: Int) : HttpObserved {\n    override val level = 1\n}")),
            List.of(new Source("a/A.kt", family), new Source("b/B.kt", "class CallEnded(\n    val a: Int,\n) : HttpObserved,\n    Other {\n}")),
            List.of(new Source("a/A.kt", family + "\nclass B : Fact(), HttpObserved {\n    override fun toString(): String = \"x\"\n}")),
            List.of(new Source("a/A.kt", sees + "val e = object : Observed {\n    override val level = 1\n}")),
            List.of(new Source("sans/S.kt", "package com.ditchoom.sansio\n\nsealed interface SessionObserved : Observed\n\nclass Changed(val a: Int) : SessionObserved {\n}")));
        List<List<Source>> clean = List.of(
            List.of(new Source("a/A.kt", family + "\nclass A : Fact(), HttpObserved {\n    override fun write(out: FactWriter) = Unit\n}")),
            List.of(new Source("a/A.kt", family), new Source("b/B.kt", "class CallEnded(\n    val a: Int,\n) : Fact(),\n    HttpObserved {\n    override fun write(out: FactWriter) = Unit\n}")),
            List.of(new Source("n/N.kt", "sealed interface InternetAccess {\n    sealed interface Observed : InternetAccess\n\n    data object Confirmed : Observed\n}")),
            List.of(new Source("s/F.kt", "package com.ditchoom.sansio\n\nabstract class Fact : Observed {\n    final override fun toString(): String = \"\"\n}")),
            List.of(new Source("a/A.kt", family + "\nclass A : Fact(), HttpObserved {\n    class Inner {\n        override fun toString(): String = \"i\"\n    }\n\n    override fun write(out: FactWriter) = Unit\n}")),
            List.of(new Source("a/A.kt", sees + "class Totals(val n: Int) {\n    override fun toString(): String = \"n=$n\"\n}")));
        for (List<Source> sources : planted) {
            if (ruleFacts(sources).isEmpty()) {
                System.err.println("SELFTEST: rule fact missed " + sources);
                failures++;
            }
        }
        for (List<Source> sources : clean) {
            List<Finding> found = ruleFacts(sources);
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: rule fact flagged " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule fact: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /** The modules whose tests open QUIC connections. */
    static final List<String> QUIC_MODULES = List.of(
        "quic", "quic-quiche", "quic-quiche-sim", "http3", "webtransport", "testsuite");

    /** A raw runner: called bare or fully qualified, not a member of some other receiver. */
    static final Pattern RAW_RUNNER = Pattern.compile(
        "(?:(?<![.\\w])|(?<=kotlinx\\.coroutines\\.)|(?<=kotlinx\\.coroutines\\.test\\.))(runBlocking|runTest)\\b");

    /**
     * Tests the module :http3 had before :socket-http3 merged into it: they drive QPACK's pure state machines under
     * kotlinx's virtual time, with no QUIC connection and no clock to record. And QPACK's Lincheck models: the checker runs
     * each interleaving itself, with no connection either, and a recorder inside it would be part of what it explores.
     */
    static final Set<String> RECORDED_EXEMPT = Set.of(
        "http3/src/commonTest/kotlin/com/ditchoom/http/h3/QpackReferenceTests.kt",
        "http3/src/jvmTest/kotlin/com/ditchoom/http/h3/QpackDriverLincheckTest.kt");

    /**
     * Whether [path] (relative to the repository root) is QUIC test code: any source set of a QUIC module that is not a
     * production one (`*Main`), and :testsuite's commonMain, which holds the shared suites.
     */
    static boolean inRecordedScope(String path) {
        String[] parts = path.replace('\\', '/').split("/");
        if (RECORDED_EXEMPT.contains(path)) return false;
        if (parts.length < 4 || !QUIC_MODULES.contains(parts[0]) || !parts[1].equals("src") || !path.endsWith(".kt")) return false;
        String set = parts[2];
        if (isProductionSet(set)) return parts[0].equals("testsuite") && set.equals("commonMain");
        return kindOfSet(set) == Kind.TEST;
    }

    static List<Path> recordedScope(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String module : QUIC_MODULES) {
            Path src = root.resolve(module).resolve("src");
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> walk = Files.walk(src)) {
                walk.filter(p -> inRecordedScope(root.relativize(p).toString())).sorted().forEach(out::add);
            }
        }
        return out;
    }

    /**
     * R: QUIC test code calls no raw `runBlocking` or `runTest`. Every test that runs coroutines goes through
     * `recordedTest` or `recordedBlocking` (directly or through a helper built on them), which keep the flight recording
     * of every connection the test touches and write and name the files when it fails.
     */
    static List<Finding> ruleRecorded(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inRecordedScope(path)) return out;
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (code[i].strip().startsWith("import ")) continue;
            if (RAW_RUNNER.matcher(code[i]).find()) out.add(new Finding(path, i + 1, "R", raw[i]));
        }
        return out;
    }

    /** Directories at the repository root that hold a `src` tree and publish nothing. */
    static final Set<String> UNPUBLISHED = Set.of("quic-quiche-sim", "ios-probe", "js-slice", "js-check", "benchmarks", "buildSrc", "test-harness", "api-prototype");

    /**
     * Published, but every public declaration is an opt-in internal API between the transports (`@InternalIoApi`),
     * never a result an application compares: rule K's equality promise is not theirs to keep.
     */
    static final Set<String> TRANSPORT_INTERNAL = Set.of("io-loop");

    /**
     * Production sources that draw from a seeded generator by design, each with what its seed decides: the fault
     * schedule of :testkit's test pipe (which datagrams a test's link drops, delays or reorders).
     */
    static final List<String> SEEDED_BY_DESIGN = List.of("testkit/src/commonMain/kotlin/com/ditchoom/testkit/fault/");

    /** A generator a caller can seed or replace, as a type, a constructor or an import; and a seed given to a secure one. */
    static final Pattern SEEDABLE = Pattern.compile(
        "\\bkotlin\\.random\\b|\\bjava\\.util\\.(?:Random|SplittableRandom)\\b"
            + "|(?<![\\w.])(?:Random|SplittableRandom|ThreadLocalRandom)\\b"
            + "|\\.setSeed\\s*\\(|\\bSecureRandom\\s*\\(\\s*[^)\\s]");

    /** What an API dump must not hold: a generator in a signature, or the simulation module's seeding API. */
    static final Pattern DUMPED = Pattern.compile(
        "kotlin/random/Random|kotlin\\.random/Random|java/util/Random|QuicheRandomPin|QuicheEntropy|QuicheSimLibrary");

    /** Whether [path] (relative to the repository root, `/`-separated) is a production source or an API dump G reads. */
    static boolean inGeneratorScope(String path) {
        String[] parts = path.split("/");
        if (UNPUBLISHED.contains(parts[0])) return false;
        if (path.endsWith(".api")) return List.of(parts).contains("api");
        if (!path.endsWith(".kt") && !path.endsWith(".java")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        if (parts.length < src + 3 || !parts[src].equals("src")) return false;
        String set = parts[src + 1];
        if (!isProductionSet(set)) return false;
        for (String allowed : SEEDED_BY_DESIGN) if (path.startsWith(allowed)) return false;
        return true;
    }

    static List<Path> generatorScope(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        tops.add(root.resolve("api"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                tops.add(module.resolve("src"));
                tops.add(module.resolve("api"));
            }
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                walk.filter(Files::isRegularFile)
                    .filter(p -> inGeneratorScope(root.relativize(p).toString().replace('\\', '/')))
                    .sorted()
                    .forEach(out::add);
            }
        }
        return out;
    }

    /**
     * G: nothing a published module ships can be handed a seed or another generator. Connection ids, stateless-reset
     * tokens and token keys draw from the platform's secure source through one final class that takes neither, so a
     * production source names no `kotlin.random.Random`, `java.util.Random`, `SplittableRandom` or `ThreadLocalRandom`
     * and seeds no `SecureRandom`; an API dump has no generator in a signature and none of the seeding API.
     */
    static List<Finding> ruleGenerator(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inGeneratorScope(path)) return out;
        boolean dump = path.endsWith(".api");
        String[] raw = source.split("\n", -1);
        String[] code = dump ? raw : strip(source).split("\n", -1);
        Pattern pattern = dump ? DUMPED : SEEDABLE;
        for (int i = 0; i < code.length; i++) {
            if (pattern.matcher(code[i]).find()) out.add(new Finding(path, i + 1, "G", raw[i]));
        }
        out.addAll(entropyConstructors(path, dump, raw, code));
        return out;
    }

    /** The one entropy source's class declaration, in a source: its name must be followed by a private constructor that takes nothing. */
    static final Pattern ENTROPY_CLASS = Pattern.compile("\\bclass\\s+SystemEntropy\\b(?!\\s+private\\s+(?:actual\\s+)?constructor\\s*\\(\\s*\\))");

    /** The entropy source's class opened in an API dump (its companion is another class, so `SystemEntropy` ends the name). */
    static final Pattern ENTROPY_DUMPED_CLASS = Pattern.compile("\\bclass\\s+(?:\\S*[/.])?SystemEntropy\\s*(?:\\{|$)");

    /** A constructor a dump lists: the one source of entropy has none a caller can reach. */
    static final Pattern DUMPED_CONSTRUCTOR = Pattern.compile("<init>");

    /**
     * G, the one entropy source: `SystemEntropy` is the only place the library's ids, tokens and keys are drawn from, so its class must
     * not gain a constructor a caller can reach (one that takes a seed, a generator or nothing at all). In a source the class is declared
     * with `private constructor()`; in an API dump the class lists no constructor.
     */
    static List<Finding> entropyConstructors(String path, boolean dump, String[] raw, String[] code) {
        List<Finding> out = new ArrayList<>();
        if (!dump) {
            for (int i = 0; i < code.length; i++) {
                if (ENTROPY_CLASS.matcher(code[i]).find()) out.add(new Finding(path, i + 1, "G", raw[i]));
            }
            return out;
        }
        int inside = -1;
        int indent = 0;
        for (int i = 0; i < raw.length; i++) {
            String line = raw[i];
            int lead = line.length() - line.stripLeading().length();
            if (inside < 0) {
                if (ENTROPY_DUMPED_CLASS.matcher(line).find()) {
                    inside = i;
                    indent = lead;
                }
            } else if (line.strip().equals("}") && lead == indent) {
                inside = -1;
            } else if (DUMPED_CONSTRUCTOR.matcher(line).find()) {
                out.add(new Finding(path, i + 1, "G", line));
            }
        }
        return out;
    }

    /** One class, object or interface declaration: its modifiers, name, supertypes, and whether every enclosing declaration is public too. */
    record TypeDecl(String path, int line, String mods, String kind, String name, String supers, boolean pub) {
        boolean has(String modifier) {
            return Pattern.compile("\\b" + modifier + "\\b").matcher(mods).find();
        }
    }

    static final Pattern TYPE_DECL = Pattern.compile(
        "((?:(?:public|internal|private|protected|data|sealed|abstract|open|enum|value|inline|fun|annotation|expect|actual|companion|inner|const|external)\\s+)*)"
            + "\\b(class|object|interface)\\s+(\\w+)");

    /** Whether [path] (relative to the repository root, `/`-separated) is a Kotlin production source of a published module. */
    static boolean inDataScope(String path) {
        String[] parts = path.split("/");
        if (UNPUBLISHED.contains(parts[0]) || SANS_IO_MODULES.contains(parts[0]) || TRANSPORT_INTERNAL.contains(parts[0])
            || !path.endsWith(".kt")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        if (parts.length < src + 3 || !parts[src].equals("src")) return false;
        return isProductionSet(parts[src + 1]);
    }

    static List<Source> dataScope(Path root) throws IOException {
        List<Source> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    if (inDataScope(rel)) out.add(new Source(rel, Files.readString(p)));
                }
            }
        }
        return out;
    }

    /** Every type declaration of a file, in order, each with the visibility its enclosing declarations leave it. */
    static List<TypeDecl> typeDecls(String path, String source) {
        String s = strip(source);
        List<TypeDecl> out = new ArrayList<>();
        Map<Integer, Matcher> starts = new HashMap<>();
        for (Matcher found = TYPE_DECL.matcher(s); found.find(); ) starts.put(found.start(), TYPE_DECL.matcher(s).region(found.start(), s.length()));
        // braces still open: the depth each opened at, and whether the declaration it belongs to is public
        Deque<int[]> open = new ArrayDeque<>();
        int depth = 0;
        int i = 0;
        int n = s.length();
        while (i < n) {
            Matcher m = starts.get(i);
            if (m != null && m.lookingAt()) {
                String mods = m.group(1);
                boolean enclosing = open.stream().allMatch(e -> e[1] == 1);
                boolean pub = enclosing && !Pattern.compile("\\b(internal|private|protected)\\b").matcher(mods).find();
                int j = skipBlank(s, m.end());
                if (j < n && s.charAt(j) == '<') j = skipBlank(s, matchingAngle(s, j) + 1);
                Matcher ctor = Pattern.compile("\\G(?:(?:public|internal|private|protected)\\s+)?(?:constructor\\s*)?\\(").matcher(s);
                if (m.group(2).equals("class") && ctor.region(j, n).find()) j = skipBlank(s, matchingParen(s, ctor.end() - 1) + 1);
                int end = j;
                String supers = "";
                if (j < n && s.charAt(j) == ':') {
                    int e = j + 1;
                    int d = 0;
                    while (e < n) {
                        char ch = s.charAt(e);
                        if (ch == '(' || ch == '<' || ch == '[') d++;
                        else if (ch == ')' || ch == '>' || ch == ']') d--;
                        else if (ch == '{' && d == 0) break;
                        else if (ch == '\n' && d == 0) {
                            String before = s.substring(j + 1, e).stripTrailing();
                            String after = s.substring(e + 1).stripLeading();
                            if (!before.endsWith(",") && !after.startsWith(",")) break;
                        }
                        e++;
                    }
                    supers = s.substring(j + 1, e);
                    end = e;
                }
                out.add(new TypeDecl(path, lineOf(s, i), mods, m.group(2), m.group(3), supers, pub));
                int b = skipBlank(s, end);
                if (b < n && s.charAt(b) == '{') {
                    depth++;
                    open.push(new int[] {depth, pub ? 1 : 0});
                    i = b + 1;
                } else i = end;
                continue;
            }
            char c = s.charAt(i);
            if (c == '{') {
                depth++;
                open.push(new int[] {depth, 1});
            } else if (c == '}') {
                if (!open.isEmpty() && open.peek()[0] == depth) open.pop();
                depth--;
            }
            i++;
        }
        return out;
    }

    static int skipBlank(String s, int from) {
        int i = from;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    /** The simple names a supertype list names, without arguments, constructor calls or qualifiers. */
    static Set<String> supertypeNames(String supers) {
        Set<String> out = new HashSet<>();
        int d = 0;
        StringBuilder item = new StringBuilder();
        for (char c : (supers + ",").toCharArray()) {
            if (c == '(' || c == '<') d++;
            if (c == ')' || c == '>') d--;
            if (c == ',' && d == 0) {
                String name = item.toString().split(" by ")[0].replaceAll("[(<].*", "").strip();
                if (!name.isEmpty()) out.add(name.substring(name.lastIndexOf('.') + 1));
                item.setLength(0);
            } else item.append(c);
        }
        return out;
    }

    static boolean hasPublicSealed(List<Source> sources) {
        for (Source s : sources) for (TypeDecl d : typeDecls(s.path(), s.text())) if (d.pub() && d.has("sealed")) return true;
        return false;
    }

    /** Whether [d] is marked `@InternalSocketApi`, `@InternalIoApi` or `@EngineApi` in the three lines above it (or on its own line). */
    static boolean internalSeam(TypeDecl d, Map<String, String> texts) {
        String[] lines = texts.getOrDefault(d.path(), "").split("\\n", -1);
        for (int i = Math.max(0, d.line() - 4); i < Math.min(lines.length, d.line()); i++) {
            if (lines[i].contains("@InternalSocketApi") || lines[i].contains("@InternalIoApi") || lines[i].contains("@EngineApi")) return true;
        }
        return false;
    }

    static final Pattern OUTCOME_IMPORT = Pattern.compile("(?m)^import com\\.ditchoom\\.outcome\\.(\\w+)$");

    static final Pattern OPTIONS_NAME = Pattern.compile("(Options|Config|Configuration)$|^(H1|H2|Http)(Server)?Settings$|^(WebTransport|Pool|Head|Share)Limits$|^(FlowControl|QuicAbortCodes)$");

    /** What follows an options class's name when its primary constructor is not public: `private constructor` or `internal constructor`, or no primary constructor. */
    static final Pattern NON_PUBLIC_CONSTRUCTOR = Pattern.compile("^\\s*(<[^>]*>)?\\s*(?:(?:private|internal|protected)\\s+constructor\\b|[:{]|$)");

    static final Pattern THROWABLE = Pattern.compile("Exception|Throwable|\\bError\\b");

    /**
     * K: a public variant of a public sealed type has the equality a caller's `assertEquals` and `when` expect, and no `copy` and no
     * `componentN` (a field added later would change both, and reorder the second silently). So it is a `data object` (no fields),
     * a `value class` (one field), or a final class marked `@Value` (fields: Poko generates equals, hashCode and toString and
     * nothing else). A `data class` fails, and so do an enum and a plain class or object. Exempt: failures that are exceptions (an
     * exception's identity is its stack, not its fields), handles marked `@Handle` (identity is the object) and `@ProtocolMessage` and `@UnknownVariant` wire
     * messages (buffer-codec's processor generates their codec and accepts only a `data class` or `data object` there).
     *
     * K-options: a public type named `...Options`, `...Config`, `...Configuration` (and the HTTP settings `H1Settings`, `H1ServerSettings`, `H2Settings` and `HttpSettings`, the limits `WebTransportLimits`, `PoolLimits`, `HeadLimits` and `ShareLimits`, and QUIC's `FlowControl` and `QuicAbortCodes`) is never a `data class`, sealed
     * variant or not, and its primary constructor is never public: it has a private constructor and `with` functions, so a new
     * setting never changes a compiled caller. (Not matched by name: `...Limits` and `...Budget`, and a parsed peer's `Http3Settings`: these are readings or budgets,
     * not settings a caller makes.)
     */
    static List<Finding> ruleDataVariants(List<Source> sources) {
        List<TypeDecl> all = new ArrayList<>();
        Map<String, String> texts = new HashMap<>();
        for (Source s : sources) {
            all.addAll(typeDecls(s.path(), s.text()));
            texts.put(s.path(), s.text());
        }
        Map<String, List<TypeDecl>> sealed = new HashMap<>();
        for (TypeDecl d : all) if (d.pub() && d.has("sealed")) sealed.computeIfAbsent(d.name(), k -> new ArrayList<>()).add(d);
        // A name imported from :outcome is outcome's open type, whatever sealed type elsewhere shares its name.
        Map<String, Set<String>> fromOutcome = new HashMap<>();
        for (Source s : sources) {
            var m = OUTCOME_IMPORT.matcher(s.text());
            while (m.find()) fromOutcome.computeIfAbsent(s.path(), k -> new HashSet<>()).add(m.group(1));
        }
        List<Finding> out = new ArrayList<>();
        for (TypeDecl d : all) {
            if (!d.pub() || d.kind().equals("interface") || d.has("sealed") || d.has("companion")) continue;
            Set<String> parents = new HashSet<>(supertypeNames(d.supers()));
            parents.retainAll(sealed.keySet());
            parents.removeAll(fromOutcome.getOrDefault(d.path(), Set.of()));
            if (parents.isEmpty() || THROWABLE.matcher(d.supers()).find() || throwableAncestor(parents, sealed, new HashSet<>())) continue;
            // An opt-in API between our modules (`@Internal...`) or for authors of engines (`@EngineApi`) is never a result an application compares:
            // K's equality promise is not its to keep.
            if (internalSeam(d, texts) || parents.stream().anyMatch(p -> sealed.get(p).stream().anyMatch(s -> internalSeam(s, texts)))) continue;
            if (d.kind().equals("object") ? d.has("data") : !d.has("data") && (d.has("value") || annotatedWith(d, texts, "Value"))) continue;
            if (isHandle(d, texts) || annotatedWith(d, texts, "ProtocolMessage") || annotatedWith(d, texts, "UnknownVariant")) continue;
            out.add(new Finding(d.path(), d.line(), "K", d.mods().strip() + " " + d.kind() + " " + d.name()));
        }
        for (TypeDecl d : all) {
            if (d.pub() && d.has("data") && d.kind().equals("class") && OPTIONS_NAME.matcher(d.name()).find()) {
                out.add(new Finding(d.path(), d.line(), "K-options", d.mods().strip() + " " + d.kind() + " " + d.name()));
            } else if (d.pub() && !d.has("data") && d.kind().equals("class") && !d.has("sealed") && !d.has("enum") && !d.has("annotation")
                && OPTIONS_NAME.matcher(d.name()).find() && !internalSeam(d, texts) && hasPublicPrimaryConstructor(d, texts)) {
                out.add(new Finding(d.path(), d.line(), "K-options", d.mods().strip() + " " + d.kind() + " " + d.name() + " has a public constructor"));
            }
        }
        return out;
    }

    /** Whether [d]'s primary constructor is public: the text right after its name opens a parameter list, with no `private`/`internal` before it. */
    static boolean hasPublicPrimaryConstructor(TypeDecl d, Map<String, String> texts) {
        String[] lines = texts.getOrDefault(d.path(), "").split("\\n", -1);
        if (d.line() < 1 || d.line() > lines.length) return false;
        String line = lines[d.line() - 1];
        int at = line.indexOf("class " + d.name());
        if (at < 0) return false;
        StringBuilder rest = new StringBuilder(line.substring(at + "class ".length() + d.name().length()));
        for (int i = d.line(); i < lines.length && rest.toString().strip().isEmpty(); i++) rest.append(' ').append(lines[i].strip());
        String after = rest.toString();
        if (NON_PUBLIC_CONSTRUCTOR.matcher(after).find()) return false;
        return after.stripLeading().startsWith("(") || after.replaceFirst("^\\s*(<[^>]*>)?\\s*", "").matches("^(public\\s+)?constructor\\b.*|^\\(.*");
    }

    /**
     * Whether [d] carries `@annotation`: on its own line before the declaration, or on the lines of annotations directly above it
     * (the walk up stops at the first line that is not an annotation, so a neighbour's annotation never counts).
     */
    static boolean annotatedWith(TypeDecl d, Map<String, String> texts, String annotation) {
        String[] lines = texts.getOrDefault(d.path(), "").split("\\n", -1);
        Pattern p = Pattern.compile("@" + annotation + "\\b(?!\\.)");
        int own = d.line() - 1;
        if (own >= 0 && own < lines.length && Pattern.compile("@" + annotation + "\\b(?!\\.).*\\b(class|object)\\b").matcher(lines[own]).find()) return true;
        for (int i = own - 1; i >= 0 && lines[i].strip().startsWith("@"); i--) if (p.matcher(lines[i]).find()) return true;
        return false;
    }

    /**
     * A handle: something a caller holds and closes (a stream, a connection, the stream an early arrival carries) whose identity is
     * the object, not its fields. It says so with `@Handle`, the one marker, so a handle is found by search and never inferred from
     * a supertype or a member; a handle is exempt from K's equality (it keeps the identity equality of any class).
     */
    static boolean isHandle(TypeDecl d, Map<String, String> texts) {
        return annotatedWith(d, texts, "Handle");
    }

    static boolean throwableAncestor(Set<String> names, Map<String, List<TypeDecl>> sealed, Set<String> seen) {
        for (String name : names) {
            if (!seen.add(name)) continue;
            for (TypeDecl parent : sealed.get(name)) {
                if (THROWABLE.matcher(parent.supers()).find()) return true;
                Set<String> up = new HashSet<>(supertypeNames(parent.supers()));
                up.retainAll(sealed.keySet());
                if (throwableAncestor(up, sealed, seen)) return true;
            }
        }
        return false;
    }

    /** K's planted and clean cases. */
    static int selfTestDataVariants() {
        int failures = 0;
        String path = "quic-quiche/src/commonMain/kotlin/com/ditchoom/quic/quiche/Outcome.kt";
        Map<String, String> planted = new java.util.LinkedHashMap<>();
        planted.put("sealed interface R {\n    class Ended(val why: String) : R\n}", path);
        planted.put("public sealed interface R {\n    object Done : R\n}", "http3/src/commonMain/kotlin/A.kt");
        planted.put("sealed class R {\n    class A(val x: Int) : R()\n}", "src/commonMain/kotlin/B.kt");
        planted.put("sealed interface R {\n    data class Ended(val why: String) : R\n}", path);
        planted.put("sealed interface R {\n    @ConsistentCopyVisibility\n    data class Held internal constructor(val x: Int) : R\n}", path);
        planted.put("sealed interface R {\n    @Value\n    class A(val x: Int) : R\n    class B(val y: Int) : R\n}", path);
        planted.put("sealed interface R {\n    // @Handle\n    class Stray(val s: Int) : R\n}", path);
        planted.put("sealed interface R {\n    enum class Live : R { A, B }\n}", "network-monitor/src/commonMain/kotlin/D.kt");
        planted.put("sealed interface R {\n    sealed interface Sub : R\n    class Leaf(val x: Int) : Sub\n}", "trace/src/jvmMain/kotlin/E.kt");
        planted.put("sealed interface R\nclass Elsewhere(val x: Int) : R", "testkit/src/commonMain/kotlin/F.kt");
        planted.put("sealed interface R {\n    class Wide internal constructor(val x: Int) : R\n}", "quic-quiche/src/quicheAppleMain/kotlin/G.kt");
        for (var entry : planted.entrySet()) {
            if (ruleDataVariants(List.of(new Source(entry.getValue(), entry.getKey() + "\n"))).isEmpty()) {
                System.err.println("SELFTEST: a planted K case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = new java.util.LinkedHashMap<>();
        clean.put("sealed interface R {\n    @Value\n    class Ended(val why: String) : R\n    data object Done : R\n}", path);
        clean.put("sealed interface R {\n    @Value\n    @ConsistentCopyVisibility\n    class Held internal constructor(val x: Int) : R\n}", path);
        clean.put("sealed interface R {\n    @Value class Inline(val x: Int) : R\n}", path);
        clean.put("sealed interface R {\n    @JvmInline\n    value class Got(val x: Long) : R\n}", "udp/src/commonMain/kotlin/C.kt");
        clean.put("sealed interface R {\n    @ProtocolMessage\n    data class Wire(val x: Int) : R\n    @UnknownVariant\n    data class Other(val x: Int) : R\n}", path);
        clean.put("sealed interface R {\n    @Handle\n    class Early(val stream: Stream) : R\n}", path);
        clean.put("sealed interface R {\n    class Ended(val why: String) : R\n}", "quic-quiche-sim/src/main/kotlin/J.kt");
        clean.put("internal sealed interface R {\n    class Ended(val why: String) : R\n}", path);
        clean.put("sealed interface R {\n    internal class Ended(val why: String) : R\n    private object Hidden : R\n}", path);
        clean.put("internal class Box {\n    sealed interface R {\n        class Ended(val why: String) : R\n    }\n}", path);
        clean.put("sealed class Failure(message: String) : Exception(message) {\n    class Refused(val why: String) : Failure(why)\n}", path);
        clean.put("sealed interface R {\n    // class Fake(val x: Int) : R\n    /** class Doc : R */\n    val s get() = \"class Str : R\"\n}", path);
        clean.put("import com.ditchoom.outcome.R\nclass Leaf(val x: Int) : R\ninterface Other {\n    sealed interface R\n}", path);
        clean.put("interface Plain\nclass NotAVariant(val x: Int) : Plain", path);
        clean.put("sealed interface R {\n    class Ended(val why: String) : R\n}", "quic-quiche/src/jvmTest/kotlin/H.kt");
        clean.put("sealed interface R {\n    class Ended(val why: String) : R\n}", "quic-quiche-sim/src/main/kotlin/I.kt");
        for (var entry : clean.entrySet()) {
            String p = entry.getValue();
            List<Finding> found = inDataScope(p) ? ruleDataVariants(List.of(new Source(p, entry.getKey() + "\n"))) : List.of();
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean K case was flagged: " + found);
                failures++;
            }
        }
        for (String planted2 : List.of("public data class TlsConfig(val a: Int)", "data class DatagramOptions(val a: Int = 1)",
            "class Outer {\n    data class Nested(val a: Int)\n    data class SetupConfiguration(val a: Int)\n}")) {
            if (ruleDataVariants(List.of(new Source(path, planted2 + "\n"))).stream().noneMatch(f -> f.rule().equals("K-options"))) {
                System.err.println("SELFTEST: a planted K-options case was not caught: " + planted2);
                failures++;
            }
        }
        for (String planted3 : List.of("class TcpOptions(val a: Int = 1)", "public class H1Settings(\n    val a: Int,\n)", "class SendConfig\n    constructor(val a: Int)",
            "class GrowConfiguration<T>(val a: T)", "public class H1ServerSettings(val a: Int)", "@Value\nclass TlsServerConfig(val a: Int)", "class FlowControl(val a: Int)", "class WebTransportLimits(val a: Int = 1)", "class H2Settings(val a: Int)")) {
            if (ruleDataVariants(List.of(new Source(path, planted3 + "\n"))).stream().noneMatch(f -> f.rule().equals("K-options"))) {
                System.err.println("SELFTEST: a planted K-options public constructor was not caught: " + planted3);
                failures++;
            }
        }
        for (String clean3 : List.of("class TcpOptions internal constructor(val a: Int)", "class H1Settings private constructor(\n    val a: Int,\n)",
            "class RetryConfig : Base()", "class SetupConfig {\n    val a = 1\n}", "@InternalSocketApi\nclass LoopConfig(val a: Int)", "enum class WireConfig(val a: Int) { A(1) }",
            "sealed class ModeConfig(val a: Int)", "class Settings(val a: Int)", "class HostSettings(val a: Int)", "class H1Settings\n    private constructor(val a: Int)")) {
            List<Finding> found = ruleDataVariants(List.of(new Source(path, clean3 + "\n")));
            if (found.stream().anyMatch(f -> f.rule().equals("K-options"))) {
                System.err.println("SELFTEST: a clean K-options case was flagged: " + found);
                failures++;
            }
        }
        for (String clean2 : List.of("class TcpOptions private constructor(val a: Int)", "internal data class ServerConfig(val a: Int)",
            "data class Settings(val a: Int)", "@Value\nclass TlsConfig private constructor(val a: Int)", "data class OptionsHolder(val a: Int)",
            "class Outer {\n    private data class WireConfig(val a: Int)\n}")) {
            List<Finding> found = ruleDataVariants(List.of(new Source(path, clean2 + "\n")));
            if (found.stream().anyMatch(f -> f.rule().equals("K-options"))) {
                System.err.println("SELFTEST: a clean K-options case was flagged: " + found);
                failures++;
            }
        }
        if (!hasPublicSealed(List.of(new Source(path, "public sealed interface R\n")))
            || hasPublicSealed(List.of(new Source(path, "internal sealed interface R\n")))) {
            System.err.println("SELFTEST: K's empty-scan guard misreads a sealed type");
            failures++;
        }
        if (failures == 0) System.out.println("  rule K: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------
    // Self-test. Every "must fire" cell of the design's rule table is a planted case that THAT rule must catch;
    // every "must not fire" cell is a clean case that must pass. Planted cases that depend on where a file lives
    // carry a virtual path under core/<package>/.
    // ------------------------------------------------------------------------------------------------------------

    /** `files` alternates virtual path and source. `wholeTree` also runs the "every seam is declared" check. */
    record Case(String rule, boolean planted, boolean wholeTree, String... files) {
        List<Source> sources() {
            List<Source> out = new ArrayList<>();
            for (int i = 0; i < files.length; i += 2) out.add(new Source("core/" + files[i], files[i + 1] + "\n"));
            return out;
        }
    }

    static final List<Case> CASES = new ArrayList<>();

    static void planted(String rule, String path, String source) {
        CASES.add(new Case(rule, true, false, path, source));
    }

    static void clean(String rule, String path, String source) {
        CASES.add(new Case(rule, false, false, path, source));
    }

    static void cases() {
        String seamsDeclared = String.join("\n", SEAMS.keySet().stream().map(n -> "internal interface " + n).toList());
        // D direction
        planted("D", "stream/StreamTable.kt", "import com.ditchoom.quic.quiche.core.edge.ConnectionReleased");
        planted("D", "conn/Conn.kt", "val loop = com.ditchoom.quic.quiche.core.loop.Loop()");
        CASES.add(new Case("D", true, false,
            "stream/Table.kt", "import com.ditchoom.quic.quiche.core.conn.Conn",
            "conn/Conn.kt", "import com.ditchoom.quic.quiche.core.stream.Table"));
        clean("D", "edge/Rules.kt", "import com.ditchoom.quic.quiche.core.stream.StreamTable");
        clean("D", "stream/StreamTable.kt", "// import com.ditchoom.quic.quiche.core.edge.ConnectionReleased\n"
            + "/* import com.ditchoom.quic.quiche.core.conn.Conn */\nval s = \"com.ditchoom.quic.quiche.core.loop.Loop.\"");
        clean("D", "conn/Conn.kt", "import com.ditchoom.quic.quiche.core.stream.StreamTable\nimport com.ditchoom.quic.quiche.core.observe.Counters");
        // S state privacy
        planted("S", "conn/A.kt", "class A { var phase: P = P.Fresh }");
        planted("S", "conn/A.kt", "class A(var n: Int)");
        planted("S", "conn/A.kt", "class A { internal val items = ArrayList<X>() }");
        clean("S", "conn/A.kt", "class A { private var x = 0 }");
        clean("S", "conn/A.kt", "class A {\n    var due: Long = 0L\n        private set\n}");
        clean("S", "conn/A.kt", "class A { fun f() { var i = 0\n i++ } }");
        clean("S", "sched/WorkInbox.kt", "class W { @Link internal var next: W = this }");
        clean("S", "conn/AckHold.kt", "private sealed interface Hold {\n data object Idle : Hold\n class Holding : Hold { var untilNanos = 0L }\n}");
        // W wiring
        planted("W", "conn/A.kt", "class A { lateinit var conn: Conn }");
        planted("W", "conn/A.kt", "typealias Id = Long");
        planted("W", "conn/Turn.kt", "class Turn { private var n = 0 }");
        planted("W", "conn/Compose.kt", "fun build(q: Q): Conn {\n    val life = ConnLife(q)\n    val a = A(life)\n    val b = B(life)\n    return Conn(a, b)\n}");
        clean("W", "conn/Compose.kt", "fun build(q: Q): Conn {\n    val turn = Turn(parts)\n    val table = StreamTable(StreamIo(q))\n"
            + "    val linger = Linger(q)\n    return Conn(ConnLife(q, linger), turn, table)\n}");
        clean("W", "conn/Compose.kt", "fun build(q: Q) = Conn(Turn(q))");
        // E no else
        planted("E", "loop/A.kt", "val r = when (x) { is A -> 1\n else -> 2 }");
        planted("E", "loop/A.kt", "val r = when (p) {\n    Pacing.Unpaced -> a\n    is Pacing.Held -> b\n    else -> c\n}");
        planted("E", "loop/A.kt", "val r = when (x) { is A -> 1 else -> 2 }");
        clean("E", "loop/A.kt", "val r = when { a > b -> 1\n else -> 2 }");
        clean("E", "loop/A.kt", "val r = when (code) { 0 -> a\n QUICHE_ERR_DONE -> b\n else -> c }");
        clean("E", "udp/SocketErrors.kt", "val r = when (e) { is IOException -> 1\n else -> 2 }");
        clean("E", "edge/Failures.kt", "val r = when (t) { is IOException -> 1\n else -> 2 }");
        clean("E", "loop/A.kt", "val r = when (x) { is A -> 1\n is B -> 2 }");
        // O objects
        planted("O", "conn/A.kt", "private sealed interface Pacing { data object Unpaced : Pacing }\nval r = when (p) { Pacing.Unpaced -> a }");
        planted("O", "conn/A.kt", "sealed interface S { class Full : S }");
        clean("O", "conn/A.kt", "enum class Entry { Entered, Busy }\nval r = when (e) { Entry.Entered -> a\n Entry.Busy -> b }");
        clean("O", "conn/A.kt", "sealed interface Pacing { data object Unpaced : Pacing }\nval r = when (p) { is Pacing.Unpaced -> a }");
        clean("O", "conn/A.kt", "sealed interface S { data object Full : S }");
        clean("O", "conn/A.kt", "sealed interface S { class Held(val hold: AckHold) : S }");
        // I seams
        planted("I", "conn/A.kt", "internal interface ConnEvents");
        planted("I", "conn/A.kt", "open class Base");
        planted("I", "conn/A.kt", "sealed interface S { fun f() }");
        CASES.add(new Case("I", true, true, "time/LoopClock.kt", "internal fun interface LoopClock", "conn/A.kt", "class A"));
        clean("I", "conn/A.kt", "sealed interface Pacing { data object Unpaced : Pacing }");
        clean("I", "time/LoopClock.kt", "internal fun interface LoopClock");
        CASES.add(new Case("I", false, true, "seams/All.kt", seamsDeclared));
        // N nullable
        planted("N", "conn/A.kt", "fun f(): String? = x");
        clean("N", "conn/A.kt", "fun f() = a ?: b");
        // B Boolean state
        planted("B", "conn/A.kt", "class A { private var done = false }");
        planted("B", "conn/A.kt", "class A { val flag = AtomicBoolean() }");
        planted("B", "conn/A.kt", "class A(val ready: Boolean)");
        clean("B", "conn/A.kt", "class A { val isOpen: Boolean get() = life.load() !== Life.Closed }");
        clean("B", "conn/A.kt", "class A { fun f() { val more = false\n use(more) } }");
        // V value-class boxing
        planted("V", "conn/A.kt", "@JvmInline value class Entrant(val v: Long)\nval l: MutableList<Entrant> = x");
        planted("V", "conn/A.kt", "@JvmInline value class Nanos(val v: Long)\nval f: (Nanos) -> Unit = g");
        clean("V", "conn/A.kt", "@JvmInline value class Nanos(val v: Long)\nfun due(): Nanos = x\nclass Holder(val due: Nanos)\n/** List<Nanos> in KDoc */");
        // F failures
        planted("F", "conn/A.kt", "fun f(e: Exception) = e.cause");
        planted("F", "conn/A.kt", "class X(val cause: Throwable)");
        planted("F", "edge/Failures.kt", "fun f() = QuicCloseException(reason, during)");
        planted("F", "edge/StreamOps.kt", "fun f() { cont.resumeWithException(x) }");
        planted("F", "conn/Ingress.kt", "fun f() { try { g() } catch (e: Throwable) { h() } }");
        planted("F", "conn/A.kt", "fun f(): Nothing = throw Stop()");
        clean("F", "edge/Failures.kt", "fun f() = QuicCloseException(end, during)\nfun g(): Nothing = throw QuicStreamException(end, side)");
        clean("F", "life/ConnEnd.kt", "internal class Thrown(val throwable: Throwable)");
        clean("F", "conn/A.kt", "// e.cause\nval s = \"x.cause\"");
        clean("F", "life/ConnLife.kt", "val peer = q.api.connPeerError(q.handle)");
        planted("F", "life/ConnLife.kt", "val e = IllegalStateException()");
        clean("F", "conn/Turn.kt", "fun f() { try { g() } catch (e: Exception) { h() } }");
        // Q quiche ownership
        planted("Q", "conn/Turn.kt", "fun f() { api.connClose(handle, e) }");
        planted("Q", "conn/Egress.kt", "fun f() { api.connRecv(q, a) }");
        planted("Q", "conn/Turn.kt", "fun f() { q.api.connActivePathProbes(q.handle) }");
        planted("Q", "conn/Turn.kt", "fun f() { quicheApi.accept(config, h) }");
        clean("Q", "loop/Loop.kt", "fun f() { onReady.accept(key) }");
        clean("Q", "life/ConnLife.kt", "fun f() { api.connClose(handle, e) }");
        clean("Q", "conn/Ingress.kt", "fun f() { api.connRecv(q, a) }");
        clean("Q", "conn/RecordedCalls.kt", "fun f() { api.connRecv(q, a) }");
        planted("Q", "conn/RecordedOther.kt", "fun f() { api.connRecv(q, a) }");
        // T ownership kind
        planted("T", "conn/A.kt", "class A { private var x = 0 }");
        planted("T", "conn/A.kt", "@Published class P { private var x = 0 }");
        planted("T", "conn/A.kt", "class A { private val n = AtomicLong(0) }");
        planted("T", "conn/A.kt", "class A(private var n: Int)");
        clean("T", "conn/A.kt", "@Confined class A { private var x = 0 }");
        clean("T", "conn/A.kt", "@Published\nclass P { private val r = AtomicReference<V>(v) }");
        clean("T", "conn/A.kt", "private sealed interface Hold {\n class Holding : Hold { var untilNanos = 0L }\n}");
        // P phase instances
        String hold = "private sealed interface Hold {\n data object Idle : Hold\n class Holding : Hold { var untilNanos = 0L }\n}\n";
        planted("P", "conn/AckHold.kt", hold + "class A { private var phase: Hold = Hold.Idle\n fun start() { phase = Hold.Holding() } }");
        planted("P", "conn/AckHold.kt", hold + "fun start() { val h = Hold.Holding()\n use(h) }");
        clean("P", "conn/AckHold.kt", hold + "class A { private val holding = Hold.Holding() }");
        clean("P", "conn/Compose.kt", "sealed interface AckCadence { class Held(val hold: AckHold) : AckCadence }\nfun f() = AckCadence.Held(AckHold(r, q))");
        // M magic numbers
        planted("M", "conn/A.kt", "class A { private var due = Long.MAX_VALUE }");
        planted("M", "conn/A.kt", "val Now = Flush(Long.MIN_VALUE)");
        planted("M", "conn/A.kt", "fun f() { if (index == -1) g() }");
        clean("M", "conn/A.kt", "fun f(i: Int) = i - 1\nval s = \"-1\"");
        clean("M", "stream/QuicheCodes.kt", "const val QUICHE_ERR_DONE = -1");
        clean("M", "conn/AckHold.kt", hold);
        // C casts
        planted("C", "conn/A.kt", "val b = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer");
        planted("C", "conn/A.kt", "val m = buffer.nativeMemoryAccess!!");
        clean("C", "conn/A.kt", "fun f(x: Any) { when (x) { is A -> x.f() }\n if (a != b) g() }");
        clean("C", "udp/NativeBytes.kt", "val b = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer\nval m = buffer.nativeMemoryAccess!!");
        // L size
        planted("L", "conn/Big.kt", "val a = 1\n".repeat(MAX_LINES) + "val b = 2");
        clean("L", "conn/Big.kt", "val a = 1\n".repeat(MAX_LINES - 1) + "val b = 2");
        // H single owner
        String owned = "@SingleOwner(owner = \"loop/Seat.kt\")\nsealed interface Carriage {\n data object Unplaced : Carriage\n}";
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/HomeWatch.kt", "@CallerSide\nclass HomeWatch { private var where: Carriage = Carriage.Unplaced }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/Mirror.kt", "@CallerSide\nclass Mirror { private var where = Carriage.Unplaced }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "udp/Pair.kt", "@Published\nclass Pair { private val now = AtomicReference<Carriage>(Carriage.Unplaced) }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "loop/Endpoint.kt", "@LoopOnly\nclass Endpoint(private var held: Carriage)"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/Flow.kt", "@Published\nclass F { private val now = MutableStateFlow<Carriage>(Carriage.Unplaced) }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/Queue.kt", "@Confined\nclass Q { private val waiting = ArrayDeque<Carriage>() }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/Pair.kt", "@Confined\nclass P { private var both: Pair<Carriage, Int> = x }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/Cell.kt", "@Published\nclass C { private val now = AtomicReference(Carriage.Unplaced) }"));
        CASES.add(new Case("H", true, false, "loop/Carriage.kt", owned,
            "edge/Ctor.kt", "@Published\nclass C(private val now: MutableStateFlow<Carriage>)"));
        CASES.add(new Case("H", false, false, "loop/Carriage.kt", owned,
            "loop/Seat.kt", "@LoopOnly\nclass Seat {\n    var carriage: Carriage = Carriage.Unplaced\n        private set\n}"));
        CASES.add(new Case("H", false, false, "loop/Carriage.kt", owned,
            "loop/Read.kt", "class R(val seen: List<Carriage>) { private val pair: Pair<Carriage, Int> = x }"));
        CASES.add(new Case("H", false, false, "loop/Carriage.kt", owned,
            "udp/Own.kt", "private class Carriage(val n: Int)\n@Published\nclass O { private val now = AtomicReference(Carriage(1)) }"));
        CASES.add(new Case("H", false, false, "loop/Carriage.kt", owned,
            "loop/Io.kt", "fun f(c: Carriage): Carriage = c\nclass Snap(val c: Carriage)\nfun g() { var now = Carriage.Unplaced\n use(now) }"));
        CASES.add(new Case("H", false, false, "loop/Carriage.kt", owned,
            "loop/Paths.kt", "@LoopOnly\nclass P {\n    private var c: Carriage\n        get() = seat.carriage\n        set(v) = seat.stand(v)\n}"));
    }

    /** The seven defaults, exercised under `--rules=legacy` exactly as the tree is checked today. */
    static final Map<String, String> LEGACY_PLANTED = Map.ofEntries(
        Map.entry("lock", "fun f() { synchronized(this) { } }"),
        Map.entry("boolean-property", "class A(val ready: Boolean) { var done: Boolean = false }"),
        Map.entry("nullable", "fun f(): String? = x"),
        Map.entry("message-exception", "fun f() { require(x > 0) { \"x must be positive\" } }"),
        Map.entry("throw-outside-edge", "fun f(): Nothing = throw IllegalStateException()"),
        Map.entry("suspend-outside-edge", "suspend fun f() = Unit"),
        Map.entry("thread-in-initializer", "class A { init { worker.start() } }"),
        Map.entry("byte-array", "fun f(b: ByteArray) = Unit"),
        Map.entry("message-exception-literal", "fun f() = IllegalStateException(\"stream closed\")"),
        Map.entry("own-buffer-factory", "val b = BufferFactory.Default.allocate(1500)"),
        Map.entry("throwing-timeout", "fun f(d: Duration) = scope.launch { withTimeout(d) { g() } }"),
        Map.entry("lane-only-load", "val stack = NetStack.Native(loadNetShim(), MILLISECOND)"));

    /**
     * The sans-io contract modules and the pure HTTP modules on it: scanned by [checkSansIo], not by rule K (their R2
     * forbids public data classes and objects; a `@Value` class is allowed there, and `:outcome` and `:sans-io-testkit` facts types
     * may use it in place of hand-written equality). The HTTP modules may declare enums for spec-closed sets (StatusClass, TargetForm).
     */
    static final Set<String> SANS_IO_MODULES = Set.of("outcome", "sans-io", "sans-io-testkit", "sans-io-call", "http-core", "http1", "http", "http-json", "http2");
    /** The sans-io modules built on kotlinx-coroutines by design (versioned with sans-io; the pure core stays free of it). */
    static final Set<String> COROUTINE_MODULES = Set.of("sans-io-call", "http", "http-json");
    static final Set<String> SPEC_CLOSED_ENUM_MODULES = Set.of("http-core", "http1", "http2");

    static final Pattern DATA_DECL = Pattern.compile("\\bdata\\s+(class|object)\\b");
    static final Pattern ENUM_DECL = Pattern.compile("\\benum\\s+class\\b");
    static final Pattern COROUTINES = Pattern.compile("\\bkotlinx\\.coroutines\\b");

    /** Every Kotlin production source of the sans-io modules. */
    static List<Path> sansIoScope(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String module : SANS_IO_MODULES.stream().sorted().toList()) out.addAll(mainSources(root, module));
        return out;
    }

    /** Every Kotlin production source of one module. */
    static List<Path> mainSources(Path root, String module) throws IOException {
        List<Path> out = new ArrayList<>();
        Path src = root.resolve(module).resolve("src");
        if (!Files.isDirectory(src)) return out;
        try (Stream<Path> sets = Files.list(src)) {
            for (Path set : sets.filter(p -> isProductionSet(p.getFileName().toString())).sorted().toList()) {
                try (Stream<Path> walk = Files.walk(set)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    /**
     * http3 is pure, and kotlinx-coroutines is on its compile classpath (buffer-codec brings it): no source names it. The
     * rest of [checkSansIo] does not apply: its data classes and nullables are the published HTTP/3 violations.
     */
    static List<Finding> checkHttp3(String path, String source) {
        List<Finding> findings = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (COROUTINES.matcher(code[i]).find()) findings.add(new Finding(path, i + 1, "http3-coroutines", raw[i]));
        }
        return findings;
    }

    /** A declaration that has {@code HttpListener} among its supertypes: a class, an interface or an object. */
    static final Pattern HTTP_SERVER_IMPL = Pattern.compile(
        "(?m)\\b(?:class|interface|object)\\s+\\w+(?:(?!\\b(?:class|interface|object)\\b)[^{=])*:(?:(?!\\b(?:class|interface|object)\\b)[^{=])*\\bHttpServer\\b");

    /** A test that runs the shared server rows: it constructs {@code HttpServerContract(...)}. */
    static final Pattern HTTP_SERVER_CONTRACT_RUN = Pattern.compile("\\bHttpServerContract\\s*\\(");

    /** A declaration that has {@code ClientLane} among its supertypes. */
    static final Pattern HTTP_CLIENT_IMPL = Pattern.compile(
        "(?m)\\b(?:class|interface|object)\\s+\\w+(?:(?!\\b(?:class|interface|object)\\b)[^{=])*:(?:(?!\\b(?:class|interface|object)\\b)[^{=])*\\bClientLane\\b");

    /** A test that runs the shared client rows: it constructs {@code HttpClientContract(...)}. */
    static final Pattern HTTP_CLIENT_CONTRACT_RUN = Pattern.compile("\\bHttpClientContract\\s*\\(");

    /**
     * http-server-contract: a module whose production sources implement {@code HttpListener} has a test class that runs
     * {@code HttpServerContract} (http-testkit), so a version's server answers the shared rows by default. [main] and [tests] map a module
     * name to the text of its production and test sources.
     */
    static List<Finding> httpServerWithoutContract(Map<String, String> main, Map<String, String> tests) {
        return withoutContract(main, tests, HTTP_SERVER_IMPL, HTTP_SERVER_CONTRACT_RUN, "http-server-contract", "HttpListener", "HttpServerContract");
    }

    /** http-client-contract: as [httpServerWithoutContract], for {@code ClientLane} and {@code HttpClientContract}. */
    static List<Finding> httpClientWithoutContract(Map<String, String> main, Map<String, String> tests) {
        return withoutContract(main, tests, HTTP_CLIENT_IMPL, HTTP_CLIENT_CONTRACT_RUN, "http-client-contract", "ClientLane", "HttpClientContract");
    }

    private static List<Finding> withoutContract(Map<String, String> main, Map<String, String> tests, Pattern impl, Pattern run,
            String rule, String type, String contract) {
        List<Finding> findings = new ArrayList<>();
        for (Map.Entry<String, String> e : new TreeMap<>(main).entrySet()) {
            String header = declarationNaming(strip(e.getValue()), type);
            // An interface that extends the type (ClientConnection : ClientLane) is not an implementation: its classes are.
            if (!header.isEmpty() && !header.startsWith("interface") && !run.matcher(strip(tests.getOrDefault(e.getKey(), ""))).find()) {
                findings.add(new Finding(e.getKey() + "/src", 1, rule,
                    "implements " + type + " (" + header + ") and no test of the module runs " + contract));
            }
        }
        return findings;
    }

    /** Whether the declaration header ends at the newline at [at]: no {@code ,} or {@code :} on either side of the break. */
    private static boolean endsAtLineEnd(String code, int at) {
        int before = at - 1;
        while (before >= 0 && Character.isWhitespace(code.charAt(before))) before--;
        int after = at + 1;
        while (after < code.length() && Character.isWhitespace(code.charAt(after))) after++;
        char b = before >= 0 ? code.charAt(before) : ' ';
        char a = after < code.length() ? code.charAt(after) : ' ';
        return b != ',' && b != ':' && a != ',' && a != ':';
    }

    private static final Pattern DECLARATION_START = Pattern.compile("(?m)\\b(?:class|interface|object)\\s+\\w+");

    /**
     * The first declaration in [code] whose supertypes name [type]: its header runs from the keyword to the first {@code {} outside
     * parentheses, and the supertypes are what follows a {@code :} outside parentheses (a constructor's parameter types and defaults
     * are not). The empty string when there is none.
     */
    static String declarationNaming(String code, String type) {
        Pattern named = Pattern.compile("\\b" + Pattern.quote(type) + "\\b");
        code = code.replace("->", "  ");
        Matcher start = DECLARATION_START.matcher(code);
        while (start.find()) {
            int depth = 0;
            int colon = -1;
            int i = start.end();
            for (; i < code.length(); i++) {
                char c = code.charAt(i);
                if (c == '(' || c == '<') depth++;
                else if (c == ')' || c == '>') depth--;
                else if (depth == 0 && c == ':' && colon < 0) colon = i;
                else if (depth == 0 && (c == '{' || c == '=')) break;
                else if (depth == 0 && c == '\n' && endsAtLineEnd(code, i)) break;
            }
            if (colon >= 0 && named.matcher(code.substring(colon, Math.min(i, code.length()))).find()) {
                return code.substring(start.start(), Math.min(i, code.length())).strip().replaceAll("\\s+", " ");
            }
        }
        return "";
    }

    /** [httpServerWithoutContract] and [httpClientWithoutContract] over every module of the repository. */
    static List<Finding> httpServerContractFindings(Path root) throws IOException {
        Map<String, String> main = new TreeMap<>();
        Map<String, String> tests = new TreeMap<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                Path src = module.resolve("src");
                if (!Files.isDirectory(src)) continue;
                String name = module.getFileName().toString();
                try (Stream<Path> sets = Files.list(src)) {
                    for (Path set : sets.filter(Files::isDirectory).sorted().toList()) {
                        boolean production = isProductionSet(set.getFileName().toString());
                        try (Stream<Path> walk = Files.walk(set)) {
                            for (Path file : walk.filter(p -> p.toString().endsWith(".kt")).sorted().toList()) {
                                (production ? main : tests).merge(name, Files.readString(file) + "\n", String::concat);
                            }
                        }
                    }
                }
            }
        }
        List<Finding> both = new ArrayList<>(httpServerWithoutContract(main, tests));
        both.addAll(httpClientWithoutContract(main, tests));
        return both;
    }

    /** The only production source that makes a JSSE engine or shakes hands with a JSSE socket: its client side settles on a `CheckedServer` alone. */
    static final String TLS_ENGINE_MAKER = "tcp/src/commonJvmMain/kotlin/com/ditchoom/tcp/JvmTlsHandler.kt";

    static final Pattern TLS_ENGINE_MADE = Pattern.compile("\\bcreateSSLEngine\\b|\\bstartHandshake\\b");

    /**
     * The other ways to TLS on the JVM and Android: a socket shakes hands at its first read or write with no call of `startHandshake`, and the
     * platform's HTTP clients make their own.
     */
    static final Pattern TLS_SOCKET_MADE = Pattern.compile("\\bSSL(?:Certificate)?SocketFactory\\b|\\bSSLSocket\\b|\\bHttpsURLConnection\\b"
        + "|\\bopenConnection\\b|\\bjava\\.net\\.(?:http|URL)\\b");

    /** Compares an app's socket factory with the platform's, and opens no connection with either. */
    static final String TLS_FACTORY_READER = "http-okhttp/src/commonJvmMain/kotlin/com/ditchoom/http/okhttp/Settings.kt";

    /** The only production source that dials Node's `tls`: with the options a `NodeServerCheck` makes. Its module is declared in NetSocket.kt. */
    static final String NODE_TLS_DIALLER = "tcp/src/jsMain/kotlin/com/ditchoom/tcp/NodeSocketExtensions.kt";

    static final Pattern NODE_TLS_DIALLED = Pattern.compile("(?<!fun )\\bnodeTls\\s*\\(");

    static final Pattern NODE_TLS_BY_NAME = Pattern.compile("[\"'](?:node:)?(?:https|http2)[\"']|[\"'](?:node:)?tls[\"']\\s*\\)\\s*\\.\\s*connect\\b");

    /** TLS made outside [TLS_ENGINE_MAKER] and [NODE_TLS_DIALLER]: nothing there holds the server's certificate to the name dialled. */
    static List<Finding> checkTlsEngine(String path, String source) {
        List<Finding> findings = new ArrayList<>();
        if (path.equals(TLS_ENGINE_MAKER)) return findings;
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            boolean js = path.contains("/jsMain/");
            boolean made = js
                // The module's name is a string, which [strip] takes out of the code: read from the raw line where the code has any.
                ? NODE_TLS_DIALLED.matcher(code[i]).find() && !path.equals(NODE_TLS_DIALLER)
                    || !code[i].isBlank() && NODE_TLS_BY_NAME.matcher(raw[i]).find()
                : TLS_ENGINE_MADE.matcher(code[i]).find() || TLS_SOCKET_MADE.matcher(code[i]).find() && !path.equals(TLS_FACTORY_READER);
            if (made) findings.add(new Finding(path, i + 1, "tls-engine-elsewhere", raw[i]));
        }
        return findings;
    }

    static List<Finding> tlsEngineFindings(Path root) throws IOException {
        List<Finding> findings = new ArrayList<>();
        boolean maker = false;
        List<String> modules = new ArrayList<>(List.of(""));
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).map(p -> p.getFileName().toString())
                .filter(m -> !m.startsWith(".") && !UNPUBLISHED.contains(m)).sorted().forEach(modules::add);
        }
        for (String module : modules) {
            for (Path file : mainSources(root, module)) {
                String path = root.relativize(file).toString().replace('\\', '/');
                String source = Files.readString(file);
                maker |= path.equals(TLS_ENGINE_MAKER) && TLS_ENGINE_MADE.matcher(source).find();
                findings.addAll(checkTlsEngine(path, source));
            }
        }
        if (!maker) findings.add(new Finding(TLS_ENGINE_MAKER, 0, "tls-engine-elsewhere", "makes no TLS engine any more: name the source that does"));
        return findings;
    }

    /**
     * http1, http2 and the machine side of http-core: kotlinx-coroutines is on their classpath (http-core's `api(:io)`), and no
     * source names it. This replaced the classpath check `verifyNoCoroutines`, which can no longer hold.
     */
    static List<Finding> checkHttpMachine(String path, String source) {
        List<Finding> findings = new ArrayList<>();
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (COROUTINES.matcher(code[i]).find()) findings.add(new Finding(path, i + 1, "http-machine-coroutines", raw[i]));
        }
        return findings;
    }

    /**
     * The only source allowed to read an exception's message, once: it hands the text on as a `Foreign`, which the fact's
     * disclosure prints or hides. Any other read, or a second one here, is a finding.
     */
    static final String MESSAGE_READER = "sans-io/src/commonMain/kotlin/com/ditchoom/sansio/ThrownDisclosure.kt";

    /** The seven defaults and the contract's own rules on one sans-io source; [path] is relative to the repository root. */
    static List<Finding> checkSansIo(String path, String source) {
        boolean kit = path.startsWith("sans-io-testkit/");
        Set<String> skip = kit
            ? Set.of("throw-outside-edge", "suspend-outside-edge", "own-buffer-factory", "message-exception", "message-exception-literal")
            : Set.of("throw-outside-edge", "suspend-outside-edge");
        List<Finding> findings = new ArrayList<>();
        int messageReads = 0;
        for (Finding f : check(path, "sans-io", source, skip)) {
            if (skip.contains(f.rule())) continue;
            // The one place that decides what a line may do with an exception's message: exactly one read, no more.
            if (path.equals(MESSAGE_READER) && f.rule().equals("message-exception-literal") && MESSAGE_READ.matcher(f.text()).find()
                && messageReads++ == 0) continue;
            findings.add(f);
        }
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (DATA_DECL.matcher(code[i]).find()) findings.add(new Finding(path, i + 1, "sansio-data-class", raw[i]));
            if (!kit && !SPEC_CLOSED_ENUM_MODULES.contains(path.split("/")[0]) && ENUM_DECL.matcher(code[i]).find()) findings.add(new Finding(path, i + 1, "sansio-enum", raw[i]));
            if (!COROUTINE_MODULES.contains(path.split("/")[0]) && COROUTINES.matcher(code[i]).find()) findings.add(new Finding(path, i + 1, "sansio-coroutines", raw[i]));
        }
        return findings;
    }

    static int selfTestSansIo() {
        int failures = 0;
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("public data class Behind(val unretired: Int)", "sansio-data-class");
        planted.put("public data object None : Lag", "sansio-data-class");
        planted.put("public enum class Settlement { Done, Abandoned }", "sansio-enum");
        planted.put("import kotlinx.coroutines.flow.StateFlow", "sansio-coroutines");
        planted.put("public val maybe: Limits? = null", "nullable");
        planted.put("private var open: Boolean = true", "boolean-property");
        planted.put("fun f(): Nothing = error(\"stringly\")", "message-exception");
        planted.put("fun f(b: ByteArray) = b.size", "byte-array");
        for (var entry : planted.entrySet()) {
            List<Finding> found = checkSansIo("sans-io/src/commonMain/kotlin/com/ditchoom/sansio/P.kt", entry.getKey() + "\n");
            if (found.stream().noneMatch(f -> f.rule().equals(entry.getValue()))) {
                System.err.println("SELFTEST: a planted sans-io " + entry.getValue() + " was not caught: " + entry.getKey());
                failures++;
            }
        }
        if (checkHttp3("http3/src/commonMain/kotlin/A.kt", "import kotlinx.coroutines.sync.Mutex\n").size() != 1
            || !checkHttp3("http3/src/commonMain/kotlin/A.kt", "// kotlinx.coroutines\ndata object B\n").isEmpty()) {
            System.err.println("SELFTEST: http3-coroutines must catch an import of kotlinx.coroutines and nothing else");
            failures++;
        }
        if (checkHttpMachine("http1/src/commonMain/kotlin/A.kt", "import kotlinx.coroutines.flow.Flow\n").size() != 1
            || checkHttpMachine("http2/src/commonMain/kotlin/A.kt", "val x = kotlinx.coroutines.Job()\n").size() != 1
            || !checkHttpMachine("http-core/src/commonMain/kotlin/A.kt", "// kotlinx.coroutines\ndata object B\n").isEmpty()) {
            System.err.println("SELFTEST: http-machine-coroutines must catch a planted kotlinx.coroutines name and nothing else");
            failures++;
        }
        if (checkTlsEngine("http/src/jvmMain/kotlin/A.kt", "val e = context.createSSLEngine(host, 443)\n").size() != 1
            || checkTlsEngine("http/src/jvmMain/kotlin/A.kt", "socket.startHandshake()\n").size() != 1
            || !checkTlsEngine("http/src/jvmMain/kotlin/A.kt", "// createSSLEngine\nval s = client.sslSocketFactory\n").isEmpty()
            || !checkTlsEngine(TLS_ENGINE_MAKER, "val e = context.createSSLEngine(host, 443)\n").isEmpty()
            || checkTlsEngine("http/src/jvmMain/kotlin/A.kt", "val s = SSLSocketFactory.getDefault().createSocket(host, 443)\n").size() != 1
            || checkTlsEngine("http/src/androidMain/kotlin/A.kt", "val s = URL(text).openConnection()\n").size() != 1
            || checkTlsEngine("http/src/jvmMain/kotlin/A.kt", "import java.net.http.HttpClient\n").size() != 1
            || !checkTlsEngine(TLS_FACTORY_READER, "val sockets: SSLSocketFactory,\n").isEmpty()
            || checkTlsEngine(TLS_FACTORY_READER, "(s as SSLSocket).startHandshake()\n").size() != 1
            || checkTlsEngine("http/src/jsMain/kotlin/A.kt", "val s = nodeTls().connect(dial)\n").size() != 1
            || checkTlsEngine("http/src/jsMain/kotlin/A.kt", "val s = nodeModule(\"tls\").connect(options)\n").size() != 1
            || checkTlsEngine("http/src/jsMain/kotlin/A.kt", "val h = nodeModule(\"https\")\n").size() != 1
            || !checkTlsEngine("tcp/src/jsMain/kotlin/A.kt", "val c = nodeModule(\"tls\").createSecureContext(options)\n// nodeTls()\n").isEmpty()
            || !checkTlsEngine(NODE_TLS_DIALLER, "val s = nodeTls().connect(dial)\n").isEmpty()) {
            System.err.println("SELFTEST: tls-engine-elsewhere must catch an engine, a TLS socket or a dial of Node's tls outside their one source, and nothing else");
            failures++;
        }
        Map<String, String> serverMain = Map.of(
            "http3", "class BoundHttp3 internal constructor(val l: Int) : HttpListener {}\n",
            "http", "internal class ServedServer : HttpListener {}\n",
            "http-core", "public interface HttpListener {}\n",
            "udp", "class Pump : Closeable {}\n");
        if (httpServerWithoutContract(serverMain, Map.of("http", "HttpServerContract(Rig).block()\n")).size() != 1
            || httpServerWithoutContract(serverMain, Map.of("http", "HttpServerContract(Rig)\n", "http3", "val c = HttpServerContract(rig)\n")).size() != 0
            || httpServerWithoutContract(serverMain, Map.of("http", "HttpServerContract(Rig)\n", "http3", "// HttpServerContract(rig)\n")).size() != 1) {
            System.err.println("SELFTEST: http-server-contract must flag a module with an HttpListener implementation and no HttpServerContract run, and only that");
            failures++;
        }
        Map<String, String> clientMain = Map.of(
            "http1", "public class H1Client(\n    s: H1Settings,\n) : Machine,\n    ClientLane {\n}\n",
            "http3", "internal class Http3Lane : ClientLane {}\n",
            "http-core", "public interface ClientLane {}\npublic interface ClientConnection : ClientLane\npublic sealed interface LaneStart {\n    public object Started : LaneStart\n\n    public object Busy : LaneStart\n}\n",
            "udp", "class Pump : Closeable {}\n");
        if (httpClientWithoutContract(clientMain, Map.of("http1", "HttpClientContract(Rig())\n")).size() != 1
            || httpClientWithoutContract(clientMain, Map.of("http1", "HttpClientContract(Rig())\n", "http3", "val c = HttpClientContract(rig)\n")).size() != 0
            || httpClientWithoutContract(clientMain, Map.of("http1", "HttpClientContract(Rig())\n", "http3", "// HttpClientContract(rig)\n")).size() != 1) {
            System.err.println("SELFTEST: http-client-contract must flag a module with a ClientLane implementation and no HttpClientContract run, and only that");
            failures++;
        }
        List<Finding> httpData = checkSansIo("http1/src/commonMain/kotlin/com/ditchoom/http/h1/D.kt", "public data class Head(val a: Int)\n");
        if (httpData.stream().noneMatch(f -> f.rule().equals("sansio-data-class"))) {
            System.err.println("SELFTEST: a data class in http1 was not caught: " + httpData);
            failures++;
        }
        List<Finding> httpEnum = checkSansIo("http-core/src/commonMain/kotlin/com/ditchoom/http/E.kt", "public enum class StatusClass { A, B }\n");
        if (!httpEnum.isEmpty()) {
            System.err.println("SELFTEST: a spec-closed enum in http-core was flagged: " + httpEnum);
            failures++;
        }
        List<Finding> kitData = checkSansIo("sans-io-testkit/src/commonMain/kotlin/K.kt", "data class Row(val a: Int)\n");
        if (kitData.stream().noneMatch(f -> f.rule().equals("sansio-data-class"))) {
            System.err.println("SELFTEST: a data class in the sans-io test kit was not caught: " + kitData);
            failures++;
        }
        String clean = String.join("\n",
            "@Value",
            "public class Behind(public val unretired: Int)",
            "public class CapacityOutOfRange(public val capacity: Int) : IllegalArgumentException()",
            "override fun equals(other: Any?): Boolean = other is CapacityOutOfRange && other.capacity == capacity",
            "fun f(c: Int) { if (c < 1) throw CapacityOutOfRange(c) }",
            "public interface Clock { public suspend fun sleepUntil(time: Nanos) }",
            "public val isGone: Boolean get() = this != Settled",
            "override fun toString(): String = \"Want.More\"",
            "public val Never: Reconnect<Any?> = with(Stop)",
            "override fun decide(end: End<Any?>, dials: Int): ReconnectDecision = GiveUp",
            "");
        List<Finding> cleanFound = checkSansIo("sans-io/src/commonMain/kotlin/com/ditchoom/sansio/C.kt", clean);
        if (!cleanFound.isEmpty()) {
            System.err.println("SELFTEST: clean sans-io code was flagged: " + cleanFound);
            failures++;
        }
        String kitClean = String.join("\n",
            "private enum class Phase { Open, Finished }",
            "private val inBuf = BufferFactory.managed().allocate(holdBound)",
            "override val message: String get() = \"sans-io contract rule $rule broken\"",
            "");
        List<Finding> kitFound = checkSansIo("sans-io-testkit/src/commonMain/kotlin/K.kt", kitClean);
        if (!kitFound.isEmpty()) {
            System.err.println("SELFTEST: test-kit support code was flagged: " + kitFound);
            failures++;
        }
        if (inDataScope("sans-io/src/commonMain/kotlin/com/ditchoom/sansio/Session.kt")) {
            System.err.println("SELFTEST: rule K scans sans-io, which checkSansIo covers with its own R2");
            failures++;
        }
        String reader = "private fun messageOf(thrown: Throwable): String = thrown.message.orEmpty()\n";
        if (!checkSansIo(MESSAGE_READER, reader).isEmpty()) {
            System.err.println("SELFTEST: the one message reader was flagged");
            failures++;
        }
        if (checkSansIo(MESSAGE_READER, reader + reader).isEmpty()) {
            System.err.println("SELFTEST: a second message read in the reader was not flagged");
            failures++;
        }
        if (checkSansIo("sans-io/src/commonMain/kotlin/com/ditchoom/sansio/Other.kt", reader).isEmpty()) {
            System.err.println("SELFTEST: a message read outside the reader was not flagged");
            failures++;
        }
        if (failures == 0) System.out.println("  sans-io: planted " + planted.size() + "/" + planted.size() + " + kit data class, clean 2/2, rule K excludes it");
        return failures;
    }

    // ─── Rule V: a virtual link is not ended by a real thread ─────────────────────────────────────────────────────
    //
    // V: in a test source that opens a virtual link (VirtualTransport, VirtualPair, FakeNetwork), an owner or scope built from
    // `TransportConfig.Default` is refused: its endWork is a real dispatcher, so a graceful end drives the simulated machine from a
    // second thread, now and then (three reds in Http2RedirectTest). The two right ways: `ownerOnTheTest()` (its scheduler and clocks),
    // or `TransportConfig.Default.withEndWork(Dispatchers.Unconfined)` (or `testConfig()`). A text rule: it sees a `ConnectionScope(` call
    // whose arguments name `TransportConfig.Default` and neither `withEndWork` nor `testConfig`, in a file that names a virtual link. A
    // config built in one place and handed to the owner in another is not seen.

    static final Pattern VIRTUAL_LINK = Pattern.compile("\\b(VirtualTransport|VirtualPair|FakeNetwork)\\b");
    static final Pattern OWNER_CALL = Pattern.compile("\\b(ConnectionScope|TransportScope)\\s*\\(");

    static List<Finding> ruleVirtualOwner(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!path.endsWith(".kt") || kindOfSet(setOf(path)) != Kind.TEST) return out;
        String code = strip(source);
        if (!VIRTUAL_LINK.matcher(code).find()) return out;
        Matcher m = OWNER_CALL.matcher(code);
        while (m.find()) {
            int depth = 1;
            int i = m.end();
            while (i < code.length() && depth > 0) {
                char c = code.charAt(i++);
                if (c == '(') depth++;
                else if (c == ')') depth--;
            }
            String args = code.substring(m.end(), i);
            if (args.contains("TransportConfig.Default") && !args.contains("withEndWork") && !args.contains("testConfig")) {
                int line = (int) code.substring(0, m.start()).chars().filter(ch -> ch == '\n').count();
                out.add(new Finding(path, line + 1, "V", "an owner built from TransportConfig.Default beside a virtual link ends on a real thread: use ownerOnTheTest(), or TransportConfig.Default.withEndWork(Dispatchers.Unconfined): "
                    + source.split("\n", -1)[line].strip()));
            }
        }
        return out;
    }

    static List<Finding> virtualOwnerFindings(Path root) throws IOException {
        List<Finding> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>(List.of(root.resolve("src")));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (!path.contains("/build/") && path.endsWith(".kt")) out.addAll(ruleVirtualOwner(path, Files.readString(file)));
                }
            }
        }
        return out;
    }

    static int selfTestVirtualOwner() {
        int failures = 0;
        String old = "val net = VirtualTransport(VirtualClock())\nval owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)\n";
        String path = "http/src/commonTest/kotlin/com/ditchoom/http/Http2RedirectTest.kt";
        List<Finding> found = ruleVirtualOwner(path, old);
        if (found.size() != 1 || !found.get(0).text().contains("ownerOnTheTest()") || !found.get(0).text().contains("withEndWork(Dispatchers.Unconfined)")) {
            System.err.println("SELFTEST: rule V missed the old Http2RedirectTest owner, or its message names no right way: " + found);
            failures++;
        }
        for (String clean : List.of(
            "val net = VirtualTransport(VirtualClock())\nval owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))\n",
            "val net = VirtualPair(x)\nval owner = ConnectionScope(\n    CoroutineScope(SupervisorJob()),\n    testConfig(),\n)\n",
            "val net = FakeNetwork()\nval owner = ownerOnTheTest()\n",
            "val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)\n",
            "// VirtualTransport\nval owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)\n")) {
            if (!ruleVirtualOwner(path, clean).isEmpty()) {
                System.err.println("SELFTEST: rule V flagged a right owner: " + clean);
                failures++;
            }
        }
        if (!ruleVirtualOwner("http/src/commonMain/kotlin/A.kt", old).isEmpty()) {
            System.err.println("SELFTEST: rule V read production code");
            failures++;
        }
        if (failures == 0) System.out.println("  rule V: planted 1/1, clean 5/5");
        return failures;
    }

    // ─── Which source folders are production ──────────────────────────────────────────────────────────────────────
    //
    // One place decides it: kindOfSet(name). A folder named `*Main` (or `main`) is production, one that holds `Test` (or is `test`) is
    // a test, and every other folder a build file adds to a source set (appleNativeImpl, seatShared, handwrittenCodec, ...) is listed in
    // SET_REGISTRY with what it is. A folder under a module's src/ that is neither conventional nor listed fails the check, so a new folder
    // is never skipped by a rule that reads only `*Main`. sourceSetFindings also reads the build files: a `src/<name>/` they mention
    // must be classified, and a registry entry no build file mentions is stale.

    enum Kind { PRODUCTION, TEST, NATIVE_SOURCE, NOT_SHIPPED, UNKNOWN }

    static final Map<String, Kind> SET_REGISTRY = new TreeMap<>();

    static {
        // Production: a build file adds the folder to a main source set (or a *Main set depends on it).
        for (String set : List.of(
            "appleNativeImpl", "posixNativeImpl", "qnetNativeImpl", // per-target srcDir of the Apple, POSIX and qnet actuals (root, io, tcp, udp)
            "appleRssiMacosImpl", "appleRssiDefaultImpl", // :network-monitor, one twin per Apple target
            "appleLoopTimer", "appleDelayTimer", // :tcp, srcDir of the Apple targets' main sets
            "seatShared", "loopShared")) { // :tcp and :io-loop, source sets the main sets depend on
            SET_REGISTRY.put(set, Kind.PRODUCTION);
        }
        // Tests: a build file adds the folder to a test source set, or it holds only test code.
        for (String set : List.of(
            "acceptedSocketScope", "commonTestSupport", "scopedIoModel", "wholeResponse", // commonTest srcDirs
            "browserInterop", "browserInteropShared", "browserSmoke", // :webtransport jsTest and wasmJsTest, the shared one :http3 jvmTest too
            "handwrittenCodec", "loopbackShared", "seamFakes", "stackShared", "http3SendRig", // :http3 test srcDirs
            "checkerPin")) { // :outcome, compiled by a test task against the compiler
            SET_REGISTRY.put(set, Kind.TEST);
        }
        // Not Kotlin: C, Rust and cinterop inputs, built by their own tasks.
        for (String set : List.of("nativeInterop", "jni", "qnet", "tcpnat")) SET_REGISTRY.put(set, Kind.NATIVE_SOURCE);
        // Built or run but never published.
        SET_REGISTRY.put("jvmBenchmark", Kind.NOT_SHIPPED); // :http2 JMH
        SET_REGISTRY.put("image", Kind.NOT_SHIPPED); // the container image of :quic-quiche-diag and -sim
    }

    static boolean isProductionSet(String set) {
        return kindOfSet(set) == Kind.PRODUCTION;
    }

    static Kind kindOfSet(String set) {
        Kind listed = SET_REGISTRY.get(set);
        if (listed != null) return listed;
        if (set.endsWith("Main") || set.equals("main")) return Kind.PRODUCTION;
        if (set.contains("Test") || set.equals("test")) return Kind.TEST;
        return Kind.UNKNOWN;
    }

    /** Folders that hold a `src` tree but are not modules (documentation assets). */
    static final Set<String> NOT_MODULES = Set.of("docs", "node_modules", "build", "kotlin-js-store");

    static final Pattern BUILD_SRC_REFERENCE = Pattern.compile("(?<![\\w.])src/(\\w+)/(?:kotlin|java|resources|jniLibs|baselineProfiles)\\b|(?<![\\w.])\"src/(\\w+)\"");

    /**
     * Every folder under a module's `src/` is classified, every `src/<name>/` a build file names is too, and no registry entry is stale
     * (no folder of that name, or no build file that names it).
     */
    static List<Finding> sourceSetFindings(Path root) throws IOException {
        return sourceSetFindings(root, false);
    }

    static List<Finding> sourceSetFindings(Path root, boolean checkRegistry) throws IOException {
        List<Finding> out = new ArrayList<>();
        Set<String> present = new java.util.TreeSet<>();
        List<Path> modules = new ArrayList<>();
        modules.add(root);
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                String name = dir.getFileName().toString();
                if (!name.startsWith(".") && !NOT_MODULES.contains(name)) modules.add(dir);
            }
        }
        StringBuilder buildText = new StringBuilder();
        for (Path module : modules) {
            Path src = module.resolve("src");
            if (Files.isDirectory(src)) {
                try (Stream<Path> sets = Files.list(src)) {
                    for (Path set : sets.filter(Files::isDirectory).sorted().toList()) {
                        String name = set.getFileName().toString();
                        present.add(name);
                        if (kindOfSet(name) == Kind.UNKNOWN) {
                            out.add(new Finding(root.relativize(set).toString().replace('\\', '/'), 0, "scope",
                                "the source folder " + name + " is one no rule can classify: name it *Main or *Test, or list it in CoreDefaultsCheck.SET_REGISTRY as production, test, native or not shipped"));
                        }
                    }
                }
            }
            try (Stream<Path> files = Files.list(module)) {
                for (Path build : files.filter(p -> p.getFileName().toString().endsWith(".gradle.kts")).sorted().toList()) {
                    String text = Files.readString(build);
                    buildText.append(text).append('\n');
                    Matcher m = BUILD_SRC_REFERENCE.matcher(text);
                    java.util.TreeSet<String> named = new java.util.TreeSet<>();
                    while (m.find()) named.add(m.group(1) != null ? m.group(1) : m.group(2));
                    for (String name : named) {
                        if (kindOfSet(name) == Kind.UNKNOWN) {
                            out.add(new Finding(root.relativize(build).toString().replace('\\', '/'), 0, "scope",
                                "the build names src/" + name + "/ and no rule can classify it: list it in CoreDefaultsCheck.SET_REGISTRY"));
                        }
                    }
                }
            }
        }
        if (checkRegistry) {
            for (String module : publishedModules(root)) {
                if (UNPUBLISHED.contains(module)) out.add(new Finding(module + "/build.gradle.kts", 0, "scope", module + " is in UNPUBLISHED but its build applies the publish plugin: every production rule skips it"));
            }
        }
        if (checkRegistry) {
            // checkSplitPackages (build-logic) decides "shipped" by its own list; it must hold every folder this registry says is not production.
            Path plugin = root.resolve("build-logic/conventions/src/main/kotlin/com/ditchoom/conventions/SplitPackages.kt");
            if (Files.isRegularFile(plugin)) {
                Matcher listed = Pattern.compile("NOT_MAIN\\s*=\\s*setOf\\(([^)]*)\\)").matcher(Files.readString(plugin));
                Set<String> notMain = new java.util.TreeSet<>();
                if (listed.find()) {
                    Matcher names = Pattern.compile("\"(\\w+)\"").matcher(listed.group(1));
                    while (names.find()) notMain.add(names.group(1));
                }
                for (var entry : SET_REGISTRY.entrySet()) {
                    String name = entry.getKey();
                    boolean shipped = entry.getValue() == Kind.PRODUCTION;
                    boolean skipped = name.toLowerCase().contains("test") || notMain.contains(name);
                    if (entry.getValue() != Kind.NATIVE_SOURCE && shipped == skipped) {
                        out.add(new Finding(root.relativize(plugin).toString().replace('\\', '/'), 0, "scope", "checkSplitPackages and SET_REGISTRY disagree on " + name
                            + ": the plugin " + (skipped ? "skips" : "reads") + " it, the registry says " + entry.getValue() + " (edit NOT_MAIN)"));
                    }
                }
            }
        }
        for (String name : checkRegistry ? SET_REGISTRY.keySet() : Set.<String>of()) {
            if (!present.contains(name)) out.add(new Finding("scripts/CoreDefaultsCheck.java", 0, "scope", "stale SET_REGISTRY entry: no module has src/" + name + "/"));
            else if (!buildText.toString().contains(name) && !name.equals("image")) {
                out.add(new Finding("scripts/CoreDefaultsCheck.java", 0, "scope", "SET_REGISTRY entry " + name + " is named by no build file: guessed, or stale"));
            }
        }
        return out;
    }

    /** The source folder a repository-relative path sits in (`m/src/<set>/...` or `src/<set>/...`), or the empty string. */
    static String setOf(String path) {
        String[] parts = path.replace('\\', '/').split("/");
        if (parts.length >= 3 && parts[0].equals("src")) return parts[1];
        if (parts.length >= 4 && parts[1].equals("src")) return parts[2];
        return "";
    }

    static void plant(Path root, String file, String text) throws IOException {
        Path p = root.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    static int selfTestSourceSets() {
        int failures = 0;
        // A violation of each rule's scope, in folders a build file adds to a production set under a name that does not end in Main.
        String[] production = {"udp/src/appleNativeImpl/kotlin/A.kt", "udp/src/qnetNativeImpl/kotlin/A.kt", "tcp/src/seatShared/kotlin/A.kt",
            "io/src/posixNativeImpl/kotlin/A.kt", "tcp/src/appleLoopTimer/kotlin/A.kt", "network-monitor/src/appleRssiMacosImpl/kotlin/A.kt"};
        for (String path : production) {
            String set = setOf(path);
            if (!isProductionSet(set)) {
                System.err.println("SELFTEST: " + set + " is a production folder but kindOfSet does not say so");
                failures++;
            }
            if (!inDataScope(path) || !inGeneratorScope(path) || !inPackageScope(path) || !inTimeScope(path) || !isProductionPath(path)) {
                System.err.println("SELFTEST: a rule scope skips production folder " + path);
                failures++;
            }
        }
        String[] tests = {"tcp/src/acceptedSocketScope/kotlin/A.kt", "http3/src/handwrittenCodec/kotlin/A.kt", "http3/src/loopbackShared/kotlin/A.kt",
            "http/src/wholeResponse/kotlin/A.kt", "webtransport/src/browserInterop/kotlin/A.kt", "http3/src/stackShared/kotlin/A.kt"};
        for (String path : tests) {
            if (kindOfSet(setOf(path)) != Kind.TEST) {
                System.err.println("SELFTEST: " + path + " is test code but kindOfSet does not say so");
                failures++;
            }
            if (isProductionSet(setOf(path)) || inDataScope(path) || inGeneratorScope(path) || inPackageScope(path) || inTimeScope(path)) {
                System.err.println("SELFTEST: a production rule reads test folder " + path);
                failures++;
            }
            if (!inSpeedScope(path) || !inRealTimeScope(path)) {
                System.err.println("SELFTEST: a test rule skips test folder " + path);
                failures++;
            }
        }
        if (kindOfSet("jvmBenchmark") == Kind.PRODUCTION || kindOfSet("jni") != Kind.NATIVE_SOURCE || kindOfSet("commonMain") != Kind.PRODUCTION
            || kindOfSet("main") != Kind.PRODUCTION || kindOfSet("test") != Kind.TEST || kindOfSet("jvmTest") != Kind.TEST
            || kindOfSet("mysterySet") != Kind.UNKNOWN) {
            System.err.println("SELFTEST: kindOfSet misclassifies a conventional, native or unknown folder");
            failures++;
        }
        try {
            Path root = Files.createTempDirectory("scopecheck");
            String a = "udp/src/appleNativeImpl/kotlin/com/ditchoom/udp/A.kt";
            plant(root, a, "package com.ditchoom.udp\nval t = kotlin.time.Clock.System.now()\nsealed interface R {\n    class Leaf(val x: Int) : R\n}\n");
            plant(root, "udp/src/commonMain/kotlin/com/ditchoom/udp/B.kt", "package com.ditchoom.udp\n");
            plant(root, "udp/src/commonTest/kotlin/com/ditchoom/udp/T.kt", "package com.ditchoom.udp\n");
            Map<String, List<String>> scopes = new TreeMap<>();
            scopes.put("timeScope", timeScope(root).stream().map(p -> root.relativize(p).toString()).toList());
            scopes.put("generatorScope", generatorScope(root).stream().map(p -> root.relativize(p).toString()).toList());
            scopes.put("dataScope", dataScope(root).stream().map(Source::path).toList());
            scopes.put("packageScope", packageScope(root).stream().map(Source::path).toList());
            scopes.put("mainSources", mainSources(root, "udp").stream().map(p -> root.relativize(p).toString()).toList());
            for (var scope : scopes.entrySet()) {
                if (scope.getValue().stream().noneMatch(p -> p.contains("appleNativeImpl"))) {
                    System.err.println("SELFTEST: " + scope.getKey() + " did not read a file in appleNativeImpl: " + scope.getValue());
                    failures++;
                }
                if (scope.getValue().stream().anyMatch(p -> p.contains("commonTest"))) {
                    System.err.println("SELFTEST: " + scope.getKey() + " read a test file: " + scope.getValue());
                    failures++;
                }
            }
            if (ruleTime(a, Files.readString(root.resolve(a))).isEmpty()) {
                System.err.println("SELFTEST: rule T did not find a direct clock read in appleNativeImpl");
                failures++;
            }
            if (ruleDataVariants(dataScope(root)).stream().noneMatch(f -> f.file().contains("appleNativeImpl"))) {
                System.err.println("SELFTEST: rule K did not find a data variant in appleNativeImpl");
                failures++;
            }
            if (!sourceSetFindings(root).isEmpty()) {
                System.err.println("SELFTEST: classified folders were reported: " + sourceSetFindings(root));
                failures++;
            }
            plant(root, "udp/src/mysterySet/kotlin/com/ditchoom/udp/C.kt", "package com.ditchoom.udp\n");
            List<Finding> unknown = sourceSetFindings(root);
            if (unknown.size() != 1 || !unknown.get(0).text().contains("mysterySet")) {
                System.err.println("SELFTEST: an unclassified source folder was not reported once, by name: " + unknown);
                failures++;
            }
            plant(root, "udp/build.gradle.kts", "kotlin.sourceSets.named(\"commonTest\") { kotlin.srcDir(\"src/elsewhere/kotlin\") }\n");
            if (sourceSetFindings(root).stream().noneMatch(f -> f.text().contains("elsewhere"))) {
                System.err.println("SELFTEST: a folder named only by a build file was not reported");
                failures++;
            }
            // The burn-down list holds old hits of a newly scoped folder, but a new hit there still fails.
            String listed = "udp/src/appleNativeImpl/kotlin/com/ditchoom/udp/Listed.kt";
            plant(root, listed, "package com.ditchoom.udp\nval a: Int? = null\n");
            String text = Files.readString(root.resolve(listed)) + "val b: Int? = null\n";
            List<Finding> hits = new ArrayList<>();
            for (Path file : mainSources(root, "udp")) {
                String rel = root.relativize(file).toString().replace('\\', '/');
                if (rel.equals(listed)) hits.addAll(ruleStrict(rel, text));
            }
            Map<String, Allowed> held = new LinkedHashMap<>();
            held.put(listed + "|Z:nullable", new Allowed(listed, "Z:nullable", 1, "burn-down"));
            List<Finding> left = allowListed(root, Set.of("Z:nullable"), hits, new ArrayList<>(), held, new int[1]);
            if (left.size() != 1 || !left.get(0).text().contains("over the allow-listed 1")) {
                System.err.println("SELFTEST: a new nullable in a listed appleNativeImpl file passed (hits " + hits.size() + "): " + left);
                failures++;
            }
            if (allowListed(root, Set.of("Z:nullable"), hits.subList(0, 1), new ArrayList<>(), held, new int[1]).size() != 0) {
                System.err.println("SELFTEST: a listed hit in appleNativeImpl failed");
                failures++;
            }
            plant(root, "build-logic/conventions/src/main/kotlin/com/ditchoom/conventions/SplitPackages.kt", "private val NOT_MAIN = setOf(\"image\")\n");
            List<Finding> registry = sourceSetFindings(root, true);
            if (registry.stream().noneMatch(f -> f.text().contains("disagree on handwrittenCodec"))
                || registry.stream().anyMatch(f -> f.text().contains("disagree on image") || f.text().contains("disagree on commonTestSupport"))
                || registry.stream().noneMatch(f -> f.text().contains("no module has src/seatShared/"))) {
                System.err.println("SELFTEST: the registry check missed a test folder checkSplitPackages reads, or a stale entry, or flagged a skipped one: " + registry);
                failures++;
            }
        } catch (IOException e) {
            System.err.println("SELFTEST: source-set fixture failed: " + e);
            failures++;
        }
        if (failures == 0) System.out.println("  rule scope: production " + production.length + "/" + production.length + ", tests " + tests.length + "/" + tests.length + ", unknown folder reported");
        return failures;
    }

    // ── Z:ring-cancel ──
    /**
     * The kernel may answer an io_uring cancel that its operation was running just then; the operation can wait on after that, and only
     * the one who asked could ask again. So every cancel goes through the ring's loop, which holds it until it is answered: a caller asks with
     * `IoUringManager.cancelOperation`, and only `RingCancels.kt` prepares the entry and `RingKernel.kt` makes the call that needs none.
     */
    static final Pattern RING_CANCEL = Pattern.compile("(?<!\\w)(io_uring_prep_cancel\\w*|io_uring_prep_poll_remove|io_uring_register_sync_cancel|IORING_OP_ASYNC_CANCEL|IORING_OP_POLL_REMOVE)(?!\\w)");
    static final Set<String> RING_CANCEL_HOMES = Set.of(
        "io-loop/src/linuxMain/kotlin/com/ditchoom/io/loop/uring/RingCancels.kt",
        "io-loop/src/linuxMain/kotlin/com/ditchoom/io/loop/uring/RingKernel.kt");

    static List<Finding> ruleRingCancel(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (RING_CANCEL_HOMES.contains(path) || path.contains("/test/") || path.contains("Test/") || path.startsWith("benchmarks/")) return out;
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (RING_CANCEL.matcher(code[i]).find()) out.add(new Finding(path, i + 1, "Z:ring-cancel", raw[i].strip()));
        }
        return out;
    }

    // ── Z:sigpipe-socket ──
    /**
     * A send on a socket the system took back (iOS does it to an app it suspended) or whose peer is gone raises SIGPIPE, which ends the whole
     * process. Darwin has no `MSG_NOSIGNAL`, so every socket made there asks for EPIPE at creation: in Kotlin/Native the call stands in
     * `noSigpipe( )`, in our C it is a helper that sets SO_NOSIGPIPE (`qn_socket`, `nw_socket`), and the bare `socket(` or `accept(` is
     * refused. Linux has the flag on the send, so a Kotlin/Native or C send that names none is refused there.
     */
    static final Pattern SOCKET_MAKERS = Pattern.compile("(?<![\\w.])(socket|accept|accept4)\\s*\\(");
    static final Pattern SENDS = Pattern.compile("(?<![\\w.])(send|sendto|sendmsg|sendmmsg)\\s*\\(");

    /** Whether [name] is a call the file imports from the platform, so a function of ours of the same name is none. */
    static boolean importsFromPlatform(String source, String name) {
        if (Pattern.compile("^import platform\\.(posix|linux|darwin)\\.\\*", Pattern.MULTILINE).matcher(source).find()) return true;
        return Pattern.compile("^import (platform\\.\\w+|com\\.ditchoom\\.[\\w.]*linux)\\." + name + "\\s*$", Pattern.MULTILINE).matcher(source).find();
    }

    static List<Finding> ruleSigpipeSocket(String path, String source) {
        List<Finding> out = new ArrayList<>();
        boolean kotlin = path.endsWith(".kt");
        if (kotlin && !source.contains("import platform.")) return out;
        if (path.contains("/test/") || path.contains("Test/") || path.startsWith("benchmarks/") || path.startsWith("testkit/") || path.startsWith("testsuite/")) return out;
        String[] code = strip(source).split("\n", -1);
        String[] raw = source.split("\n", -1);
        boolean appleKotlin = path.contains("apple");
        boolean linuxKotlin = path.contains("linux");
        for (int i = 0; i < code.length; i++) {
            if (raw[i].startsWith("#")) continue;
            Matcher make = SOCKET_MAKERS.matcher(code[i]);
            while (make.find()) {
                String before = code[i].substring(0, make.start());
                if (before.stripTrailing().endsWith("fun") || before.stripTrailing().endsWith("int") && code[i].contains(") {") && !code[i].contains("=")) continue;
                if (kotlin) {
                    if (!appleKotlin || !importsFromPlatform(source, make.group(1)) || before.endsWith("noSigpipe(")) continue;
                } else {
                    // The helper's own call stands next to the option it sets.
                    boolean told = false;
                    for (int j = i; j < Math.min(i + 6, code.length); j++) told |= code[j].contains("SO_NOSIGPIPE");
                    if (told || path.contains("linux") || path.contains("LinuxSockets")) continue;
                }
                out.add(new Finding(path, i + 1, "Z:sigpipe-socket", raw[i].strip()));
            }
            Matcher send = SENDS.matcher(code[i]);
            while (send.find()) {
                String before = code[i].substring(0, send.start());
                if (before.stripTrailing().endsWith("fun") || before.endsWith("::") || before.stripTrailing().endsWith("int")) continue;
                boolean named = false;
                for (int j = i; j < Math.min(i + 4, code.length); j++) named |= code[j].contains("NOSIGNAL") || code[j].contains("SEND_FLAGS");
                if (named) continue;
                if (kotlin ? (!linuxKotlin || !importsFromPlatform(source, send.group(1))) : (path.contains("NwUdp") || path.contains("NWHelpers") || path.contains("test/"))) continue;
                out.add(new Finding(path, i + 1, "Z:sigpipe-socket", raw[i].strip()));
            }
        }
        return out;
    }

    /** The C the published modules are built from: cinterop definitions and the natives' sources, without their tests and without what others wrote. */
    static List<Path> sigpipeNativeSources(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String module : publishedModules(root)) {
            Path src = module.isEmpty() ? root.resolve("src") : root.resolve(module).resolve("src");
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> walk = Files.walk(src)) {
                walk.filter(p -> p.toString().matches(".*\\.(c|h|def)$") && !p.toString().contains("/test/") && !p.toString().contains("liburing"))
                    .sorted().forEach(out::add);
            }
        }
        return out;
    }

    static void selfTest() {
        int failures = 0;
        Map<String, int[]> perRule = new TreeMap<>();
        for (var entry : LEGACY_PLANTED.entrySet()) {
            List<Finding> found = check("planted-" + entry.getKey() + ".kt", "loop", entry.getValue() + "\n");
            int[] counts = perRule.computeIfAbsent(entry.getKey(), k -> new int[3]);
            counts[0]++;
            if (found.stream().anyMatch(f -> f.rule().equals(entry.getKey()))) counts[1]++;
            else {
                System.err.println("SELFTEST: a planted " + entry.getKey() + " violation was not caught: " + found);
                failures++;
            }
        }
        List<String> literalPlants = List.of(
            "fun f() = QuicError.InternalError(\"boom\")",
            "fun f() = StreamFailureException(\n    id,\n    \"stream $id closed\",\n)",
            "class E : Exception(\"x\")",
            "class E(val id: Long) : Exception() { override val message: String = \"stream\" }",
            "val e = X(message = \"sentence\")",
            "fun f(e: Exception) = e.message.orEmpty().contains(x)",
            "fun f(e: Exception) = e?.message");
        for (String plant : literalPlants) {
            List<Finding> found = check("planted-literal.kt", "loop", plant + "\n");
            int[] counts = perRule.computeIfAbsent("message-exception-literal", k -> new int[3]);
            counts[0]++;
            if (found.stream().anyMatch(f -> f.rule().equals("message-exception-literal"))) counts[1]++;
            else {
                System.err.println("SELFTEST: a planted message-exception-literal was not caught: " + plant);
                failures++;
            }
        }
        List<Finding> typedOnly = check("typed.kt", "loop", String.join("\n",
            "fun f() = QuicStreamClosedException(id, QuicStreamSide.Read)",
            "fun g(e: Exception) = Wrapped(e)",
            "fun h(): Exception = lastFailure",
            "fun i() = QuicCloseException(reason, QuicCloseCircumstance.Released)",
            "val text = \"the word Exception( and .message in a string\"",
            "// IllegalStateException(\"in a comment\") e.message",
            ""));
        if (!typedOnly.isEmpty()) {
            System.err.println("SELFTEST: typed exceptions were flagged: " + typedOnly);
            failures++;
        }
        String clean = String.join("\n",
            "/** synchronized, null, error(\"x\"), ByteArray and suspend in a comment are not code. */",
            "// var flag: Boolean = true",
            "fun ready(): Boolean = a ?: b",
            "fun first(): Int = list.firstOrNull()?.size ?: 0",
            "val label = \"String? error( suspend throw ByteArray\"",
            "fun start(loop: Loop) { thread.start() }",
            "@Suppress(\"NoByteArrayInProd\") // the java.net.InetAddress boundary",
            "fun bytes(): ByteArray = address.address",
            "fun <T : Any> pick(items: List<T>): T = items[0]",
            "fun read(factory: BufferFactory) = factory.allocate(1500)",
            "override val isOpen: Boolean get() = use.load() !== Use.Closed",
            "");
        List<Finding> cleanFindings = check("clean.kt", "loop", clean);
        if (!cleanFindings.isEmpty()) {
            System.err.println("SELFTEST: clean code was flagged: " + cleanFindings);
            failures++;
        }
        List<Finding> edgeTimeout = check("edge.kt", "edge", "import kotlinx.coroutines.withTimeout\nsuspend fun g() = withTimeout(d) { h() }\n");
        if (edgeTimeout.stream().filter(f -> f.rule().equals("throwing-timeout")).count() != 2) {
            System.err.println("SELFTEST: a throwing timeout in the edge, its import and its call, was not caught twice: " + edgeTimeout);
            failures++;
        }
        List<Finding> madeCancel = check("dial.kt", "edge", String.join("\n",
            "within(limit, { throw CancellationException(\"timed out\") }) { connect() }",
            "throw kotlinx.coroutines.CancellationException(\"gone\")",
            "catch (e: CancellationException) { throw e }",
            "scope.cancel(CancellationException(\"closed\"))",
            ""));
        if (madeCancel.stream().filter(f -> f.rule().equals("made-cancellation")).count() != 2) {
            System.err.println("SELFTEST: a failure thrown as a cancellation was not caught twice: " + madeCancel);
            failures++;
        }
        List<Finding> laneLoads = check("CoreQuicheApi.jvm.kt", "edge", String.join("\n",
            "internal actual fun OnSetupLane.loadCoreQuicheApi(): QuicheApi = loadQuicheApi()",
            "internal actual fun SetupLaneProof.loadNetStack(): NetStack =",
            "    if (isWindows()) jdk() else NetStack.Native(loadNetShim(), MILLISECOND)",
            ""));
        if (laneLoads.stream().anyMatch(f -> f.rule().equals("lane-only-load"))) {
            System.err.println("SELFTEST: loads behind the lane's proof were flagged: " + laneLoads);
            failures++;
        }
        List<Finding> madeProof = check("Elsewhere.kt", "edge", "internal class Fake : SetupLaneProof()\n");
        if (madeProof.stream().noneMatch(f -> f.rule().equals("lane-only-load"))) {
            System.err.println("SELFTEST: a proof made outside the lane was not caught: " + madeProof);
            failures++;
        }
        List<Finding> answeredTimeout = check("edge.kt", "edge", "suspend fun g() = withTimeoutOrNull(d) { h() } ?: Answer.Late\n");
        if (!answeredTimeout.isEmpty()) {
            System.err.println("SELFTEST: a withTimeoutOrNull mapped to an answer was flagged: " + answeredTimeout);
            failures++;
        }
        List<Finding> edgeThrow = check("edge.kt", "edge", "fun f(): Nothing = throw Gone(id)\nsuspend fun g() = Unit\n");
        if (!edgeThrow.isEmpty()) {
            System.err.println("SELFTEST: the edge may throw and suspend, but was flagged: " + edgeThrow);
            failures++;
        }
        cases();
        Map<String, int[]> composition = new LinkedHashMap<>();
        for (Case c : CASES) {
            int[] counts = composition.computeIfAbsent(c.rule(), k -> new int[4]);
            boolean hit = analyzeAll(c.sources(), c.wholeTree()).stream().anyMatch(f -> f.rule().equals(c.rule()));
            if (c.planted()) {
                counts[0]++;
                if (hit) counts[1]++;
                else {
                    System.err.println("SELFTEST: a planted " + c.rule() + " case was not caught: " + c.files()[0] + "\n" + c.files()[1]);
                    failures++;
                }
            } else {
                counts[2]++;
                if (!hit) counts[3]++;
                else {
                    System.err.println("SELFTEST: a clean " + c.rule() + " case was flagged: " + c.files()[0] + "\n" + c.files()[1]
                        + "\n  " + analyzeAll(c.sources(), c.wholeTree()).stream().filter(f -> f.rule().equals(c.rule())).toList());
                    failures++;
                }
            }
        }
        for (String rule : List.of("D", "S", "W", "E", "O", "I", "N", "B", "V", "F", "Q", "T", "P", "M", "C", "L", "H")) {
            int[] counts = composition.get(rule);
            if (counts == null || counts[1] == 0) {
                System.err.println("SELFTEST: rule " + rule + " caught no planted case");
                failures++;
            }
        }
        failures += selfTestRecorded();
        failures += selfTestGenerator();
        failures += selfTestTime();
        failures += selfTestMemory();
        failures += selfTestDataVariants();
        failures += selfTestSansIo();
        failures += selfTestLoopSize();
        failures += selfTestIdleEquality();
        failures += selfTestDetailWithoutElse();
        failures += selfTestPackage();
        failures += selfTestTwin();
        failures += selfTestFacts();
        failures += selfTestFailures();
        failures += selfTestSpeed();
        failures += selfTestAllowList();
        failures += selfTestPort();
        failures += selfTestIdle();
        failures += selfTestSurrogate();
        failures += selfTestTestResult();
        failures += selfTestJdk17();
        failures += selfTestCause();
        failures += selfTestDeadline();
        failures += selfTestSourceSets();
        failures += selfTestVirtualOwner();
        if (failures > 0) System.exit(1);
        int legacyCaught = perRule.values().stream().mapToInt(c -> c[1]).sum();
        System.out.println("CoreDefaultsCheck selftest: legacy rules, " + legacyCaught + " planted violations caught, clean code passes");
        perRule.forEach((rule, c) -> System.out.println("  rule " + rule + ": planted " + c[1] + "/" + c[0]));
        composition.forEach((rule, c) -> System.out.println("  rule " + rule + ": planted " + c[1] + "/" + c[0] + ", clean " + c[3] + "/" + c[2]));
    }


    /**
     * What reads the time directly: the monotonic and wall clocks of Kotlin, the JVM, Apple, Node and POSIX. Library logic
     * reads time only through the clocks its configuration or its parent hands it (`Clocks`, `Clock`, a `TimeSource`).
     */
    static final Pattern DIRECT_TIME = Pattern.compile(
        "\\bTimeSource\\s*\\.\\s*Monotonic\\b|\\bClock\\s*\\.\\s*System\\b|\\bSystem\\s*\\.\\s*(?:nanoTime|currentTimeMillis)\\b"
            + "|\\bNSDate\\b|\\bDate\\s*\\.\\s*now\\b|\\bperformance\\s*\\.\\s*now\\b|\\bprocess\\s*\\.\\s*hrtime\\b"
            + "|\\bclock_gettime\\w*\\b|\\bmach_absolute_time\\b|\\bgetTimeMillis\\b|\\bgetTimeNanos\\b|\\bInstant\\s*\\.\\s*now\\b"
            + "|\\bSystemClock\\s*\\.|\\bgettimeofday\\b|\\bCLOCK_(?:MONOTONIC|REALTIME|UPTIME_RAW)\\b"
            // The process's own bundle and the process's monotonic clock: a component takes the clocks it is handed.
            + "|\\bClocks\\s*\\.\\s*System\\b|\\bMonotonicClock\\b");

    /**
     * The one place the process's clocks may be named outside the providers: the DEFAULT value of a configuration's clocks
     * (`clocks: Clocks = Clocks.System`, `clocks = Clocks.System`, `clock: Clock = MonotonicClock`), where the user's default
     * configuration is built. Anything else that reaches the global (`Clocks.System.marks`, `MonotonicClock.now()`, a getter or
     * a secondary constructor that supplies it) is a component choosing its own clock instead of taking its parent's.
     */
    static final Pattern CLOCK_DEFAULT = Pattern.compile(
        "\\b\\w*[cC]locks\\s*(?::\\s*[\\w.<>?]+)?\\s*=\\s*Clocks\\s*\\.\\s*System\\b(?!\\s*\\.)"
            + "|\\b\\w*[cC]locks?\\s*(?::\\s*[\\w.<>?]+)?\\s*=\\s*MonotonicClock\\b(?!\\s*\\.)");

    /** Test support published as libraries: it measures real time for the tests that use it, and is not the library's logic. */
    static final Set<String> TIME_TEST_SUPPORT = Set.of("testkit", "testsuite", "io-testkit", "io-loop-testkit", "sans-io-testkit");

    /**
     * The files that ARE the system clocks: the one provider of the monotonic and wall clocks (`SystemClocks.kt`), and the
     * platform's raw monotonic reading its loops and libquiche share a base with (`MonotonicNanos*`, `ChannelLoopSeam*`).
     */
    static boolean isTimeProvider(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.matches("SystemClocks(\\.\\w+)?\\.kt") || name.startsWith("MonotonicNanos") || name.startsWith("ChannelLoopSeam")
            || name.equals("AppleDeadlineTimer.kt") || name.equals("MonotonicClock.kt");
    }

    /** Whether [path] (relative to the repository root, `/`-separated) is a production source rule T reads. */
    static boolean inTimeScope(String path) {
        String[] parts = path.split("/");
        if (UNPUBLISHED.contains(parts[0]) || TIME_TEST_SUPPORT.contains(parts[0]) || !path.endsWith(".kt")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        if (parts.length < src + 3 || !parts[src].equals("src")) return false;
        // Every production source set: the Main sets, and the shared ones the targets add by srcDir (appleNativeImpl, seatShared, ...).
        if (!isProductionSet(parts[src + 1])) return false;
        return !isTimeProvider(path);
    }

    static List<Path> timeScope(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                walk.filter(Files::isRegularFile)
                    .filter(p -> inTimeScope(root.relativize(p).toString().replace('\\', '/')))
                    .sorted()
                    .forEach(out::add);
            }
        }
        return out;
    }

    /**
     * T: no production source reads time directly. Every deadline, age, expiry and certificate-validity check reads the
     * clock its configuration or its parent gave it, so a simulation that drives the clock drives all of them and nothing
     * waits on its own schedule. The system's clocks are named in `SystemClocks.kt` alone (and the raw platform readings
     * `MonotonicNanos*`, `ChannelLoopSeam*`, and the Apple OS timer thread `AppleDeadlineTimer.kt`).
     */
    static List<Finding> ruleTime(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inTimeScope(path)) return out;
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (code[i].stripLeading().startsWith("import ")) continue;
            if (CLOCK_DEFAULT.matcher(code[i]).find() && !hasOtherDirectTime(code[i])) continue;
            if (DIRECT_TIME.matcher(code[i]).find()) out.add(new Finding(path, i + 1, "T", raw[i]));
        }
        return out;
    }

    /** Whether [line] reads time directly besides the config-default form [CLOCK_DEFAULT] allows. */
    static boolean hasOtherDirectTime(String line) {
        return DIRECT_TIME.matcher(CLOCK_DEFAULT.matcher(line).replaceAll(" ")).find();
    }

    /** T's planted and clean cases. */
    static int selfTestTime() {
        int failures = 0;
        String main = "quic-quiche/src/quicheMain/kotlin/com/ditchoom/quic/quiche/core/edge/Deadline.kt";
        Map<String, String> planted = Map.ofEntries(
            Map.entry("val began = TimeSource.Monotonic.markNow()", main),
            Map.entry("val at = kotlin.time.Clock.System.now()", "quic/src/commonMain/kotlin/A.kt"),
            Map.entry("val t = System.nanoTime()", "tcp/src/commonJvmMain/kotlin/B.kt"),
            Map.entry("val t = System.currentTimeMillis()", "src/commonJvmMain/kotlin/C.kt"),
            Map.entry("val d = NSDate()", "tcp/src/appleNativeImpl/kotlin/D.kt"),
            Map.entry("val t = Date.now()", "tcp/src/jsMain/kotlin/E.kt"),
            Map.entry("val t = performance.now()", "udp/src/jsMain/kotlin/F.kt"),
            Map.entry("clock_gettime(CLOCK_MONOTONIC, ts.ptr)", "tcp/src/linuxMain/kotlin/G.kt"),
            Map.entry("val t = mach_absolute_time()", "udp/src/appleMain/kotlin/H.kt"),
            Map.entry("val t = Instant.now()", "src/commonMain/kotlin/I.kt"),
            Map.entry("val t = getTimeMillis()", "file/src/commonMain/kotlin/J.kt"),
            // The process's bundle reached from inside a component, not handed down: not injection.
            Map.entry("private val marks: TimeSource = Clocks.System.marks", "io-loop/src/linuxMain/kotlin/K.kt"),
            Map.entry("notBefore: Instant = Clocks.System.wall.now() - skew,", "quic/src/commonMain/kotlin/L.kt"),
            Map.entry("val began = com.ditchoom.io.Clocks.System.wall.now()", "tcp/src/commonJvmMain/kotlin/M.kt"),
            Map.entry("class Memory(private val timeSource: TimeSource = Clocks.System.marks)", "quic/src/commonMain/kotlin/N.kt"),
            Map.entry("override val clock: Clock get() = MonotonicClock", "tcp/src/commonMain/kotlin/O.kt"),
            Map.entry(") : this(source, leases, bound, MonotonicClock)", "src/commonMain/kotlin/P.kt"),
            Map.entry("val at = MonotonicClock.now()", "quic-quiche/src/quicheMain/kotlin/Q.kt"),
            Map.entry("val c = Clocks.System", "src/commonMain/kotlin/R.kt"));
        for (var entry : planted.entrySet()) {
            if (ruleTime(entry.getValue(), entry.getKey() + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted T case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = Map.ofEntries(
            Map.entry("val began = clocks.marks.markNow()\nval now = clocks.wall.now()", main),
            Map.entry("/** Not TimeSource.Monotonic: */\n// System.nanoTime()\nval s = \"Clock.System.now()\"", main),
            Map.entry("val began = TimeSource.Monotonic.markNow() // test", "quic-quiche/src/jvmTest/kotlin/A.kt"),
            Map.entry("val began = TimeSource.Monotonic.markNow() // kit", "testkit/src/commonMain/kotlin/flight/B.kt"),
            Map.entry("val system = Clock.System", "io/src/commonMain/kotlin/com/ditchoom/io/SystemClocks.kt"),
            Map.entry("actual fun monotonicNanos(): Long = System.nanoTime()", "quic-quiche/src/commonJvmMain/kotlin/com/ditchoom/quic/quiche/core/time/MonotonicNanos.jvm.kt"),
            Map.entry("actual fun monotonicNanos(): Long = System.nanoTime() // seam", "io-loop/src/commonJvmMain/kotlin/com/ditchoom/io/loop/ChannelLoopSeam.jvm.kt"),
            Map.entry("val t = System.nanoTime() // bench", "benchmarks/jvm/src/main/kotlin/Bench.kt"),
            Map.entry("val t = System.nanoTime() // jmh", "http2/src/jvmBenchmark/kotlin/Bench.kt"),
            Map.entry("import platform.posix.CLOCK_MONOTONIC", "tcp/src/appleLoopTimer/kotlin/I.kt"),
            // Where a user's default configuration is built, the process's clocks are the default value.
            Map.entry("    val clocks: Clocks = Clocks.System,", "quic-quiche/src/quicheMain/kotlin/S.kt"),
            Map.entry("fun build(clocks: Clocks = Clocks.System) {}", "quic/src/commonMain/kotlin/T.kt"),
            Map.entry("val config = Config(clocks = Clocks.System)", "src/commonMain/kotlin/U.kt"),
            Map.entry("private val datagramClocks: Clocks = Clocks.System", "udp/src/linuxMain/kotlin/V.kt"),
            Map.entry("    private val clock: Clock = MonotonicClock,", "io/src/commonMain/kotlin/W.kt"),
            Map.entry("internal object MonotonicClock : LoopClock {", "quic-quiche/src/quicheMain/kotlin/com/ditchoom/quic/quiche/core/time/MonotonicClock.kt"));
        for (var entry : clean.entrySet()) {
            List<Finding> found = ruleTime(entry.getValue(), entry.getKey() + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean T case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule T: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /**
     * What names transport memory directly: the process's I/O pool, GC-managed FFM buffers, the buffer companion's own allocator
     * and a pool built inside a component. Transport memory comes from the factory the configuration injects
     * (`TransportConfig.bufferFactory`, `memory` parameters), as time comes from the injected clocks.
     */
    static final Pattern DIRECT_MEMORY = Pattern.compile(
        "\\bBufferPool\\s*\\.\\s*io\\b|\\bFfmAutoBuffer\\b|\\bPlatformBuffer\\s*\\.\\s*allocate\\b|\\bBufferPool\\s*\\(");

    /** The one place `BufferPool.io` may be named outside the allowlist: the DEFAULT of a configuration's factory (`bufferFactory = BufferPool.io`, `memory: BufferFactory = BufferPool.io`). */
    static final Pattern MEMORY_DEFAULT = Pattern.compile(
        "\\b(?:\\w*[bB]ufferFactory|memory)\\s*(?::\\s*BufferFactory)?\\s*=\\s*BufferPool\\s*\\.\\s*io\\b(?!\\s*\\.)");

    /**
     * Files allowed to name a pool, each for one documented reason:
     * `ReadBufferSource.kt` adapts the INJECTED factory to a pool (and is the injected pool itself when it is one);
     * `Staging.kt` does the same for the buffers a link stages (an encoded value, a frame joined across reads);
     * `QuicSeam.kt` does the same over `connection.bufferFactory`;
     * `LoopBuffers.kt` is a per-loop pool over the injected factory; `Http3SendRig.kt` is a benchmark rig, not shipped;
     * `NativeSendWindow.kt` is a known backlog entry (a private send-staging pool over `deterministic()`, S5's owned send replaces it).
     * `PipeMemory.kt` makes the one pool an HTTP/2 connection's stream pipes stage their joined frames in (the injected factory, capped).
     * `StagedMemory.kt` is the boundary copy of a managed factory into native staging: a managed factory works, its copies counted and flagged.
     * `KeepNothing.kt` tells the process's pool from an owner's, so as never to wait for it to be empty; it takes no memory from it.
     */
    static final Set<String> MEMORY_ALLOWED = Set.of("KeepNothing.kt", "ReadBufferSource.kt", "Staging.kt", "StagedMemory.kt", "PipeMemory.kt", "QuicSeam.kt", "LoopBuffers.kt", "NativeSendWindow.kt", "Http3SendRig.kt");

    /** U: no production source names transport memory directly, except as a configuration default or in [MEMORY_ALLOWED]. */
    static List<Finding> ruleMemory(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inTimeScope(path)) return out;
        if (MEMORY_ALLOWED.contains(path.substring(path.lastIndexOf('/') + 1))) return out;
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (code[i].stripLeading().startsWith("import ")) continue;
            String left = MEMORY_DEFAULT.matcher(code[i]).replaceAll(" ");
            if (DIRECT_MEMORY.matcher(left).find()) out.add(new Finding(path, i + 1, "U", raw[i]));
        }
        return out;
    }

    static int selfTestMemory() {
        int failures = 0;
        Map<String, String> planted = Map.ofEntries(
            Map.entry("val m = BufferPool.io.allocate(8.bytes)", "tcp/src/commonJvmMain/kotlin/A.kt"),
            Map.entry("val b = FfmAutoBuffer(seg, bb)", "quic-quiche/src/jvm21Main/kotlin/B.kt"),
            Map.entry("val b = PlatformBuffer.allocate(8)", "udp/src/commonMain/kotlin/C.kt"),
            Map.entry("private val pool = BufferPool(factory = Default)", "io/src/commonMain/kotlin/D.kt"),
            Map.entry("if (x === BufferPool.io) 1 else 2", "tcp/src/linuxMain/kotlin/E.kt"));
        for (var entry : planted.entrySet()) {
            if (ruleMemory(entry.getValue(), entry.getKey() + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted U case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = Map.ofEntries(
            Map.entry("bufferFactory = BufferPool.io,", "src/commonMain/kotlin/transport/F.kt"),
            Map.entry("memory: BufferFactory = BufferPool.io,", "io/src/commonMain/kotlin/G.kt"),
            Map.entry("internal actual val defaultDatagramBufferFactory: BufferFactory = BufferPool.io", "udp/src/linuxMain/kotlin/H.kt"),
            Map.entry("// BufferPool.io is the default\n/** FfmAutoBuffer */", "tcp/src/commonMain/kotlin/I.kt"),
            Map.entry("val m = BufferPool.io.allocate(8.bytes)", "tcp/src/jvmTest/kotlin/J.kt"),
            Map.entry("BufferPool(factory = config.bufferFactory)", "src/commonMain/kotlin/com/ditchoom/tcp/ReadBufferSource.kt"));
        for (var entry : clean.entrySet()) {
            List<Finding> found = ruleMemory(entry.getValue(), entry.getKey() + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean U case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule U: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /** G's planted and clean cases: a seedable generator in production code or an API dump is caught; tests and secure draws are not. */
    static int selfTestGenerator() {
        int failures = 0;
        String main = "quic-quiche/src/quicheMain/kotlin/com/ditchoom/quic/quiche/core/demux/Stateless.kt";
        Map<String, String> planted = Map.ofEntries(
            Map.entry("import kotlin.random.Random", main),
            Map.entry("class Stateless(private val random: Random)", main),
            Map.entry("fun scid(random: Random = Random.Default) = random.nextLong()", "quic-quiche/src/commonMain/kotlin/AlpnUtils.kt"),
            Map.entry("val ids = Random(42)", "quic-quiche/src/quicheAppleMain/kotlin/A.kt"),
            Map.entry("val r = java.util.Random()", "src/commonJvmMain/kotlin/com/ditchoom/socket/B.kt"),
            Map.entry("val r = ThreadLocalRandom.current().nextLong()", "udp/src/jvmMain/kotlin/C.kt"),
            Map.entry("val r = SecureRandom(seed)", "quic-quiche/src/commonJvmMain/kotlin/D.kt"),
            Map.entry("fun pin(s: SecureRandom) { s.setSeed(1L) }", "quic-quiche/src/androidMain/kotlin/E.kt"),
            Map.entry("SplittableRandom r = new SplittableRandom(1);", "quic-trace-tools/src/main/java/F.java"),
            Map.entry("public final class QuicheDriver { public fun <init> (Lkotlin/random/Random;)V }", "quic-quiche/api/macos/jvm/quic.api"),
            Map.entry("final fun generateScid(BufferFactory, kotlin.random/Random = ...): PlatformBuffer", "quic-quiche/api/linux/quic.klib.api"),
            Map.entry("public abstract interface class com/ditchoom/quic/quiche/QuicheRandomPin {", "quic-quiche/api/linux/android/quic.api"),
            Map.entry("val rng = Random(seed)", "testkit/src/commonMain/kotlin/com/ditchoom/testkit/Other.kt"),
            Map.entry("public class SystemEntropy(seed: Long) { public fun nextLong(): Long = seed }", "sans-io/src/jvmMain/kotlin/com/ditchoom/sansio/SystemEntropy.jvm.kt"),
            Map.entry("public actual class SystemEntropy actual constructor() {", "sans-io/src/linuxMain/kotlin/com/ditchoom/sansio/SystemEntropy.linux.kt"),
            Map.entry("public expect class SystemEntropy", "sans-io/src/commonMain/kotlin/com/ditchoom/sansio/SystemEntropy.kt"),
            Map.entry("public final class com/ditchoom/sansio/SystemEntropy {\n\tpublic fun <init> (J)V\n\tpublic final fun nextInt ()I\n}", "sans-io/api/macos/jvm/sans-io.api"),
            Map.entry("final class SystemEntropy { // com.ditchoom.sansio/SystemEntropy|null[0]\n    constructor <init>() // x\n}", "sans-io/api/macos/sans-io.klib.api"));
        for (var entry : planted.entrySet()) {
            if (ruleGenerator(entry.getValue(), entry.getKey() + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted G case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = Map.of(
            "private val secure: SecureRandom = SecureRandom.getInstance(\"DRBG\")\nval other = SecureRandom()", main,
            "val key = SecKeyCreateRandomKey(attributes, error.ptr)\nval entropy = SystemEntropy.shared", main,
            "/** Not [kotlin.random.Random]: */\n// Random(42)\nval s = \"Random(1)\"", main,
            "val ids = Random(42)", "quic-quiche/src/jvmTest/kotlin/A.kt",
            "private val rng = Random(schedule.seed)", "testkit/src/commonMain/kotlin/com/ditchoom/testkit/fault/ImpairmentEngine.kt",
            "val pin = Random(1)", "quic-quiche-sim/src/main/kotlin/P.kt",
            "val warm = Random(0)", "benchmarks/jvm/src/main/kotlin/Q.kt",
            "public final class SystemEntropy { public final fun nextLong ()J }", "quic-quiche/api/macos/jvm/quic.api",
            "public actual class SystemEntropy private actual constructor() {\n    public actual fun nextInt(): Int = 1\n}", "sans-io/src/appleMain/kotlin/com/ditchoom/sansio/SystemEntropy.apple.kt",
            "public final class com/ditchoom/sansio/SystemEntropy {\n\tpublic final fun nextInt ()I\n}\npublic final class com/ditchoom/sansio/Other {\n\tpublic fun <init> (J)V\n}", "sans-io/api/macos/jvm/sans-io.api");
        for (var entry : clean.entrySet()) {
            List<Finding> found = ruleGenerator(entry.getValue(), entry.getKey() + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean G case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule G: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /** R's planted and clean cases: a raw runner in QUIC test code is caught, the wrappers and production code are not. */
    static int selfTestRecorded() {
        int failures = 0;
        String test = "quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/FooTests.kt";
        Map<String, String> planted = Map.of(
            "@Test fun a() = runBlocking { echo() }", test,
            "@Test\nfun a() = runTest(timeout = 30.seconds) { echo() }", "http3/src/commonTest/kotlin/A.kt",
            "fun helper() = kotlinx.coroutines.runBlocking(Dispatchers.IO) { echo() }", "quic-quiche/src/commonJvmTest/kotlin/B.kt",
            "@Test fun a() { thread { runBlocking { echo() } }.join() }", "quic-quiche/src/jvmTest/kotlin/C.kt",
            "fun runQuicTest(block: suspend () -> Unit) = runTest { block() }", "testsuite/src/commonMain/kotlin/D.kt");
        for (var entry : planted.entrySet()) {
            if (ruleRecorded(entry.getValue(), entry.getKey() + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted R case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = Map.of(
            "import kotlinx.coroutines.runBlocking\n@Test fun a() = recordedBlocking { echo() }", test,
            "@Test fun a() = recordedTest(timeout = 30.seconds) { if (x) return@recordedTest }", test,
            "/** Not `runBlocking`: */\n// runTest { }\nval s = \"runBlocking { }\"", test,
            "fun main() = runBlocking { serve() }", "testsuite/src/jvmMain/kotlin/Sidecar.kt",
            "fun f() = runBlocking { }", "quic-quiche/src/quicheMain/kotlin/G.kt",
            "fun f() = scope.runTest { }", test,
            "@Test fun a() = runBlocking { }", "udp/src/jvmTest/kotlin/H.kt");
        for (var entry : clean.entrySet()) {
            List<Finding> found = ruleRecorded(entry.getValue(), entry.getKey() + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean R case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule R: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------------
    // X: a gating test's outcome does not depend on machine speed.
    // ------------------------------------------------------------------------------------------------------------------

    /** A reading of real time: a mark's elapsed time, a measured block, the system's counters. */
    static final Pattern REAL_TIME_READ = Pattern.compile(
        "\\belapsedNow\\s*\\(|\\bmeasureTime(?:dValue)?\\b|\\bnanoTime\\s*\\(|\\bcurrentTimeMillis\\s*\\(|\\bgetTimeMillis\\s*\\("
            + "|\\bperformance\\s*\\.\\s*now\\s*\\(");

    /** A direct read of a thread's allocation counter: a test reads it through `AllocationWindows` (test-shared/allocation-gate), which holds the smallest of 8 windows. */
    static final Pattern DIRECT_ALLOCATION_READ = Pattern.compile(
        "\\bgetThreadAllocatedBytes\\s*\\(|\\bthreadAllocatedBytes\\s*\\(|\\b(?:current|total)ThreadAllocatedBytes\\b|\\bgetCurrentThreadAllocatedBytes\\b");

    /**
     * A TOTAL of the bytes a thread allocated (one window, no round): a test asserts a total only where that is what it means (a first-use
     * cost, bytes a thing keeps), or prints one. A gate on a cost per operation takes the smallest of several rounds (`smallestOf`,
     * `roundsOn`, `phasesOn`, ...). Each file below may read a total, and why; any other file that does is a finding.
     */
    static final Pattern ALLOCATION_TOTAL = Pattern.compile("\\btotalOfOneRun(?:On)?\\b|\\btotalMarkOn\\b|\\bTotalMark\\b");

    /** Files that read the thread's own counter, and why (they test the instrument itself, not a cost per operation). */
    static final Map<String, String> ALLOCATION_READERS = Map.of(
        "SettledRoundsTests", "proves that settledRounds drops a round that ran while code compiled: it reads one cold round on purpose");

    static final Map<String, String> ALLOCATION_TOTALS = Map.of(
        "CallerCopyAllocationTests", "the bytes one hold's caller allocated from release to leaving: a hold cannot be repeated inside itself, and the test takes the smallest of its holds",
        "DatagramReceiveShapeCounts", "prints what each receive shape costs and asserts no byte count; its flood runs for a time, not a count",
        "StreamTransportAllocationTests", "a run's total over 20,000 echoes or 4,096 chunks, measured from inside the machine; every one of three runs is held to the limit, not the leanest",
        "HandlerShapeAllocationTests", "prints a table of what each handler shape costs and asserts no byte count",
        "LoopAllocationTests", "the first pacing hold of a connection happens once: the window is the first-use cost the test is about",
        "PublicPathAllocationTests", "a recorded run of echoes printed beside its allocation breakdown; no gate reads it",
        "ServerTlsPerfTest", "an opt-in lane that prints whole-process numbers for docs/perf-log.md and gates nothing");

    /** Measurement, benchmark and device-probe classes by name: they publish numbers or walk a device, and gate nothing. */
    static final Pattern MEASURING_CLASS = Pattern.compile(".*(?:Bench|Measure|Comparison|Probe).*");

    /** A reading placed between two readings of the same clock taken around it (`read in before..after`): a bracket holds on any machine, it is no duration. */
    static final Pattern BRACKET = Pattern.compile("\\bin\\s+[A-Za-z_]\\w*\\s*\\.\\.\\s*[A-Za-z_]\\w*\\b");

    /** A test that defines or builds a clock it drives: its time readings are its own. */
    static final Pattern CONTROLLED_CLOCK = Pattern.compile("\\bVirtualClock\\w*|\\bvirtualClocks\\b|\\bTestTimeSource\\b|:\\s*Clock\\s*\\{|\\bTestCoroutineScheduler\\b");

    /** An assertion call (a hang guard, `withTimeout`, is not one). */
    static final Pattern ASSERT_CALL = Pattern.compile("\\b(?:assert\\w*|check|require|expect\\w*)\\s*\\(");

    /** A real sleep; `delay` counts only in a file that runs on real time (see [REAL_RUNNER]). */
    static final Pattern REAL_SLEEP = Pattern.compile("\\bThread\\s*\\.\\s*sleep\\s*\\(|\\bTimeUnit\\s*\\.\\s*\\w+\\s*\\.\\s*sleep\\s*\\(|\\bdelay\\s*\\(");

    /** A line that is one sleep and nothing else (a trailing comment is already stripped). */
    static final Pattern BARE_SLEEP = Pattern.compile(
        "\\s*(?:kotlinx\\.coroutines\\.)?(?:Thread\\s*\\.\\s*sleep|TimeUnit\\s*\\.\\s*\\w+\\s*\\.\\s*sleep|delay)\\s*\\([^{}]*\\)\\s*");

    /** An exact assertion on what a sleep let happen (not "nothing happened", which a slow machine only makes truer). */
    static final Pattern EXACT_ASSERT = Pattern.compile("\\bassert(?:Equals|True|False|ContentEquals)\\s*\\(");

    /** A file whose `delay` is real time: it never runs under `runTest`'s virtual clock alone. */
    static final Pattern REAL_RUNNER = Pattern.compile(
        "\\brunBlocking\\b|\\brunTestNoTimeSkipping\\b|\\brecordedBlocking\\b|\\bDispatchers\\s*\\.\\s*(?:Default|IO)\\b|\\bThread\\s*\\(|\\bthread\\s*\\(");

    /** Test sources: every `*Test*` source set of a module, and the shared test suites in testsuite's main set. */
    static boolean inSpeedScope(String path) {
        String[] parts = path.split("/");
        if (!path.endsWith(".kt") || UNPUBLISHED.contains(parts[0]) || parts[0].startsWith(".")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        if (parts.length < src + 3 || !parts[src].equals("src")) return false;
        String set = parts[src + 1];
        return kindOfSet(set) == Kind.TEST || (parts[0].equals("testsuite") && set.equals("commonMain"));
    }

    /**
     * The classes the build already runs outside the gating lanes (`timingSensitive` in build.gradle.kts: names and globs, read from
     * there so there is one list), as regexes over a source's package and file name.
     */
    static List<Pattern> timingExempt(Path root) throws IOException {
        List<Pattern> out = new ArrayList<>();
        Path build = root.resolve("build.gradle.kts");
        if (!Files.isRegularFile(build)) return out;
        Matcher block = Pattern.compile("val timingSensitive\\s*=\\s*listOf\\((.*?)\\n\\s*\\)", Pattern.DOTALL).matcher(Files.readString(build));
        if (!block.find()) {
            System.err.println("CoreDefaultsCheck: rule X cannot find `val timingSensitive` in build.gradle.kts; refusing to guess the exemptions");
            System.exit(1);
        }
        Matcher names = Pattern.compile("\"([^\"]+)\"").matcher(block.group(1).replaceAll("(?m)^\\s*//.*$", ""));
        while (names.find()) out.add(Pattern.compile(names.group(1).replace(".", "\\.").replace("*", ".*")));
        return out;
    }

    /** [path]'s package and file name as `a.b.File`, for the build's class patterns. */
    static String classNameOf(String path) {
        String noExt = path.substring(0, path.length() - 3);
        int kotlin = noExt.lastIndexOf("/kotlin/");
        String rest = kotlin >= 0 ? noExt.substring(kotlin + "/kotlin/".length()) : noExt.substring(noExt.lastIndexOf('/') + 1);
        return rest.replace('/', '.');
    }

    /** The identifiers a real-time reading is assigned to, and what is computed from them. */
    static Set<String> timeNames(String[] code) {
        Set<String> names = new HashSet<>();
        Pattern assign = Pattern.compile("\\b(?:val|var)\\s+(\\w+)\\s*(?::[^=]+)?=(.*)");
        boolean grew = true;
        while (grew) {
            grew = false;
            for (String line : code) {
                Matcher m = assign.matcher(line);
                if (!m.find()) continue;
                String rhs = m.group(2);
                boolean timed = REAL_TIME_READ.matcher(rhs).find();
                // A duration made of a measured one: its unit conversion or arithmetic, not any call that is handed it.
                for (String known : names) {
                    String q = Pattern.quote(known);
                    if (!timed && Pattern.compile("\\b" + q + "\\s*(?:\\.\\s*(?:inWhole\\w+|toLong|toInt|toDouble)\\b|[-+*/])|[-+*/]\\s*" + q + "\\b").matcher(rhs).find()) timed = true;
                }
                if (timed && names.add(m.group(1))) grew = true;
            }
        }
        return names;
    }

    /** One assertion statement from line [from], as far as its parentheses reach (at most 8 lines). */
    static String statementAt(String[] code, int from, boolean collapse) {
        String text = statementAt(code, from);
        text = text.replaceAll("\\s+", " ").strip();
        return text.length() > 220 ? text.substring(0, 220) : text;
    }

    static String statementAt(String[] code, int from) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        boolean opened = false;
        for (int i = from; i < code.length && i < from + 8; i++) {
            sb.append(code[i]).append(' ');
            for (char c : code[i].toCharArray()) {
                if (c == '(') {
                    depth++;
                    opened = true;
                } else if (c == ')') depth--;
            }
            if (opened && depth <= 0) break;
        }
        return sb.toString();
    }

    /**
     * X: a gating test asserts on no real time it measured, and on nothing a real sleep was waited on to let happen; its outcome is
     * the same on a slow machine. Use a clock the test drives and an order the test forces. A hang guard (`withTimeout`) is allowed:
     * it stops a stuck test and no assertion reads how long anything took. What it cannot see: an exact count that depends on speed
     * without a clock being read (the placement test's old overrun count), a sleep not followed by an assertion within two lines,
     * and a time value that reaches an assertion through a call or a property.
     */
    static List<Finding> ruleSpeed(String path, String source, List<Pattern> exempt) {
        List<Finding> out = new ArrayList<>();
        if (!inSpeedScope(path)) return out;
        String cls = classNameOf(path);
        for (Pattern p : exempt) if (p.matcher(cls).matches()) return out;
        boolean measuring = MEASURING_CLASS.matcher(cls.substring(cls.lastIndexOf('.') + 1)).matches();
        if (measuring) return out;
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        // A gate that reads a thread's allocation counter itself holds one window: a JIT compile request's one-time charge fails it.
        {
            for (int i = 0; i < code.length; i++) {
                if (!code[i].stripLeading().startsWith("import ") && DIRECT_ALLOCATION_READ.matcher(code[i]).find()
                    && !ALLOCATION_READERS.containsKey(cls.substring(cls.lastIndexOf('.') + 1))) {
                    out.add(new Finding(path, i + 1, "X", "allocation read outside AllocationWindows: " + raw[i].strip()));
                    break; // one entry a file: the file moves to the helper as a whole
                }
            }
        }
        if (!ALLOCATION_TOTALS.containsKey(cls.substring(cls.lastIndexOf('.') + 1))) {
            for (int i = 0; i < code.length; i++) {
                if (!code[i].stripLeading().startsWith("import ") && ALLOCATION_TOTAL.matcher(code[i]).find()) {
                    out.add(new Finding(path, i + 1, "X", "allocation total outside the listed files (a gate takes the smallest of several rounds): " + raw[i].strip()));
                    break;
                }
            }
        }
        // A file with a clock of its own that the test drives reads time it controls, not the machine's.
        if (CONTROLLED_CLOCK.matcher(String.join("\n", code)).find()) return out;
        Set<String> timed = timeNames(code);
        boolean realFile = REAL_RUNNER.matcher(String.join("\n", code)).find();
        for (int i = 0; i < code.length; i++) {
            String line = code[i];
            if (line.stripLeading().startsWith("import ")) continue;
            if (ASSERT_CALL.matcher(line).find()) {
                String statement = statementAt(code, i);
                if (BRACKET.matcher(statement).find()) continue;
                boolean reads = REAL_TIME_READ.matcher(statement).find();
                for (String name : timed) if (!reads && Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(statement).find()) reads = true;
                if (reads) out.add(new Finding(path, i + 1, "X", statementAt(raw, i, true)));
                continue;
            }
            Matcher sleep = REAL_SLEEP.matcher(line);
            // A bare sleep statement orders two sides; a sleep inside a loop, a guard or a condition is a poll.
            if (BARE_SLEEP.matcher(line).matches() && sleep.find() && (realFile || !sleep.group().contains("delay"))
) {
                for (int j = i + 1; j < code.length && j <= i + 2; j++) {
                    if (EXACT_ASSERT.matcher(code[j]).find()) {
                        out.add(new Finding(path, i + 1, "X", raw[i].strip() + "  // then " + raw[j].strip()));
                        break;
                    }
                    if (REAL_SLEEP.matcher(code[j]).find()) break;
                }
            }
        }
        return out;
    }

    /** `--write-speed-baseline`: rewrite the baseline from today's hits (to be reviewed; it is meant only to shrink). */
    static boolean writeSpeedBaseline = false;
    static boolean writeCauseBaseline = false;
    static boolean writeDeadlineBaseline = false;

    static final String SPEED_BASELINE = "scripts/test-speed-baseline.txt";

    /** `file|source line` of a finding: the line number moves, the text does not. */
    static String baselineKey(Finding f) {
        return f.file() + "|" + f.text().strip();
    }

    /** Every hit of X in the repository, less the committed baseline; a baseline entry nothing matches is a finding too. */
    static List<Finding> speedFindings(Path root) throws IOException {
        List<Pattern> exempt = timingExempt(root);
        List<Finding> hits = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        int scanned = 0;
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (path.contains("/build/") || !inSpeedScope(path)) continue;
                    scanned++;
                    hits.addAll(ruleSpeed(path, Files.readString(file), exempt));
                }
            }
        }
        if (scanned == 0) {
            System.err.println("CoreDefaultsCheck: rule X found no test source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        Map<String, Integer> allowed = new LinkedHashMap<>();
        Path baseline = root.resolve(SPEED_BASELINE);
        if (writeSpeedBaseline) {
            List<String> lines = new ArrayList<>();
            lines.add("# Hits of rule X (scripts/CoreDefaultsCheck.java) that existed when it was added: a gating test that asserts on real time it");
            lines.add("# measured, or on what a real sleep waited for. New hits fail; an entry nothing matches fails too, so this list only shrinks.");
            lines.add("# Format: file|statement. Fix the test (a clock it drives, an order it forces), then delete its line.");
            hits.stream().map(CoreDefaultsCheck::baselineKey).sorted().forEach(lines::add);
            Files.write(baseline, lines);
            System.out.println("CoreDefaultsCheck: wrote " + hits.size() + " rule X entries to " + SPEED_BASELINE);
            System.exit(0);
        }
        if (Files.isRegularFile(baseline)) {
            for (String entry : Files.readAllLines(baseline)) {
                if (entry.isBlank() || entry.startsWith("#")) continue;
                allowed.merge(entry.strip(), 1, Integer::sum);
            }
        }
        int baselined = 0;
        List<Finding> out = new ArrayList<>();
        for (Finding f : hits) {
            Integer left = allowed.get(baselineKey(f));
            if (left != null && left > 0) {
                allowed.put(baselineKey(f), left - 1);
                baselined++;
            } else {
                out.add(new Finding(f.file(), f.line(), "X", "new: " + f.text().strip() + "  (a test must not depend on machine speed: drive a clock, force the order)"));
            }
        }
        for (var entry : allowed.entrySet()) {
            if (entry.getValue() > 0) {
                out.add(new Finding(SPEED_BASELINE, 0, "X", "stale baseline entry, remove it: " + entry.getKey() + (entry.getValue() > 1 ? " (x" + entry.getValue() + ")" : "")));
            }
        }
        System.out.println("  rule X: " + scanned + " test sources, " + baselined + " baselined hits (the list only shrinks), " + out.size() + " new or stale");
        return out;
    }

    /** X's planted and clean cases. */
    static int selfTestSpeed() {
        int failures = 0;
        String test = "tcp/src/commonTest/kotlin/com/ditchoom/tcp/A.kt";
        List<Pattern> none = List.of();
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("assertTrue(mark.elapsedNow() < 50.milliseconds)", test);
        planted.put("val took = measureTime { work() }\nassertTrue(took < 1.seconds)", test);
        planted.put("val t0 = System.nanoTime()\nwork()\nval ms = (System.nanoTime() - t0) / 1_000_000\nassertTrue(ms < 200)", "src/jvmTest/kotlin/B.kt");
        planted.put("val ran = since.elapsedNow()\nassertEquals(\n    2,\n    ran.inWholeSeconds,\n)", "io/src/androidInstrumentedTest/kotlin/C.kt");
        planted.put("Thread.sleep(100)\nassertEquals(3, count)", "tcp/src/commonJvmTest/kotlin/D.kt");
        planted.put("runBlocking {\n    delay(100)\n    assertEquals(3, count)\n}", test);
        planted.put("val before = threads.getThreadAllocatedBytes(id)", "io/src/jvmTest/kotlin/com/ditchoom/io/FooAllocationTest.kt");
        planted.put("val before = threads.currentThreadAllocatedBytes", "io/src/jvmTest/kotlin/com/ditchoom/io/FooAllocationTest.kt");
        planted.put("val spent = AllocationWindows.totalOfOneRun { work() }", "io/src/jvmTest/kotlin/com/ditchoom/io/FooAllocationTest.kt");
        planted.put("assertTrue(mark.elapsedNow() < 1.seconds)", "testsuite/src/commonMain/kotlin/com/ditchoom/E.kt");
        for (var entry : planted.entrySet()) {
            if (ruleSpeed(entry.getValue(), entry.getKey() + "\n", none).isEmpty()) {
                System.err.println("SELFTEST: a planted X case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = new LinkedHashMap<>();
        // A hang guard stops a stuck test; nothing reads how long anything took.
        clean.put("val smallest = AllocationWindows.smallestOf { work() }", "io/src/jvmTest/kotlin/com/ditchoom/io/FooAllocationTest.kt");
        clean.put("val spent = AllocationWindows.totalOfOneRun { work() }", "tcp/src/jvmTest/kotlin/com/ditchoom/tcp/ServerTlsPerfTest.kt");
        clean.put("val before = threads.getThreadAllocatedBytes(id)", "io/src/jvmTest/kotlin/com/ditchoom/io/FooBenchmark.kt");
        clean.put("class Steps : Clock {\n}\nassertEquals(5.seconds, mark.elapsedNow())", test);
        clean.put("withTimeout(10.seconds) { done.await() }\nassertEquals(3, count)", test);
        clean.put("val began = markNow()\nwork()\nassertEquals(3, count) // the mark is not asserted on", test);
        // Virtual time: runTest's delay is the scheduler's, so the order is the test's.
        clean.put("runTest {\n    delay(100)\n    assertEquals(3, count)\n}", test);
        // A message that names the time is not an assertion on it.
        clean.put("val took = measureTime { work() }\nassertEquals(3, count, \"took $took\")", test);
        clean.put("Thread.sleep(100)\nwork()\nwork()\nassertEquals(3, count)", test);
        clean.put("assertTrue(mark.elapsedNow() < 50.milliseconds) // unpublished", "benchmarks/src/jvmTest/kotlin/Bench.kt");
        // A reading bracketed by two readings of one clock is a fact about origins, not a duration.
        clean.put("val before = System.nanoTime()\nval read = clock.now()\nval after = System.nanoTime()\nassertTrue(read in before..after)", test);
        // A device probe walks a device; it gates nothing.
        clean.put("assertTrue(mark.elapsedNow() < 50.milliseconds)", "quic-quiche/src/androidInstrumentedTest/kotlin/DeviceHandoffProbe.kt");
        clean.put("assertTrue(mark.elapsedNow() < 50.milliseconds) // jmh", "tcp/src/jvmBenchmark/kotlin/Bench.kt");
        clean.put("assertTrue(mark.elapsedNow() < 50.milliseconds) // main", "tcp/src/commonMain/kotlin/NotATest.kt");
        for (var entry : clean.entrySet()) {
            List<Finding> found = ruleSpeed(entry.getValue(), entry.getKey() + "\n", none);
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean X case was flagged: " + found);
                failures++;
            }
        }
        // The build's own list of timing classes is the exemption: one list.
        List<Pattern> exempt = List.of(Pattern.compile(".*Measurement"), Pattern.compile(".*Deadline.*Tests"));
        String slow = "assertTrue(mark.elapsedNow() < 50.milliseconds)\n";
        if (!ruleSpeed("tcp/src/commonTest/kotlin/com/ditchoom/tcp/CodecWriteAbMeasurement.kt", slow, exempt).isEmpty()
            || !ruleSpeed("quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/OpDeadlineTests.kt", slow, exempt).isEmpty()
            || ruleSpeed("quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/OtherTests.kt", slow, exempt).isEmpty()) {
            System.err.println("SELFTEST: rule X does not follow the build's timingSensitive classes");
            failures++;
        }
        if (failures == 0) System.out.println("  rule X: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------------
    // port: a test does not close a bound socket and then use its port number.
    // ------------------------------------------------------------------------------------------------------------------

    /** A port read off a socket in the same statement that closes it: `x.port.also { x.close() }`, `localAddress.port.also { close() }`. */
    static final Pattern PORT_THEN_CLOSE = Pattern.compile("\\bport\\s*\\.\\s*also\\s*\\{[^}]*\\bclose\\s*\\(");

    /** A name that says the port was given up: the number is then free for any other process's outgoing connection to take. */
    static final Pattern GIVEN_UP_PORT = Pattern.compile("\\b(?:val|var)\\s+(?:closedPort|freePort|unusedPort|deadPort|probePort|vacatedPort)\\b");

    /** A helper that returns a port number it gave up: `fun freePort()`, `suspend fun closedLoopbackPort()`, `fun unusedPort()`. */
    static final Pattern GIVEN_UP_PORT_HELPER = Pattern.compile(
        "\\bfun\\s+(?:[\\w.]+\\.)?\\w*(?:closed|free|unused|dead|probe|vacated|available|spare)(?:Loopback|Udp|Tcp|Local|Ephemeral|Dgram|Quic)*Ports?\\s*\\(", Pattern.CASE_INSENSITIVE);

    /**
     * scripts/port-allowlist.txt: `file|count|reason`, one line per test source that may keep a finding of rule port. A file holds at most
     * `count` of them, and fewer fails too, so the list only shrinks. Every line needs a written reason.
     */
    static Map<String, Integer> portAllowList(Path root) throws IOException {
        Map<String, Integer> allowed = new LinkedHashMap<>();
        Path list = root.resolve("scripts/port-allowlist.txt");
        if (!Files.exists(list)) return allowed;
        for (String line : Files.readAllLines(list)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\\|", 3);
            if (parts.length < 3 || parts[2].isBlank()) {
                System.err.println("CoreDefaultsCheck: scripts/port-allowlist.txt line without a reason: " + line);
                System.exit(1);
            }
            allowed.put(parts[0].strip(), Integer.parseInt(parts[1].strip()));
        }
        return allowed;
    }

    /** The findings of [all] that no allow-list line covers, and a finding for each line that allows more than the file has. */
    static List<Finding> portUnlisted(List<Finding> all, Map<String, Integer> allowed) {
        Map<String, Integer> seen = new LinkedHashMap<>();
        List<Finding> out = new ArrayList<>();
        for (Finding f : all) {
            int n = seen.merge(f.file(), 1, Integer::sum);
            if (n > allowed.getOrDefault(f.file(), 0)) out.add(f);
        }
        for (Map.Entry<String, Integer> e : allowed.entrySet()) {
            if (seen.getOrDefault(e.getKey(), 0) < e.getValue()) {
                out.add(new Finding(e.getKey(), 1, "port", "scripts/port-allowlist.txt allows " + e.getValue() + " here and the file has "
                    + seen.getOrDefault(e.getKey(), 0) + ": lower the count or remove the line (the list only shrinks)"));
            }
        }
        return out;
    }

    /**
     * port: no test source gives up a bound socket's port and then dials or binds its number. Any other process's outgoing connection
     * can take a port the moment it is free, so the test races the machine. Hold the first socket open for the whole test (a second
     * bind of a held port), or name a port nothing can hold (the helpers in each module's test sources). What it cannot see: a close
     * and a use of the number far apart through a helper, which neither of these spellings names.
     */
    static List<Finding> rulePort(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inSpeedScope(path)) return out;
        String[] raw = source.split("\n", -1);
        String[] code = strip(source).split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (code[i].stripLeading().startsWith("import ")) continue;
            String window = code[i] + (i + 1 < code.length ? " " + code[i + 1] : "");
            if (PORT_THEN_CLOSE.matcher(window).find() || GIVEN_UP_PORT.matcher(code[i]).find()
                || GIVEN_UP_PORT_HELPER.matcher(code[i]).find()) {
                out.add(new Finding(path, i + 1, "port", raw[i].strip() + "  (a closed socket's port is free for anyone: hold the socket, or use a port nothing can hold)"));
            }
        }
        return out;
    }

    static List<Finding> portFindings(Path root) throws IOException {
        List<Finding> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        int scanned = 0;
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (path.contains("/build/") || !inSpeedScope(path)) continue;
                    scanned++;
                    out.addAll(rulePort(path, Files.readString(file)));
                }
            }
        }
        if (scanned == 0) {
            System.err.println("CoreDefaultsCheck: rule port found no test source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        List<Finding> unlisted = portUnlisted(out, portAllowList(root));
        System.out.println("  rule port: " + scanned + " test sources, " + out.size() + " findings, " + (out.size() - unlisted.size())
            + " allow-listed with a reason (scripts/port-allowlist.txt, the list only shrinks), " + unlisted.size() + " new or stale");
        return unlisted;
    }

    static int selfTestPort() {
        int failures = 0;
        String test = "tcp/src/commonTest/kotlin/com/ditchoom/tcp/A.kt";
        List<String> planted = List.of(
            "val p = server.let { it.port.also { _ -> it.close() } }",
            "val closedPort = UdpSocket.bind(\"127.0.0.1\", 0).let { probe -> probe.localAddress.port.also { probe.close() } }",
            "val freePort = 5",
            "    private suspend fun freePort(): Int {",
            "private fun closedLoopbackPort(): Int =",
            "private fun DatagramChannel.unusedPort(): Int = 0");
        for (String line : planted) {
            if (rulePort(test, line + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted port case was not caught: " + line);
                failures++;
            }
        }
        List<String> clean = List.of(
            "val p = server.port",
            "assertEquals(first.port, bound.port)",
            "server.close() // port is not read",
            "private fun portNobodyHolds(): Int =",
            "fun refusingPort(): Refusing =",
            "inline fun <R : Any> onAPortNoSystemHandsOut(bind: (port: Int) -> R?): R {");
        for (String line : clean) {
            if (!rulePort(test, line + "\n").isEmpty()) {
                System.err.println("SELFTEST: a clean port case was flagged: " + line);
                failures++;
            }
        }
        if (!rulePort("tcp/src/commonMain/kotlin/A.kt", planted.get(0) + "\n").isEmpty()) {
            System.err.println("SELFTEST: rule port flagged a production source");
            failures++;
        }
        Finding one = new Finding("tcp/src/commonTest/kotlin/A.kt", 3, "port", "x");
        if (!portUnlisted(List.of(one), Map.of()).equals(List.of(one))
            || !portUnlisted(List.of(one), Map.of("tcp/src/commonTest/kotlin/A.kt", 1)).isEmpty()
            || portUnlisted(List.of(one), Map.of("tcp/src/commonTest/kotlin/A.kt", 2)).size() != 1
            || portUnlisted(List.of(), Map.of("tcp/src/commonTest/kotlin/B.kt", 1)).size() != 1) {
            System.err.println("SELFTEST: the port allow-list does not let one listed finding pass and stale or extra ones fail");
            failures++;
        }
        if (failures == 0) System.out.println("  rule port: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------------
    // idle: a test on a FakeNetwork does not wait with advanceUntilIdle().
    // ------------------------------------------------------------------------------------------------------------------

    static final Pattern NAMES_FAKE_NETWORK = Pattern.compile("\\bFakeNetwork\\b");
    static final Pattern WAITS_UNTIL_IDLE = Pattern.compile("\\badvanceUntilIdle\\s*\\(");

    /**
     * idle: a FakeNetwork's work runs in the test's backgroundScope, and advanceUntilIdle() returns while background work is still due. Such
     * a test passes only while some unrelated foreground timer is pending, and breaks when that goes. What it cannot see: a network that a
     * helper of another file made.
     */
    static List<Finding> ruleIdle(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inSpeedScope(path)) return out;
        String stripped = strip(source);
        if (!NAMES_FAKE_NETWORK.matcher(stripped).find()) return out;
        String[] raw = source.split("\n", -1);
        String[] code = stripped.split("\n", -1);
        for (int i = 0; i < code.length; i++) {
            if (WAITS_UNTIL_IDLE.matcher(code[i]).find()) {
                out.add(new Finding(path, i + 1, "idle", raw[i].strip() + "  (it does not wait for a FakeNetwork: await the event itself, or runCurrent() for what is due now, advanceTimeBy() for a delay)"));
            }
        }
        return out;
    }

    static List<Finding> idleFindings(Path root) throws IOException {
        List<Finding> out = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        int onFakeNetwork = 0;
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (path.contains("/build/") || !inSpeedScope(path)) continue;
                    String source = Files.readString(file);
                    if (NAMES_FAKE_NETWORK.matcher(source).find()) onFakeNetwork++;
                    out.addAll(ruleIdle(path, source));
                }
            }
        }
        if (onFakeNetwork == 0) {
            System.err.println("CoreDefaultsCheck: rule idle found no test on a FakeNetwork under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        System.out.println("  rule idle: " + onFakeNetwork + " test sources that name FakeNetwork, " + out.size() + " findings (no baseline: it is zero)");
        return out;
    }

    static int selfTestIdle() {
        int failures = 0;
        String test = "tcp/src/commonTest/kotlin/com/ditchoom/tcp/A.kt";
        List<String> planted = List.of(
            "val net = FakeNetwork(this)\nadvanceUntilIdle()",
            "val net = FakeNetwork(this)\ntestScheduler.advanceUntilIdle()");
        for (String text : planted) {
            if (ruleIdle(test, text + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted idle case was not caught: " + text);
                failures++;
            }
        }
        List<String> clean = List.of(
            "val net = FakeNetwork(this)\nrunCurrent()",
            "val link = MemoryLink()\nadvanceUntilIdle()",
            "val net = FakeNetwork(this)\n// advanceUntilIdle() does not wait for it\nbegan.await()",
            "// as on a FakeNetwork\nadvanceUntilIdle()");
        for (String text : clean) {
            if (!ruleIdle(test, text + "\n").isEmpty()) {
                System.err.println("SELFTEST: a clean idle case was flagged: " + text);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule idle: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------------
    // J: no unpaired surrogate is written into a string constant of a source that compiles to Kotlin/JS or wasmJs.
    // ------------------------------------------------------------------------------------------------------------------

    static final String SURROGATE_SAFE = "build it at run time: charArrayOf('a', Char(0xD800), 'b').concatToString() or Char(0xD800).toString()";

    /** `0xD800.toChar()`: the compiler folds it into a neighbouring string constant. */
    static final Pattern SURROGATE_TO_CHAR = Pattern.compile("0[xX][dD][89a-fA-F][0-9a-fA-F]{2}\\s*\\.\\s*toChar\\s*\\(\\s*\\)");

    /** A constant that holds a surrogate char: `"a" + CONST` is folded like a literal. */
    static final Pattern SURROGATE_CONST = Pattern.compile(
        "\\bconst\\s+val\\s+\\w+\\s*(?::\\s*Char\\s*)?=\\s*(?:Char\\s*\\(\\s*0[xX][dD][89a-fA-F][0-9a-fA-F]{2}\\s*\\)|'\\\\u[dD][89a-fA-F][0-9a-fA-F]{2}')");

    /** The source sets that feed a Kotlin/JS or wasmJs compilation: the common ones and the JS-side ones. */
    static boolean inSurrogateScope(String path) {
        if (!path.endsWith(".kt") || path.contains("/build/") || path.startsWith(".")) return false;
        String[] parts = path.split("/");
        for (int i = 0; i + 1 < parts.length; i++) {
            if (!parts[i].equals("src")) continue;
            String set = parts[i + 1];
            return set.equals("commonMain") || set.equals("commonTest") || set.startsWith("js") || set.startsWith("wasmJs")
                || set.startsWith("web") || set.startsWith("nonJvm");
        }
        return false;
    }

    static boolean isHex4(String s, int at) {
        if (at + 4 > s.length()) return false;
        for (int i = at; i < at + 4; i++) if (Character.digit(s.charAt(i), 16) < 0) return false;
        return true;
    }

    /** The code of the `\\uXXXX` escape at [at], or -1. */
    static int unicodeEscapeAt(String s, int at) {
        if (at + 6 > s.length() || s.charAt(at) != '\\' || s.charAt(at + 1) != 'u' || !isHex4(s, at + 2)) return -1;
        return Integer.parseInt(s.substring(at + 2, at + 6), 16);
    }

    static boolean highSurrogate(int c) {
        return c >= 0xD800 && c <= 0xDBFF;
    }

    static boolean lowSurrogate(int c) {
        return c >= 0xDC00 && c <= 0xDFFF;
    }

    /** One finding: a line and what is wrong with it. */
    static List<Finding> ruleSurrogate(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inSurrogateScope(path)) return out;
        String s = source;
        int line = 1;
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n') {
                line++;
                i++;
            } else if (s.startsWith("//", i)) {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (s.startsWith("/*", i)) {
                int depth = 0;
                while (i < n) {
                    if (s.startsWith("/*", i)) {
                        depth++;
                        i += 2;
                    } else if (s.startsWith("*/", i)) {
                        depth--;
                        i += 2;
                        if (depth == 0) break;
                    } else {
                        if (s.charAt(i) == '\n') line++;
                        i++;
                    }
                }
            } else if (s.startsWith("\"\"\"", i)) {
                i += 3;
                while (i < n && !s.startsWith("\"\"\"", i)) {
                    if (s.charAt(i) == '\n') line++;
                    i++;
                }
                i += 3;
                while (i < n && s.charAt(i) == '"') i++; // a raw string may end in extra quotes
            } else if (c == '"') {
                i++;
                while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\') {
                        int code = unicodeEscapeAt(s, i);
                        if (code >= 0xD800 && code <= 0xDFFF) {
                            boolean paired = highSurrogate(code) && lowSurrogate(unicodeEscapeAt(s, i + 6));
                            if (paired) {
                                i += 12;
                                continue;
                            }
                            out.add(new Finding(path, line, "J", "unpaired surrogate escape " + s.substring(i, i + 6)
                                + " in a string: Kotlin/JS can write it out as \"?\" and the test then tests \"?\"; " + SURROGATE_SAFE));
                        }
                        i += code >= 0 ? 6 : 2;
                    } else {
                        if (s.charAt(i) == '0' && (i == 0 || !Character.isJavaIdentifierPart(s.charAt(i - 1)))) {
                            Matcher m = SURROGATE_TO_CHAR.matcher(s).region(i, n);
                            if (m.lookingAt()) {
                                out.add(new Finding(path, line, "J", m.group().replaceAll("\\s+", "") + " in a string template is folded into the string; " + SURROGATE_SAFE));
                            }
                        }
                        i++;
                    }
                }
                if (i < n && s.charAt(i) == '"') i++;
            } else if (c == '\'') {
                int end = i + 1;
                while (end < n && s.charAt(end) != '\'' && s.charAt(end) != '\n') end += s.charAt(end) == '\\' ? 2 : 1;
                int code = unicodeEscapeAt(s, i + 1);
                if (code >= 0xD800 && code <= 0xDFFF && end < n && end == i + 7) {
                    int before = i - 1;
                    while (before >= 0 && (s.charAt(before) == ' ' || s.charAt(before) == '\t')) before--;
                    int after = end + 1;
                    while (after < n && (s.charAt(after) == ' ' || s.charAt(after) == '\t')) after++;
                    boolean joined = (before >= 0 && s.charAt(before) == '+') || (after < n && s.charAt(after) == '+')
                        || s.startsWith(".toString", after);
                    if (joined) {
                        out.add(new Finding(path, line, "J", "surrogate char literal " + s.substring(i, end + 1)
                            + " joined into a string: the compiler folds it into one constant; " + SURROGATE_SAFE));
                    }
                }
                i = Math.min(end + 1, n);
            } else {
                if (c == '0' && (i == 0 || !Character.isJavaIdentifierPart(s.charAt(i - 1)))) {
                    Matcher m = SURROGATE_TO_CHAR.matcher(s).region(i, n);
                    if (m.lookingAt()) {
                        out.add(new Finding(path, line, "J", m.group().replaceAll("\\s+", "") + " is folded into the string it is joined to; " + SURROGATE_SAFE));
                    }
                } else if (c == 'c' && s.startsWith("const", i) && (i == 0 || !Character.isJavaIdentifierPart(s.charAt(i - 1)))) {
                    Matcher m = SURROGATE_CONST.matcher(s).region(i, n);
                    if (m.lookingAt()) {
                        out.add(new Finding(path, line, "J", "a constant surrogate char is folded into the strings it is joined to; " + SURROGATE_SAFE));
                    }
                }
                i++;
            }
        }
        return out;
    }

    static Map<String, String> surrogatePlanted() {
        String t = "tcp/src/commonTest/kotlin/com/ditchoom/tcp/A.kt";
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("val s = \"a\\uD800b\"", t);
        planted.put("val s = \"\\uDC00\"", t);
        planted.put("val r = Regex(\"[\\uD800-\\uDFFF]\")", "src/commonMain/kotlin/A.kt");
        planted.put("val s = \"\\uD83D\\u0041\"", "http3/src/jsTest/kotlin/A.kt");
        planted.put("val s = \"a\" + 0xD800.toChar() + \"b\"", t);
        planted.put("val s = \"${0xdc00.toChar()}x\"", "x/src/wasmJsTest/kotlin/A.kt");
        planted.put("val s = \"a\" + '\\uD800'", t);
        planted.put("val s = '\\uDC00'.toString()", t);
        planted.put("const val HIGH = Char(0xD800)", t);
        planted.put("const val HIGH: Char = '\\uD83D'", t);
        planted.put("val s = \"\"\"\nclean\n\"\"\"\nval t = \"x\\uD800\"", t);
        return planted;
    }

    static Map<String, String> surrogateClean() {
        String t = "tcp/src/commonTest/kotlin/com/ditchoom/tcp/A.kt";
        Map<String, String> clean = new LinkedHashMap<>();
        clean.put("val s = \"\\uD83D\\uDE00\"", t);
        clean.put("val s = \"😀 \\u00e9 \\uFFFD\"", t);
        clean.put("val s = charArrayOf('a', Char(0xD800), 'b').concatToString()", t);
        clean.put("val s = Char(0xD800).toString()", t);
        clean.put("val s = \"a\" + Char(0xD800) + \"b\"", t); // Char(Int) is a call, not folded (checked on the generated JS)
        clean.put("val bad = text.any { it == '\\uD800' || it in '\\uDC00'..'\\uDFFF' }", t);
        clean.put("val s = listOf('\\uD800', '\\uDC00')", t);
        clean.put("val high = 0xD800\nval ok = c in 0xD800..0xDBFF", t);
        clean.put("val c = (0xD800 + (cp shr 10)).toChar()", t);
        clean.put("// \"a\\uD800b\" and 0xD800.toChar()\n/* \"\\uDC00\" */", t);
        clean.put("val s = \"\"\"\\uD800\"\"\"", t); // a raw string has no escapes
        clean.put("val s = \"\\\\uD800\"", t);
        clean.put("val s = \"\\uD800\"", "tcp/src/jvmTest/kotlin/A.kt"); // not compiled to JS
        clean.put("val s = \"\\uD800\" // quiche core tests are not compiled to JS", "quic-quiche/src/coreTest/kotlin/A.kt");
        return clean;
    }

    /** J's planted and clean cases. */
    static int selfTestSurrogate() {
        int failures = 0;
        Map<String, String> planted = surrogatePlanted();
        for (var entry : planted.entrySet()) {
            if (ruleSurrogate(entry.getValue(), entry.getKey() + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted J case was not caught: " + entry.getValue() + "\n" + entry.getKey());
                failures++;
            }
        }
        Map<String, String> clean = surrogateClean();
        for (var entry : clean.entrySet()) {
            List<Finding> found = ruleSurrogate(entry.getValue(), entry.getKey() + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean J case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule J: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    /** J over every source set that feeds a JS or wasmJs compilation, in the root module and every module under [root]. */
    static List<Finding> surrogateFindings(Path root) throws IOException {
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                if (!module.getFileName().toString().startsWith(".")) tops.add(module.resolve("src"));
            }
        }
        List<Finding> hits = new ArrayList<>();
        int scanned = 0;
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (!inSurrogateScope(path)) continue;
                    scanned++;
                    hits.addAll(ruleSurrogate(path, Files.readString(file)));
                }
            }
        }
        if (scanned == 0) {
            System.err.println("rule J found no JS-side source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        System.out.println("  rule J: " + scanned + " sources that compile to Kotlin/JS or wasmJs, " + hits.size() + " violations");
        return hits;
    }

    // ─── Rule JDK17: no JDK 18+ API in a source the 17 base compiles ─────────────────────────────────────────────────
    //
    // Production JVM compilations pass -Xjdk-release, so the compiler already refuses such a call there. Test compilations do not:
    // they see the JDK 25 API, a call to a newer method compiles, and fails with NoSuchMethodError on a 17 launcher (consumers run
    // on 17+). So this rule reads every JVM-side source, main and test, except the jvm21 tier, which runs on 21+ only.
    // Sequenced-collection methods exist on both Kotlin's own types and the JDK 21 List, and the compiler binds a member over an
    // extension, so they are flagged only on a receiver this file declares as a List.

    /** Calls that exist only in JDK 18+, with the release that added them. A receiver type is not needed for any of these. */
    static final List<String[]> JDK17_CALLS = List.of(
        new String[] {"\\.threadId\\s*\\(\\s*\\)", "Thread.threadId() is JDK 19; use Thread.getId() (@Suppress(\"DEPRECATION\"))"},
        new String[] {"\\bThread\\s*\\.\\s*(ofVirtual|ofPlatform|startVirtualThread)\\b", "Thread.ofVirtual/ofPlatform/startVirtualThread are JDK 19+; use a Thread or an executor"},
        new String[] {"\\.isVirtual\\s*\\(\\s*\\)", "Thread.isVirtual() is JDK 19"},
        new String[] {"\\bExecutors\\s*\\.\\s*(newVirtualThreadPerTaskExecutor|newThreadPerTaskExecutor)\\b", "Executors.newVirtualThreadPerTaskExecutor/newThreadPerTaskExecutor are JDK 19+"},
        new String[] {"\\b(Strict)?Math\\s*\\.\\s*clamp\\s*\\(", "Math.clamp is JDK 21; use coerceIn or min/max"},
        new String[] {"\\bMath\\s*\\.\\s*(unsignedMultiplyHigh|ceilDiv|ceilMod|ceilDivExact|ceilModExact)\\b", "this Math method is JDK 18+ (ceilDiv/ceilMod/unsignedMultiplyHigh); write the arithmetic out"},
        new String[] {"\\bStringBuilder\\s*\\([^)]*\\)\\s*\\.repeat\\s*\\(|\\b(sb|builder|stringBuilder|out)\\s*\\.repeat\\s*\\(", "StringBuilder.repeat is JDK 21; use append(x.repeat(n))"},
        new String[] {"\\.splitWithDelimiters\\s*\\(", "String.splitWithDelimiters is JDK 21"},
        new String[] {"\\bCharacter\\s*\\.\\s*(isEmoji\\w*|isExtendedPictographic)\\b", "Character.isEmoji* is JDK 21"},
        new String[] {"\\.indexOf\\s*\\(\\s*[^,()]+,\\s*[^,()]+,\\s*[^,()]+\\)(?=\\s*(\\)|[<>=!]|\\n))", "String/StringBuilder.indexOf(x, from, to) is JDK 21"},
        new String[] {"\\bObjects\\s*\\.\\s*toIdentityString\\b", "Objects.toIdentityString is JDK 19"},
        new String[] {"\\bThread\\s*\\.\\s*sleep\\s*\\(\\s*java\\.time\\.Duration|\\.join\\s*\\(\\s*java\\.time\\.Duration", "Thread.sleep(Duration)/join(Duration) are JDK 19+"},
        new String[] {"\\.getFirst\\s*\\(\\s*\\)|\\.getLast\\s*\\(\\s*\\)", "getFirst()/getLast() on a List is JDK 21 (SequencedCollection); use first()/last()"});

    static final List<java.util.regex.Pattern> JDK17_CALL_PATTERNS = JDK17_CALLS.stream()
        .map(c -> java.util.regex.Pattern.compile(c[0])).toList();
    static final List<String> JDK17_CALL_WHY = JDK17_CALLS.stream().map(c -> c[1]).toList();

    /** `recv.removeFirst()` and the other JDK 21 SequencedCollection members; group 1 is the receiver's last name. */
    static final java.util.regex.Pattern JDK17_SEQUENCED = java.util.regex.Pattern.compile(
        "\\b([A-Za-z_]\\w*)\\s*\\??\\.\\s*(removeFirst|removeLast|addFirst|addLast|reversed)\\s*\\(");

    /** Whether every declaration of [name] in the file is a List (a name also declared as a Deque or Kotlin ArrayDeque elsewhere in the file is left alone). */
    static boolean declaredAsList(String stripped, String name) {
        String n = java.util.regex.Pattern.quote(name);
        int declared = 0;
        Matcher any = java.util.regex.Pattern.compile("\\b(val|var)\\s+" + n + "\\b|[(,]\\s*" + n + "\\s*:").matcher(stripped);
        while (any.find()) declared++;
        int lists = 0;
        Matcher list = java.util.regex.Pattern.compile("\\b(val|var)\\s+" + n + "\\b\\s*(:\\s*(Mutable)?List\\s*<|=\\s*(mutableListOf|arrayListOf|ArrayList|listOf|buildList|mutableList)\\b)|[(,]\\s*(val\\s+|var\\s+)?" + n + "\\s*:\\s*(Mutable)?List\\s*<").matcher(stripped);
        while (list.find()) lists++;
        return declared > 0 && lists == declared;
    }

    static boolean inJdk17Scope(String path) {
        if (!(path.endsWith(".kt") || path.endsWith(".java")) || path.contains("/build/") || path.startsWith(".")) return false;
        String[] parts = path.split("/");
        for (int i = 0; i + 1 < parts.length; i++) {
            if (!parts[i].equals("src")) continue;
            String set = parts[i + 1];
            if (set.startsWith("jvm21") || set.startsWith("java21")) return false;
            for (String off : new String[] {"js", "wasm", "web", "nonJvm", "native", "apple", "linux", "macos", "ios", "tvos", "watchos", "mingw", "posix", "nonAndroid"}) {
                if (set.startsWith(off)) return false;
            }
            return true;
        }
        return false;
    }

    static List<Finding> ruleJdk17(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inJdk17Scope(path)) return out;
        String s = strip(source);
        for (int p = 0; p < JDK17_CALL_PATTERNS.size(); p++) {
            Matcher m = JDK17_CALL_PATTERNS.get(p).matcher(s);
            while (m.find()) {
                // A call on a type this file defines itself (`dispatcher.threadId()` on its own class) is not the JDK's: its declaration is `fun threadId`.
                if (m.group().startsWith(".threadId") && s.contains("fun threadId")) continue;
                out.add(new Finding(path, lineOf(s, m.start()), "JDK17", m.group().trim() + ": " + JDK17_CALL_WHY.get(p)));
            }
        }
        Matcher m = JDK17_SEQUENCED.matcher(s);
        while (m.find()) {
            if (declaredAsList(s, m.group(1))) {
                out.add(new Finding(path, lineOf(s, m.start()), "JDK17", m.group().trim() + " on the List `" + m.group(1)
                    + "`: a SequencedCollection member, JDK 21; the compiler binds it over Kotlin's extension, so it throws NoSuchMethodError on 17. Use first()/last()/removeAt/add(0, x)/asReversed()"));
            }
        }
        return out;
    }

    static int selfTestJdk17() {
        int failures = 0;
        String t = "tcp/src/jvmTest/kotlin/A.kt";
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("val id = Thread.currentThread().threadId()", t);
        planted.put("Thread.ofVirtual().start { }", "tcp/src/commonJvmTest/kotlin/A.kt");
        planted.put("val t = Thread . ofPlatform().unstarted(r)", t);
        planted.put("Executors.newVirtualThreadPerTaskExecutor().use { }", "io/src/commonJvmMain/kotlin/A.kt");
        planted.put("val v = Math.clamp(x, 0L, 9)", "udp/src/commonTest/kotlin/A.kt");
        planted.put("sb.repeat(\"ab\", 3)", t);
        planted.put("val c = Thread.currentThread().isVirtual()", t);
        planted.put("val xs = mutableListOf(1)\\nxs.removeFirst()", t);
        planted.put("fun f(items: List<Int>) = items.reversed()", t);
        planted.put("val q: MutableList<Int> = ArrayList()\\nq.addLast(1)", "quic-quiche/src/coreTest/kotlin/A.kt");
        planted.put("val a = list.getFirst()", t);
        for (var e : planted.entrySet()) {
            String text = e.getKey().replace("\\n", "\n");
            if (ruleJdk17(e.getValue(), text + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted JDK17 case was not caught: " + e.getValue() + "\n" + text);
                failures++;
            }
        }
        Map<String, String> clean = new LinkedHashMap<>();
        clean.put("val id = Thread.currentThread().id", t);
        clean.put("val id = Thread.currentThread().threadId()", "tcp-natives/src/jvm21Main/kotlin/A.kt");
        clean.put("val id = Thread.currentThread().threadId()", "tcp/src/jvm21Test/kotlin/A.kt");
        clean.put("val id = Thread.currentThread().threadId()", "tcp/src/jsMain/kotlin/A.kt");
        clean.put("// Thread.threadId() is JDK 19\\nval s = \"Math.clamp(x)\"", t);
        clean.put("val q = ArrayDeque<Int>()\\nq.removeFirst()\\nq.addLast(1)", t);
        clean.put("val q: java.util.ArrayDeque<Int> = ArrayDeque()\\nq.removeLast()", t);
        clean.put("for (i in xs.indices.reversed()) {}", t);
        clean.put("val xs = listOf(1)\\nval r = xs.asReversed()", t);
        clean.put("val s = \"ab\".repeat(3)", t);
        clean.put("val n = x.coerceIn(0, 9)", t);
        clean.put("class A { val reads = ArrayDeque<Int>() ; fun f() = reads.removeFirst() }\nclass B { val reads = ArrayList<Int>() }", t);
        for (var e : clean.entrySet()) {
            String text = e.getKey().replace("\\n", "\n");
            List<Finding> found = ruleJdk17(e.getValue(), text + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean JDK17 case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule JDK17: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    static List<Finding> jdk17Findings(Path root) throws IOException {
        List<Finding> hits = new ArrayList<>();
        int scanned = 0;
        try (Stream<Path> modules = Stream.concat(Stream.of(root), Files.list(root).filter(Files::isDirectory).sorted())) {
            for (Path module : modules.toList()) {
                if (module.getFileName() != null && module.getFileName().toString().startsWith(".") && !module.equals(root)) continue;
                Path src = module.resolve("src");
                if (!Files.isDirectory(src)) continue;
                try (Stream<Path> walk = Files.walk(src)) {
                    for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                        String path = root.relativize(file).toString().replace('\\', '/');
                        if (!inJdk17Scope(path)) continue;
                        scanned++;
                        hits.addAll(ruleJdk17(path, Files.readString(file)));
                    }
                }
            }
        }
        if (scanned == 0) {
            System.err.println("rule JDK17 found no JVM-side source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        System.out.println("  rule JDK17: " + scanned + " sources the 17 base compiles, " + hits.size() + " violations");
        return hits;
    }

    // ─── Rule RC: no runCatching in a suspend function of production code ─────────────────────────────────────────────────────────
    //
    // `runCatching { }` catches Throwable, a CancellationException too: a suspend function that wraps a suspending call in it swallows its own
    // coroutine's cancellation and goes on as if nothing had been asked (http3's server closed a response that way and skipped the reset that tells
    // the client the request was abandoned). A text rule: a `runCatching {` inside a function whose head says `suspend` is a finding. Fine where the
    // block cannot be cancelled (inside `withContext(NonCancellable)`) or the cancellation is rethrown after: say so, `// cancellation-ok: <reason>`
    // on that line or the one above. The right forms: `try { .. } catch (e: CancellationException) { throw e } catch (_: Throwable) { .. }`, or
    // a block with nothing that suspends, in a function that does not.

    static final Pattern RUN_CATCHING_CALL = Pattern.compile("\\brunCatching\\s*\\{");

    static boolean inMainSources(String path) {
        String[] parts = path.split("/");
        if (!path.endsWith(".kt") || parts[0].startsWith(".") || parts[0].equals("tools") || parts[0].equals("benchmarks") || parts[0].equals("ios-probe")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        return parts.length >= src + 3 && parts[src].equals("src") && parts[src + 1].endsWith("Main");
    }

    static boolean cancellationOk(String[] raw, int line) {
        for (int l = Math.max(0, line - 2); l <= Math.min(raw.length - 1, line - 1); l++) {
            if (raw[l].contains("cancellation-ok:")) return true;
        }
        return false;
    }

    static List<Finding> ruleRunCatchingSuspend(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inMainSources(path)) return out;
        String code = strip(source);
        String[] raw = source.split("\n", -1);
        String[] lines = code.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher m = RUN_CATCHING_CALL.matcher(lines[i]);
            if (!m.find()) continue;
            int indent = lines[i].length() - lines[i].stripLeading().length();
            boolean suspending = false;
            String before = lines[i].substring(0, m.start());
            if (FUNCTION_HEAD.matcher(before + "fun").find() && before.contains("fun ")) {
                suspending = before.contains("suspend");
            } else {
                // The nearest function head above this line that is declared at a shallower indent: the function this block is in.
                for (int j = i - 1; j >= 0; j--) {
                    String head = lines[j];
                    if (head.isBlank()) continue;
                    int at = head.length() - head.stripLeading().length();
                    if (at < indent && FUNCTION_HEAD.matcher(head).find()) {
                        suspending = head.contains("suspend");
                        break;
                    }
                    if (at == 0 && !head.stripLeading().startsWith("@")) break;
                }
            }
            if (suspending && !cancellationOk(raw, i + 1)) out.add(new Finding(path, i + 1, "RC", raw[i].strip()));
        }
        return out;
    }

    // ─── Rule Y: a test does not drop the cause of a failure ─────────────────────────────────────────────────────────────
    //
    // A test that catches Throwable/Exception and neither uses nor rethrows it hides the real reason a later assertion fails (a bind
    // error became "no port free after 20 tries"). Flagged in test sources: `catch (e: Throwable|Exception) { ... }` whose body never names
    // `e` (`catch (_: ...)` included), and `runCatching { }` used as a statement or reduced with getOrNull/getOrDefault/isSuccess/
    // isFailure/onSuccess/map, which drop the exception. Fine where the cleanup is best effort: say why in a comment on the same or the
    // previous line, `// swallowed-cause-ok: <reason>`. Hits that existed when the rule was added are in scripts/swallowed-cause-baseline.txt:
    // new hits fail, a baseline entry nothing matches fails too, so the list only shrinks.

    static final String CAUSE_BASELINE = "scripts/swallowed-cause-baseline.txt";
    static final Pattern CAUSE_CATCH = Pattern.compile("\\bcatch\\s*\\(\\s*(\\w+)\\s*:\\s*(?:kotlin\\.)?(?:java\\.lang\\.)?(Throwable|Exception)\\s*\\)\\s*\\{");
    static final Pattern CAUSE_RUN_CATCHING = Pattern.compile("\\brunCatching\\s*\\{");

    static int closeOfBlock(String s, int afterOpen) {
        int depth = 1;
        int i = afterOpen;
        while (i < s.length() && depth > 0) {
            char c = s.charAt(i++);
            if (c == '{') depth++;
            else if (c == '}') depth--;
        }
        return depth == 0 ? i : -1;
    }

    static boolean causeOk(String[] raw, int line) {
        for (int l = Math.max(0, line - 2); l <= Math.min(raw.length - 1, line - 1); l++) {
            if (raw[l].contains("swallowed-cause-ok:")) return true;
        }
        return false;
    }

    static List<Finding> ruleCause(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inSpeedScope(path)) return out;
        String s = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher c = CAUSE_CATCH.matcher(s);
        while (c.find()) {
            int end = closeOfBlock(s, c.end());
            if (end < 0) continue;
            String body = s.substring(c.end(), end - 1);
            String name = c.group(1);
            boolean uses = !name.equals("_") && Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(body).find();
            // A use inside a string template ("$e", "${e.message}") is gone from the stripped body: read it from the raw lines of the block.
            int firstLine = lineOf(s, c.start());
            int lastLine = lineOf(s, end);
            for (int l = firstLine - 1; !uses && !name.equals("_") && l < Math.min(raw.length, lastLine); l++) {
                if (raw[l].contains("$" + name) || raw[l].contains("${" + name)) uses = true;
            }
            int line = lineOf(s, c.start());
            if (!uses && !causeOk(raw, line)) {
                out.add(new Finding(path, line, "Y", raw[line - 1].strip()));
            }
        }
        Matcher r = CAUSE_RUN_CATCHING.matcher(s);
        while (r.find()) {
            int end = closeOfBlock(s, r.end());
            if (end < 0) continue;
            int line = lineOf(s, r.start());
            int ls = s.lastIndexOf('\n', r.start()) + 1;
            String before = s.substring(ls, r.start()).strip();
            String after = s.substring(end).stripLeading();
            boolean chained = after.startsWith(".");
            boolean keeps = after.startsWith(".getOrThrow") || after.startsWith(".onFailure") || after.startsWith(".exceptionOrNull")
                || after.startsWith(".fold") || after.startsWith(".getOrElse") || after.startsWith(".recover");
            boolean drops = after.startsWith(".getOrNull") || after.startsWith(".getOrDefault") || after.startsWith(".isSuccess")
                || after.startsWith(".isFailure") || after.startsWith(".onSuccess") || after.startsWith(".map");
            // A result that is kept in a value or passed on is read later; a bare statement drops it.
            boolean bare = !chained && before.isEmpty();
            if (keeps || !(drops || bare)) continue;
            if (!causeOk(raw, line)) out.add(new Finding(path, line, "Y", raw[line - 1].strip()));
        }
        return out;
    }

    static List<Finding> causeFindings(Path root, boolean writeBaseline) throws IOException {
        List<Finding> hits = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        int scanned = 0;
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (path.contains("/build/") || !inSpeedScope(path)) continue;
                    scanned++;
                    hits.addAll(ruleCause(path, Files.readString(file)));
                }
            }
        }
        if (scanned == 0) {
            System.err.println("CoreDefaultsCheck: rule Y found no test source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        Path baseline = root.resolve(CAUSE_BASELINE);
        if (writeBaseline) {
            List<String> lines = new ArrayList<>();
            lines.add("# Hits of rule Y (scripts/CoreDefaultsCheck.java) that existed when it was added: a test that catches Throwable/Exception or runs");
            lines.add("# runCatching and drops the cause. New hits fail; an entry nothing matches fails too, so this list only shrinks.");
            lines.add("# Format: file|statement. Keep the cause (rethrow it, add it to the failure, assert on it), or say why a best-effort cleanup is fine with");
            lines.add("# `// swallowed-cause-ok: <reason>` on that line or the one above, then delete its line here.");
            hits.stream().map(CoreDefaultsCheck::baselineKey).sorted().forEach(lines::add);
            Files.write(baseline, lines);
            System.out.println("CoreDefaultsCheck: wrote " + hits.size() + " rule Y entries to " + CAUSE_BASELINE);
            System.exit(0);
        }
        Map<String, Integer> allowed = new LinkedHashMap<>();
        if (Files.isRegularFile(baseline)) {
            for (String entry : Files.readAllLines(baseline)) {
                if (entry.isBlank() || entry.startsWith("#")) continue;
                allowed.merge(entry.strip(), 1, Integer::sum);
            }
        }
        int baselined = 0;
        List<Finding> out = new ArrayList<>();
        for (Finding f : hits) {
            Integer left = allowed.get(baselineKey(f));
            if (left != null && left > 0) {
                allowed.put(baselineKey(f), left - 1);
                baselined++;
            } else {
                out.add(new Finding(f.file(), f.line(), "Y", "new: " + f.text().strip()
                    + "  (a test must keep the cause: use the exception, rethrow it, or say why with `// swallowed-cause-ok: <reason>`)"));
            }
        }
        for (var entry : allowed.entrySet()) {
            if (entry.getValue() > 0) {
                out.add(new Finding(CAUSE_BASELINE, 0, "Y", "stale baseline entry, remove it: " + entry.getKey()));
            }
        }
        System.out.println("  rule Y: " + scanned + " test sources, " + baselined + " baselined hits (the list only shrinks), " + out.size() + " new or stale");
        return out;
    }

    // Rule TO: a production source bounds a wait on the clock it was given (`Clock.within`, `sleepUntil`), never with kotlinx's own timer:
    // `withTimeout`, `withTimeoutOrNull`, `delay` and `onTimeout` run on the dispatcher's time, so a simulation's virtual time, a recording's
    // clock and an app's test dispatcher cannot decide them. The two places that ARE the real clock are allowed (below). Hits that existed
    // when the rule was added are in scripts/clock-deadline-baseline.txt: new hits fail, a baseline entry nothing matches fails too.

    static final String DEADLINE_BASELINE = "scripts/clock-deadline-baseline.txt";
    static final Pattern DEADLINE_CALL = Pattern.compile("(?<![\\w.])(?:kotlinx\\.coroutines\\.)?(withTimeoutOrNull|withTimeout|delay)\\s*\\(|(?<![\\w])onTimeout\\s*\\(");
    static final Set<String> DEADLINE_ALLOWED = Set.of(
        // The process's clock: its sleep is the dispatcher's delay, and `within` on it is the dispatcher's timer.
        "io/src/commonMain/kotlin/com/ditchoom/io/SystemClocks.kt",
        "io/src/commonMain/kotlin/com/ditchoom/io/ClockWithin.kt");

    static boolean inProductionScope(String path) {
        String[] parts = path.split("/");
        if (!path.endsWith(".kt") || UNPUBLISHED.contains(parts[0]) || parts[0].startsWith(".")) return false;
        int src = parts[0].equals("src") ? 0 : 1;
        if (parts.length < src + 3 || !parts[src].equals("src")) return false;
        // The testkits and the testsuite are test infrastructure (they drive waits on purpose); rule X watches the tests that use them.
        if (parts[0].equals("testsuite") || parts[0].endsWith("testkit")) return false;
        return kindOfSet(parts[src + 1]) == Kind.PRODUCTION;
    }

    static List<Finding> ruleDeadline(String path, String source) {
        List<Finding> out = new ArrayList<>();
        if (!inProductionScope(path) || DEADLINE_ALLOWED.contains(path)) return out;
        String s = strip(source);
        String[] raw = source.split("\n", -1);
        Matcher m = DEADLINE_CALL.matcher(s);
        while (m.find()) {
            int line = lineOf(s, m.start());
            String before = s.substring(Math.max(0, s.lastIndexOf('\n', m.start()) + 1), m.start());
            if (before.matches(".*\\bfun\\s+(?:[\\w<>.]+\\.)?$")) continue;
            out.add(new Finding(path, line, "TO", statementAt(raw, line - 1, true)));
        }
        return out;
    }

    static List<Finding> deadlineFindings(Path root, boolean writeBaseline) throws IOException {
        List<Finding> hits = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) tops.add(module.resolve("src"));
        }
        int scanned = 0;
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = root.relativize(file).toString().replace('\\', '/');
                    if (path.contains("/build/") || !inProductionScope(path)) continue;
                    scanned++;
                    hits.addAll(ruleDeadline(path, Files.readString(file)));
                }
            }
        }
        if (scanned == 0) {
            System.err.println("CoreDefaultsCheck: rule TO found no production source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        Path baseline = root.resolve(DEADLINE_BASELINE);
        if (writeBaseline) {
            List<String> lines = new ArrayList<>();
            lines.add("# Hits of rule TO (scripts/CoreDefaultsCheck.java) that existed when it was added: a production wait bounded by kotlinx's own timer");
            lines.add("# (withTimeout, withTimeoutOrNull, delay, onTimeout) instead of the clock it was given (`Clock.within`). New hits fail; an entry nothing");
            lines.add("# matches fails too, so this list only shrinks. Format: file|statement. Native loop threads that cannot hold a clock say why here, once.");
            hits.stream().map(CoreDefaultsCheck::baselineKey).sorted().forEach(lines::add);
            Files.write(baseline, lines);
            System.out.println("CoreDefaultsCheck: wrote " + hits.size() + " rule TO entries to " + DEADLINE_BASELINE);
            System.exit(0);
        }
        Map<String, Integer> allowed = new LinkedHashMap<>();
        if (Files.isRegularFile(baseline)) {
            for (String entry : Files.readAllLines(baseline)) {
                if (entry.isBlank() || entry.startsWith("#")) continue;
                allowed.merge(entry.strip(), 1, Integer::sum);
            }
        }
        int baselined = 0;
        List<Finding> out = new ArrayList<>();
        for (Finding f : hits) {
            Integer left = allowed.get(baselineKey(f));
            if (left != null && left > 0) {
                allowed.put(baselineKey(f), left - 1);
                baselined++;
            } else {
                out.add(new Finding(f.file(), f.line(), "TO", "new: " + f.text().strip()
                    + "  (bound the wait on the clock it was given: `clock.within(budget, { elapsed }) { ... }` or `clock.sleepUntil`; kotlinx's timer cannot be driven)"));
            }
        }
        for (var entry : allowed.entrySet()) {
            if (entry.getValue() > 0) {
                out.add(new Finding(DEADLINE_BASELINE, 0, "TO", "stale baseline entry, remove it: " + entry.getKey()));
            }
        }
        System.out.println("  rule TO: " + scanned + " production sources, " + baselined + " baselined hits (the list only shrinks), " + out.size() + " new or stale");
        return out;
    }

    static int selfTestDeadline() {
        int failures = 0;
        String p = "tcp/src/commonMain/kotlin/A.kt";
        List<String> planted = List.of(
            "val r = withTimeout(5.seconds) { read() }",
            "val r = withTimeoutOrNull(deadline) { read() }",
            "delay(100.milliseconds)",
            "select<Unit> { onTimeout(bound) { } }",
            "kotlinx.coroutines.delay(10)");
        for (String text : planted) {
            if (ruleDeadline(p, text + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted rule TO case was not caught: " + text);
                failures++;
            }
        }
        List<String> clean = List.of(
            "val r = clock.within(5.seconds, { Late }) { read() }",
            "clock.sleepUntil(until)",
            "// withTimeout(5.seconds) is what this replaced",
            "suspend fun delay(n: Int) = Unit",
            "val s = \"delay(5)\"",
            "val r = withDelay(5)");
        for (String text : clean) {
            List<Finding> found = ruleDeadline(p, text + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean rule TO case was flagged: " + found);
                failures++;
            }
        }
        if (!ruleDeadline("tcp/src/commonTest/kotlin/A.kt", "delay(5)\n").isEmpty()) {
            System.err.println("SELFTEST: rule TO flagged a test source");
            failures++;
        }
        if (!ruleDeadline("io/src/commonMain/kotlin/com/ditchoom/io/SystemClocks.kt", "delay(5)\n").isEmpty()) {
            System.err.println("SELFTEST: rule TO flagged the process clock");
            failures++;
        }
        if (failures == 0) System.out.println("  rule TO: planted " + planted.size() + "/" + planted.size() + ", clean " + (clean.size() + 2) + "/" + (clean.size() + 2));
        return failures;
    }

    static int selfTestCause() {
        int failures = 0;
        String t = "tcp/src/jvmTest/kotlin/A.kt";
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("try { bind() } catch (e: Throwable) { retries++ }", t);
        planted.put("try { bind() } catch (_: Throwable) { }", t);
        planted.put("try { bind() } catch (e: Exception) { fail(\"no port free\") }", t);
        planted.put("runCatching { server.close() }", t);
        planted.put("val port = runCatching { bind() }.getOrNull()", "io/src/commonTest/kotlin/A.kt");
        planted.put("if (runCatching { bind() }.isSuccess) go()", "io/src/commonTest/kotlin/A.kt");
        planted.put("// swallowed-cause-ok:\ntry { a() } catch (e: Throwable) { n++ }\ntry { b() } catch (e: Throwable) { n++ }", t);
        for (var e : planted.entrySet()) {
            String text = e.getKey().replace("\\n", "\n");
            if (ruleCause(e.getValue(), text + "\n").isEmpty()) {
                System.err.println("SELFTEST: a planted rule Y case was not caught: " + e.getValue() + "\n" + text);
                failures++;
            }
        }
        Map<String, String> clean = new LinkedHashMap<>();
        clean.put("try { bind() } catch (e: Throwable) { fail(\"no port free: $e\") }", t);
        clean.put("try { bind() } catch (e: Exception) { throw AssertionError(\"bind\", e) }", t);
        clean.put("try { bind() } catch (e: java.io.IOException) { retries++ }", t);
        clean.put("// swallowed-cause-ok: best-effort close after the assertion\ntry { close() } catch (_: Throwable) { }", t);
        clean.put("try { close() } catch (_: Throwable) { } // swallowed-cause-ok: the server is gone already", t);
        clean.put("val r = runCatching { bind() }\nassertTrue(r.isFailure)", t);
        clean.put("runCatching { bind() }.onFailure { log(it) }", t);
        clean.put("val port = runCatching { bind() }.getOrThrow()", t);
        clean.put("try { bind() } catch (e: Throwable) { retries++ }", "tcp/src/jvmMain/kotlin/A.kt");
        for (var e : clean.entrySet()) {
            String text = e.getKey().replace("\\n", "\n");
            List<Finding> found = ruleCause(e.getValue(), text + "\n");
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean rule Y case was flagged: " + found);
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule Y: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    // ------------------------------------------------------------------------------------------------------------------
    // TR: a call that returns a TestResult is returned, not dropped.
    // ------------------------------------------------------------------------------------------------------------------
    //
    // On Kotlin/JS and wasmJs `runTest` returns a promise (TestResult) that the test framework waits for only when the test function
    // returns it. A `runTest { }` that is a statement of a loop, of a function body or before the end of a block is started and
    // dropped: the test passes whatever the body does, and its failure surfaces later in another test or never. On the JVM and native
    // the call blocks, so only a JS run shows the fault. The rule reads every source set that feeds a JS or wasmJs compilation
    // (inSurrogateScope) and flags a call of a function that returns TestResult (runTest, recordedTest, runTestNoTimeSkipping, and
    // every function of the scope declared `: TestResult` or `= runTest ...`) when it stands as a statement whose value is dropped:
    // not last in its block, or last in a function body, a loop or a repeat/forEach lambda. One test that awaits all of them
    // (`= runTest { for (..) { body() } }` with the body a suspend function) or one test each cures it.

    static final Set<String> TEST_RESULT_BASE = Set.of("runTest", "runTestNoTimeSkipping", "recordedTest", "runTestWithTimeout");
    static final Set<String> TEST_RESULT_NOT_NAMES = Set.of("run", "runBlocking", "with", "apply", "also", "let");
    static final Set<String> UNIT_LAMBDAS = Set.of("repeat", "forEach", "forEachIndexed", "also", "apply", "onEach", "launch", "async");
    static final Pattern TR_FUN = Pattern.compile("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.<>?, ]+\\.)?(\\w+)\\s*\\(");

    static int matchClose(String s, int open) {
        char o = s.charAt(open);
        char c = o == '(' ? ')' : o == '{' ? '}' : o == '[' ? ']' : '>';
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == o) depth++;
            else if (ch == c && --depth == 0) return i;
        }
        return -1;
    }

    /**
     * Names the scope declares as returning a TestResult: `: TestResult`, or an expression body that is such a call. A name that
     * is also declared with another result anywhere in the scope is left out: a call of it cannot be told from the other by text.
     */
    static Set<String> testResultNames(java.util.Collection<String> strippedSources) {
        Set<String> names = new HashSet<>(TEST_RESULT_BASE);
        Pattern afterSignature = Pattern.compile("\\G\\s*(?::\\s*([\\w.]+)|=\\s*(\\w+)\\s*[({<])");
        for (int round = 0; round < 4; round++) {
            Map<String, Integer> declared = new HashMap<>();
            Map<String, Integer> returning = new HashMap<>();
            for (String s : strippedSources) {
                Matcher m = TR_FUN.matcher(s);
                while (m.find()) {
                    String name = m.group(1);
                    if (TEST_RESULT_NOT_NAMES.contains(name) || TEST_RESULT_BASE.contains(name)) continue;
                    declared.merge(name, 1, Integer::sum);
                    int close = matchClose(s, m.end() - 1);
                    if (close < 0) continue;
                    Matcher after = afterSignature.matcher(s);
                    after.region(close + 1, s.length());
                    if (!after.lookingAt()) continue;
                    if ("TestResult".equals(after.group(1)) || (after.group(2) != null && names.contains(after.group(2)))) returning.merge(name, 1, Integer::sum);
                }
            }
            for (var e : returning.entrySet()) if (e.getValue().equals(declared.get(e.getKey()))) names.add(e.getKey());
        }
        return names;
    }

    /** Index of the first character of the statement or head that [open] (a `{`) belongs to; parentheses are skipped as a unit. */
    static int headStart(String s, int open) {
        int depth = 0;
        for (int i = open - 1; i >= 0; i--) {
            char ch = s.charAt(i);
            if (ch == ')' || ch == ']') depth++;
            else if (ch == '(' || ch == '[') depth--;
            else if (depth <= 0 && (ch == '{' || ch == '}' || ch == ';')) return i + 1;
        }
        return 0;
    }

    /** The `{` that encloses [pos], or -1 at the top level. */
    static int enclosingOpen(String s, int pos) {
        int depth = 0;
        for (int i = pos - 1; i >= 0; i--) {
            char ch = s.charAt(i);
            if (ch == '}') depth++;
            else if (ch == '{' && depth-- == 0) return i;
        }
        return -1;
    }

    /** True when the expression that starts at [at] is a statement whose value is dropped. */
    static boolean droppedStatement(String s, int at, int depthGuard) {
        if (depthGuard > 8) return false;
        int p = at - 1;
        while (p >= 0 && Character.isWhitespace(s.charAt(p))) p--;
        if (p >= 0) {
            char prev = s.charAt(p);
            boolean opener = prev == '{' || prev == '}' || prev == ';';
            boolean newLine = s.substring(p + 1, at).indexOf('\n') >= 0;
            if (!opener && !(newLine && (prev == ')' || prev == ']' || prev == '"' || Character.isJavaIdentifierPart(prev)))) return false;
            if (!opener) {
                int ws = p;
                while (ws >= 0 && Character.isJavaIdentifierPart(s.charAt(ws))) ws--;
                String word = s.substring(ws + 1, p + 1);
                if (word.equals("return") || word.equals("else") || word.equals("yield") || word.equals("throw")) return false;
            }
        }
        int end = callEnd(s, at);
        if (end < 0) return false;
        int q = end;
        while (q < s.length() && Character.isWhitespace(s.charAt(q))) q++;
        if (q < s.length() && (s.charAt(q) == '.' || s.charAt(q) == '?' || s.charAt(q) == '=' || s.charAt(q) == ',' || s.charAt(q) == ')')) return false;
        boolean last = q >= s.length() || s.charAt(q) == '}';
        int open = enclosingOpen(s, at);
        if (open < 0) return false;
        if (!last) return true;
        int hs = headStart(s, open);
        String head = s.substring(hs, open).strip();
        // a function body (a block body returns with `return`); `= foo {` is a lambda of an expression body
        Matcher fun = TR_FUN.matcher(head);
        if (fun.find()) {
            int close = matchClose(head, fun.end() - 1);
            String rest = close < 0 ? "" : head.substring(close + 1);
            return !rest.contains("=");
        }
        if (head.matches("(?s)(?:\\w+@\\s*)?(for|while)\\s*\\(.*\\)")) return true;
        if (head.equals("do")) return true;
        String calleeHead = head;
        if (calleeHead.endsWith(")")) {
            int depth = 0;
            for (int k = calleeHead.length() - 1; k >= 0; k--) {
                char ch = calleeHead.charAt(k);
                if (ch == ')') depth++;
                else if (ch == '(' && --depth == 0) { calleeHead = calleeHead.substring(0, k).strip(); break; }
            }
        }
        Matcher callee = Pattern.compile("(\\w+)$").matcher(calleeHead);
        if (callee.find() && UNIT_LAMBDAS.contains(callee.group(1))) return true;
        // a block of if/else/try/catch/finally gives its value to the statement it belongs to
        if (head.matches("(?s)(else|try|finally)") || head.matches("(?s)(if|catch)\\s*\\(.*\\)") || head.matches("(?s)else\\s+if\\s*\\(.*\\)")) {
            int start = hs;
            while (start < open && Character.isWhitespace(s.charAt(start))) start++;
            return droppedStatement(s, start, depthGuard + 1);
        }
        return false;
    }

    /** End of the call that starts at [at]: the name, type arguments, arguments and trailing lambdas on the same line. */
    static int callEnd(String s, int at) {
        int i = at;
        while (i < s.length() && Character.isJavaIdentifierPart(s.charAt(i))) i++;
        while (true) {
            int j = i;
            while (j < s.length() && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) j++;
            if (j < s.length() && (s.charAt(j) == '(' || s.charAt(j) == '{' || (s.charAt(j) == '<' && i == j))) {
                int c = matchClose(s, j);
                if (c < 0) return -1;
                i = c + 1;
            } else return i;
        }
    }

    /** TR over one source; [names] are the functions of the scope that return a TestResult. */
    static List<Finding> ruleTestResult(String path, String source, Set<String> names) {
        List<Finding> out = new ArrayList<>();
        if (!inSurrogateScope(path)) return out;
        String s = strip(source);
        Matcher m = Pattern.compile("(?<![\\w.])(" + String.join("|", names) + ")\\b").matcher(s);
        while (m.find()) {
            int at = m.start();
            int after = m.end();
            while (after < s.length() && (s.charAt(after) == ' ' || s.charAt(after) == '\t')) after++;
            if (after >= s.length() || (s.charAt(after) != '(' && s.charAt(after) != '{' && s.charAt(after) != '<')) continue;
            int back = at - 1;
            while (back >= 0 && Character.isWhitespace(s.charAt(back))) back--;
            if (back >= 2 && s.startsWith("fun", back - 2)) continue;
            if (droppedStatement(s, at, 0)) {
                out.add(new Finding(path, lineOf(s, at), "TR", m.group(1) + " returns a TestResult that nobody waits for here: on Node and wasm the test"
                    + " ends before its body does. Return it (`= runTest { for (..) { body() } }` over a suspend body), or make one test each."));
            }
        }
        return out;
    }

    static List<Finding> testResultFindings(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        List<Path> tops = new ArrayList<>();
        tops.add(root.resolve("src"));
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                if (!module.getFileName().toString().startsWith(".")) tops.add(module.resolve("src"));
            }
        }
        for (Path top : tops) {
            if (!Files.isDirectory(top)) continue;
            try (Stream<Path> walk = Files.walk(top)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    if (inSurrogateScope(root.relativize(file).toString().replace('\\', '/'))) files.add(file);
                }
            }
        }
        if (files.isEmpty()) {
            System.err.println("rule TR found no JS-side source under " + root + "; refusing to pass an empty scan");
            System.exit(1);
        }
        Map<Path, String> sources = new LinkedHashMap<>();
        for (Path f : files) sources.put(f, Files.readString(f));
        Set<String> names = testResultNames(sources.values().stream().map(CoreDefaultsCheck::strip).toList());
        List<Finding> hits = new ArrayList<>();
        for (var e : sources.entrySet()) {
            hits.addAll(ruleTestResult(root.relativize(e.getKey()).toString().replace('\\', '/'), e.getValue(), names));
        }
        System.out.println("  rule TR: " + files.size() + " sources that compile to Kotlin/JS or wasmJs, " + names.size() + " functions that return a TestResult, " + hits.size() + " violations");
        return hits;
    }

    static int selfTestTestResult() {
        int failures = 0;
        String t = "tcp/src/commonTest/kotlin/com/ditchoom/tcp/A.kt";
        Map<String, String> planted = new LinkedHashMap<>();
        planted.put("@Test\nfun a() {\n    for (i in 0..2) {\n        runTest { check(i) }\n    }\n}", t);
        planted.put("@Test\nfun a() {\n    repeat(3) { runTest { check(it) } }\n}", t);
        planted.put("@Test\nfun a() {\n    runTest { one() }\n    runTest { two() }\n}", t);
        planted.put("@Test\nfun a() {\n    runTest { one() }\n}", t);
        planted.put("@Test\nfun a() {\n    setUp()\n    recordedTest { one() }\n}", t);
        planted.put("fun helper(): TestResult = runTest { one() }\n@Test\nfun a() {\n    helper()\n}", t);
        planted.put("@Test\nfun a() {\n    if (x) {\n        runTest { one() }\n    }\n}", t);
        planted.put("@Test\nfun a() {\n    listOf(1, 2).forEach { runTest { check(it) } }\n}", t);
        planted.put("@Test\nfun a() {\n    runTestNoTimeSkipping { one() }\n    done()\n}", "x/src/jsTest/kotlin/A.kt");
        Map<String, String> clean = new LinkedHashMap<>();
        clean.put("@Test\nfun a() = runTest {\n    for (i in 0..2) check(i)\n}", t);
        clean.put("@Test\nfun a(): TestResult {\n    setUp()\n    return runTest { one() }\n}", t);
        clean.put("@Test\nfun a() = recordedTest {\n    one()\n}", t);
        clean.put("@Test\nfun a(): TestResult = runTest {\n    runBlocking { one() }\n}", t);
        clean.put("@Test\nfun a() = if (x) runTest { one() } else runTest { two() }", t);
        clean.put("@Test\nfun a() {\n    for (i in 0..2) {\n        runTest { check(i) }\n    }\n}", "tcp/src/jvmTest/kotlin/A.kt");
        clean.put("fun helper(): TestResult = runTest { one() }\n@Test\nfun a() = helper()", t);
        clean.put("@Test\nfun a() = onEventLoop {\n    one()\n}", t);
        clean.put("@Test\nfun a() {\n    val r = runTest { one() }\n    r.hashCode()\n}", t);
        for (var e : planted.entrySet()) {
            if (trFindings(e.getKey(), e.getValue()).isEmpty()) {
                System.err.println("SELFTEST: a planted rule TR case was not caught: " + e.getValue() + "\n" + e.getKey());
                failures++;
            }
        }
        for (var e : clean.entrySet()) {
            List<Finding> found = trFindings(e.getKey(), e.getValue());
            if (!found.isEmpty()) {
                System.err.println("SELFTEST: a clean rule TR case was flagged: " + found + "\n" + e.getKey());
                failures++;
            }
        }
        if (failures == 0) System.out.println("  rule TR: planted " + planted.size() + "/" + planted.size() + ", clean " + clean.size() + "/" + clean.size());
        return failures;
    }

    static List<Finding> trFindings(String text, String path) {
        String source = text + "\n";
        return ruleTestResult(path, source, testResultNames(List.of(strip(source))));
    }
}
