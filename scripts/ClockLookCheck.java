import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A wait is not given a duration that was made from a look at a clock.
 *
 *     java scripts/ClockLookCheck.java <repository root>
 *     java scripts/ClockLookCheck.java --selftest
 *
 * `clock.within(deadline - clock.now(), ...)` or `delay(at - now())` reads the clock, makes a duration, and hands it to a timer that
 * reads the clock again when it arms. What passes between the two looks is waited for on top, so a turn comes late (a process that stood
 * still between them shows it in production), and on a clock that is moved by hand the wait can be armed after the move and never end.
 * Wait for the point in time (`sleepUntil(point)`), raced against what ends the wait, or hand over a duration that was given, not read.
 *
 * Production sources (`*Main/`, `main/`) are read; a call of `within`, `withTimeout`, `withTimeoutOrNull` or `delay` whose argument
 * list (up to the end of its line) reads `now()` is a violation. A line that stays on purpose goes in scripts/clock-look-allowlist.txt as
 * `path:text of the line`, with a reason after ` -- `; a line there that no longer matches fails too.
 */
public class ClockLookCheck {
    static final String ALLOW = "scripts/clock-look-allowlist.txt";
    static final Pattern CALL = Pattern.compile("(?:\\.within|\\bwithin|\\bwithTimeout|\\bwithTimeoutOrNull|\\bdelay)\\s*\\((.*)");
    static final Pattern LOOK = Pattern.compile("\\bnow\\(\\)");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: ClockLookCheck <repository root> | --selftest");
            System.exit(2);
        }
        List<String> failures = new ArrayList<>();
        int files = run(Path.of(args[0]), failures);
        System.out.println("ClockLookCheck: " + files + " production files looked at");
        for (String f : failures) System.err.println(f);
        if (!failures.isEmpty()) {
            System.err.println("ClockLookCheck: " + failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    static boolean production(String rel) {
        if (!rel.endsWith(".kt")) return false;
        if (rel.startsWith("build/") || rel.contains("/build/") || rel.startsWith(".")) return false;
        return rel.contains("/src/") && (rel.matches(".*/src/[A-Za-z0-9]*[Mm]ain/.*") || rel.contains("/src/main/"));
    }

    static int run(Path root, List<String> failures) throws IOException {
        List<String> allow = new ArrayList<>();
        Path allowFile = root.resolve(ALLOW);
        if (Files.isRegularFile(allowFile)) {
            for (String line : Files.readAllLines(allowFile)) {
                String t = line.strip();
                if (!t.isEmpty() && !t.startsWith("#")) allow.add(t);
            }
        }
        boolean[] used = new boolean[allow.size()];
        int[] files = {0};
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!production(rel)) continue;
                files[0]++;
                List<String> lines = Files.readAllLines(p);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (line.strip().startsWith("//") || line.strip().startsWith("*")) continue;
                    Matcher m = CALL.matcher(line);
                    if (!m.find() || !LOOK.matcher(m.group(1)).find()) continue;
                    String key = rel + ":" + line.strip();
                    boolean ok = false;
                    for (int a = 0; a < allow.size(); a++) {
                        String entry = allow.get(a);
                        int cut = entry.indexOf(" -- ");
                        if ((cut < 0 ? entry : entry.substring(0, cut)).equals(key)) {
                            used[a] = true;
                            ok = true;
                        }
                    }
                    if (!ok) failures.add(rel + ":" + (i + 1) + ": a wait is given a duration made from a look at the clock: " + line.strip());
                }
            }
        }
        for (int a = 0; a < allow.size(); a++) {
            if (!used[a]) failures.add(ALLOW + ": no line matches any more: " + allow.get(a));
        }
        return files[0];
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path dir = Files.createTempDirectory("clocklook");
        Path src = dir.resolve("m/src/commonMain/kotlin/A.kt");
        Files.createDirectories(src.getParent());
        expect(dir, src, "clock.within((start.raw - clock.now().raw).nanoseconds, { }) { x() }", 1, "made from a look");
        expect(dir, src, "override suspend fun until(at: Nanos) = delay((at - now()).nanoseconds)", 1, "made from a look");
        expect(dir, src, "clock.within(5.seconds, { }) { x() }", 0, "");
        expect(dir, src, "clock.sleepUntil(Nanos(clock.now().raw + 5))", 0, "");
        expect(dir, src, "// delay(at - now())", 0, "");
        Path test = dir.resolve("m/src/commonTest/kotlin/B.kt");
        Files.createDirectories(test.getParent());
        Files.writeString(test, "clock.within(a - clock.now(), { }) { x() }\n");
        expect(dir, src, "val x = 1", 0, "");
        Files.writeString(src, "clock.within(a - clock.now(), { }) { x() }\n");
        Files.createDirectories(dir.resolve("scripts"));
        Files.writeString(dir.resolve(ALLOW), "m/src/commonMain/kotlin/A.kt:clock.within(a - clock.now(), { }) { x() } -- the point is read once\n");
        List<String> f = new ArrayList<>();
        run(dir, f);
        if (!f.isEmpty()) fail("an allowed line was reported: " + f);
        Files.writeString(src, "val x = 1\n");
        f.clear();
        run(dir, f);
        if (f.size() != 1 || !f.get(0).contains("no line matches")) fail("a stale allowlist line was not reported: " + f);
        System.out.println("ClockLookCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void expect(Path dir, Path src, String code, int failures, String mention) throws IOException {
        Files.deleteIfExists(dir.resolve(ALLOW));
        Files.writeString(src, code + "\n");
        List<String> got = new ArrayList<>();
        run(dir, got);
        if (got.size() != failures || (failures > 0 && !got.get(0).contains(mention))) fail(code + ": expected " + failures + ", got " + got);
    }

    static void fail(String what) {
        System.err.println("selftest FAILED: " + what);
        System.exit(1);
    }
}
