import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * No production source and no ABI dump names a type or entry point that was deleted with the 4.x QUIC API.
 *
 *     java scripts/DeletedFourXNamesCheck.java <repository root>
 *     java scripts/DeletedFourXNamesCheck.java --selftest
 *
 * Scanned: every `src/&lt;set&gt;Main` source tree of the root project and of each module, and every file under a
 * module's `api/` directory. Comments and strings are scanned too: a KDoc that names a deleted type is a lie about
 * the code. A name is matched as a whole word.
 *
 * Every violation fails; there is no allow-list. Finding no file at all is a failure: a scan that matched nothing
 * must not look like a clean one.
 */
public class DeletedFourXNamesCheck {
    // QuicEngine is not here: 5.0 reuses the name for the contract an engine implements (owner, 2026-12-11:
    // the engine is the first argument, `QuicConnection.connect(Quiche, host, port, alpn)`). Its 4.x SPI names stay.
    static final List<String> DELETED = List.of(
        "QuicScope", "QuicServer", "QuicByteStreamMux", "QuicStreamMux", "DatagramReceiveResult",
        "QuicCloseContext", "QuicCloseAttribution", "QuicStreamOpenException", "EngineCapabilities",
        "QuicClientBinding", "QuicPortBinding", "MigrationTarget", "MigrationResult", "QuicPathState",
        "QuicLocalEndpoint", "AlpnDemux", "QuicEngineSpi", "UnsupportedQuicEngine",
        "DatagramStreamConflictPolicy", "appleAllowOversizedServerCert", "datagramStreamConflictPolicy",
        "withQuicConnection", "withQuicServer", "withQuicMux", "runUntilClosed", "MaxDatagramSize", "QuicCapabilities",
        "QuicConnectionState", "QuicByteStream", "FinishingWrite");

    static final Pattern NAME = Pattern.compile("(?<![A-Za-z0-9_])(" + String.join("|", DELETED) + ")(?![A-Za-z0-9_])");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: DeletedFourXNamesCheck <repository root> | --selftest");
            System.exit(2);
        }
        Result result = run(Path.of(args[0]));
        System.out.println("DeletedFourXNamesCheck: " + result.scanned + " files scanned, " + DELETED.size() + " deleted names");
        for (String line : result.failures) System.err.println(line);
        if (!result.failures.isEmpty()) {
            System.err.println("DeletedFourXNamesCheck: " + result.failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    record Result(int scanned, List<String> failures) {}

    static Result run(Path root) throws IOException {
        List<String> failures = new ArrayList<>();
        int scanned = 0;
        for (Path file : scannedFiles(root)) {
            scanned++;
            Set<String> names = new TreeSet<>();
            Matcher m = NAME.matcher(Files.readString(file));
            while (m.find()) names.add(m.group(1));
            for (String name : names) failures.add(root.relativize(file).toString().replace('\\', '/') + ": names deleted 4.x name " + name);
        }
        if (scanned == 0) failures.add("no source found; refusing to pass an empty scan");
        return new Result(scanned, failures);
    }

    /** The `*Main` source trees and `api/` dumps of the root project and of every top-level module. */
    static List<Path> scannedFiles(Path root) throws IOException {
        List<Path> projects = new ArrayList<>();
        projects.add(root);
        try (Stream<Path> top = Files.list(root)) {
            top.filter(Files::isDirectory).filter(p -> Files.isDirectory(p.resolve("src")) || Files.isDirectory(p.resolve("api")))
                .sorted().forEach(projects::add);
        }
        List<Path> out = new ArrayList<>();
        for (Path project : projects) {
            Path src = project.resolve("src");
            if (Files.isDirectory(src)) {
                try (Stream<Path> sets = Files.list(src)) {
                    for (Path set : (Iterable<Path>) sets.filter(p -> p.getFileName().toString().endsWith("Main")).sorted()::iterator) {
                        try (Stream<Path> walk = Files.walk(set)) {
                            walk.filter(Files::isRegularFile).filter(DeletedFourXNamesCheck::isSource).sorted().forEach(out::add);
                        }
                    }
                }
            }
            Path api = project.resolve("api");
            if (Files.isDirectory(api) && !project.equals(root)) {
                try (Stream<Path> walk = Files.walk(api)) {
                    walk.filter(Files::isRegularFile).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    static boolean isSource(Path p) {
        String n = p.getFileName().toString();
        return n.endsWith(".kt") || n.endsWith(".java") || n.endsWith(".def") || n.endsWith(".h") || n.endsWith(".c");
    }

    // ---- selftest ----

    static void selftest() throws IOException {
        Path root = Files.createTempDirectory("deleted-four-x-names");
        write(root, "quic-quiche/src/commonMain/kotlin/Api.kt", "package p\n/** A QuicConnection. */\ninterface QuicConnection\n");
        write(root, "quic-quiche/api/jvm/quic.api", "public abstract interface class com/ditchoom/quic/QuicConnection {\n}\n");
        write(root, "quic-quiche/src/commonTest/kotlin/T.kt", "val x = QuicScope\n");
        expect(root, 0, "a clean tree passes, and a test source set is not scanned");

        write(root, "quic-quiche/src/commonMain/kotlin/Code.kt", "package p\nval x: QuicScope? = null\n");
        expect(root, 1, "a deleted type in code fails");
        write(root, "quic-quiche/src/commonMain/kotlin/Code.kt", "package p\n/** Use [QuicByteStreamMux] here. */\nval x = 1\n");
        expect(root, 1, "a deleted type in a KDoc fails");
        write(root, "quic-quiche/src/commonMain/kotlin/Code.kt", "package p\nval x = \"withQuicConnection\"\n");
        expect(root, 1, "a deleted entry point in a string fails");
        write(root, "quic-quiche/src/commonMain/kotlin/Code.kt", "package p\nclass QuicScopeLike\nval QuicServers = 1\n");
        expect(root, 0, "a longer identifier is not the deleted name");
        Files.delete(root.resolve("quic-quiche/src/commonMain/kotlin/Code.kt"));

        write(root, "quic-quiche/src/jvmMain/kotlin/Other.kt", "package p\nval e = UnsupportedQuicEngine\n");
        expect(root, 1, "any *Main source set is scanned");
        Files.delete(root.resolve("quic-quiche/src/jvmMain/kotlin/Other.kt"));

        write(root, "src/commonMain/kotlin/Root.kt", "package p\n// MigrationResult\n");
        expect(root, 1, "the root project is scanned");
        Files.delete(root.resolve("src/commonMain/kotlin/Root.kt"));

        write(root, "quic-quiche/api/jvm/quic.api", "public final class com/ditchoom/quic/quiche/QuicPathState {\n}\n");
        expect(root, 1, "an ABI dump naming a deleted type fails");
        write(root, "quic-quiche/api/jvm/quic.api", "public abstract interface class com/ditchoom/quic/QuicConnection {\n}\n");
        expect(root, 0, "the fixed dump passes");

        Path empty = Files.createTempDirectory("deleted-four-x-names-empty");
        if (run(empty).failures.isEmpty()) {
            System.err.println("selftest FAILED: an empty scan must fail");
            System.exit(1);
        }
        System.out.println("DeletedFourXNamesCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    static void expect(Path root, int failures, String what) throws IOException {
        List<String> got = run(root).failures;
        if (got.size() != failures) {
            System.err.println("selftest FAILED: " + what + ": expected " + failures + " failure(s), got " + got);
            System.exit(1);
        }
    }
}
