import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The protocol files of :http3 name no QUIC type.
 *
 *     java scripts/Http3CodecIsolationCheck.java <repository root>
 *     java scripts/Http3CodecIsolationCheck.java --selftest
 *
 * HTTP/3's frames and field sections are in :http3, which cannot name QUIC: its module does not depend on it. What is
 * left here are the files in [CODEC_FILES], the WebTransport wire and QPACK's coroutine drivers, written for any
 * transport. One of them may not mention package `com.ditchoom.quic.quiche` (an import or a qualified name), nor any
 * public top-level type declared under that package in :quic-quiche, nor any non-private top-level type of a binding
 * file (a main-source file not listed): it would drag the transport in with it. A listed file that does not exist is a
 * failure: the scan must not shrink unnoticed.
 */
public class Http3CodecIsolationCheck {
    static final String MODULE = "http3";
    static final List<String> QUIC_MODULES = List.of("quic-quiche");
    static final String QUIC_DIR = "/com/ditchoom/quic/quiche/";
    static final Set<String> CODEC_FILES = Set.of(
        // the wire the module had before :socket-http3 merged into it
        "CriticalStreamGuard.kt", "H3Code.kt", "Http3ErrorCode.kt", "Http3Frame.kt", "Http3FrameHead.kt",
        "Http3LengthCodec.kt", "Http3StreamId.kt", "Http3Violation.kt", "Qpack.kt", "QpackAcknowledgments.kt",
        "QpackBlockedStreams.kt", "QpackDecoder.kt", "QpackDynamicTable.kt", "QpackEncoder.kt", "QpackFieldSectionCodec.kt",
        "QpackFieldSectionPrefix.kt", "QpackHuffman.kt", "QpackInsertCount.kt", "QpackInstructions.kt",
        "QpackPrefixedInteger.kt", "ReceivedSection.kt", "SectionToSend.kt", "FieldsEdge.kt", "QpackStaticTable.kt", "QpackStringLiteral.kt", "ReadBufferViewCodec.kt", "VarIntCodec.kt",
        "Http3Observed.kt", "Http3Request.kt", "Http3Settings.kt", "PeerSwitch.kt", "ResetWhy.kt", "QpackDecoderDriver.kt", "QpackDecoderStream.kt", "QpackEncoderDriver.kt", "InsertsOwed.kt",
        "WebTransportAdvertisement.kt", "WebTransportCapsuleParse.kt",
        "WebTransportPeerSupport.kt", "WebTransportSubprotocol.kt", "WebTransportWire.kt");

    static final Pattern TOP_LEVEL_TYPE = Pattern.compile("^((?:[a-z]+\\s+)*)(?:class|object|interface|typealias)\\s+`?(\\w+)`?");
    static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    static final Pattern QUIC_PACKAGE = Pattern.compile("\\bditchoom\\s*\\.\\s*quic\\s*\\.\\s*quiche\\b");

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) {
            selftest();
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: Http3CodecIsolationCheck <repository root> | --selftest");
            System.exit(2);
        }
        Result result = run(Path.of(args[0]), CODEC_FILES);
        System.out.println("Http3CodecIsolationCheck: " + result.codec + " codec files, " + result.binding + " binding files, "
            + result.quicTypes + " QUIC type names");
        for (String line : result.failures) System.err.println(line);
        if (!result.failures.isEmpty()) {
            System.err.println("Http3CodecIsolationCheck: " + result.failures.size() + " failure(s)");
            System.exit(1);
        }
    }

    record Result(int codec, int binding, int quicTypes, List<String> failures) {}

    static Result run(Path root, Set<String> codecFiles) throws IOException {
        List<String> failures = new ArrayList<>();

        Map<String, String> quicTypes = new TreeMap<>();
        for (String module : QUIC_MODULES) {
            for (Path file : mainSources(root, module)) {
                if (!file.toString().replace('\\', '/').contains(QUIC_DIR)) continue;
                for (String line : stripped(file).split("\n", -1)) {
                    Matcher m = TOP_LEVEL_TYPE.matcher(line);
                    if (m.find() && !m.group(1).contains("internal") && !m.group(1).contains("private")) quicTypes.putIfAbsent(m.group(2), rel(root, file));
                }
            }
        }
        if (quicTypes.isEmpty()) failures.add("no QUIC type found under " + QUIC_MODULES + "; refusing to pass an empty scan");

        List<Path> main = mainSources(root, MODULE);
        Map<String, String> bindingTypes = new TreeMap<>();
        for (Path file : main) {
            if (codecFiles.contains(file.getFileName().toString())) continue;
            for (String line : stripped(file).split("\n", -1)) {
                Matcher m = TOP_LEVEL_TYPE.matcher(line);
                if (m.find() && !m.group(1).contains("private")) bindingTypes.putIfAbsent(m.group(2), rel(root, file));
            }
        }

        Set<String> missing = new TreeSet<>(codecFiles);
        int codec = 0;
        int binding = 0;
        for (Path file : main) {
            if (!codecFiles.contains(file.getFileName().toString())) {
                binding++;
                continue;
            }
            codec++;
            missing.remove(file.getFileName().toString());
            String text = stripped(file);
            if (QUIC_PACKAGE.matcher(text).find()) failures.add(rel(root, file) + ": codec file mentions package com.ditchoom.quic.quiche");
            Set<String> names = new TreeSet<>();
            Matcher id = IDENTIFIER.matcher(text);
            while (id.find()) names.add(id.group());
            for (String n : names) {
                if (quicTypes.containsKey(n)) {
                    failures.add(rel(root, file) + ": codec file names " + n + ", the QUIC type declared in " + quicTypes.get(n)
                        + " (if this is your own type that merely shares the name, rename it)");
                }
                if (bindingTypes.containsKey(n)) {
                    failures.add(rel(root, file) + ": codec file names " + n + ", declared in binding file " + bindingTypes.get(n)
                        + " (move the type into a codec file, or take this file off the list)");
                }
            }
        }
        for (String name : missing) failures.add(MODULE + ": " + name + " is listed as a codec file and does not exist");
        return new Result(codec, binding, quicTypes.size(), failures);
    }

    /** `<module>/src/<set>Main/kotlin` for every source set whose name ends in Main. */
    static List<Path> mainSources(Path root, String module) throws IOException {
        Path src = root.resolve(module).resolve("src");
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(src)) return out;
        try (Stream<Path> sets = Files.list(src)) {
            for (Path set : (Iterable<Path>) sets.filter(p -> p.getFileName().toString().endsWith("Main"))::iterator) {
                Path kotlin = set.resolve("kotlin");
                if (!Files.isDirectory(kotlin)) continue;
                try (Stream<Path> walk = Files.walk(kotlin)) {
                    walk.filter(p -> p.toString().endsWith(".kt")).sorted().forEach(out::add);
                }
            }
        }
        return out;
    }

    static String rel(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    static String stripped(Path file) throws IOException {
        return strip(Files.readString(file));
    }

    /** Blanks comments and string literals, keeping line structure. */
    static String strip(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (s.startsWith("//", i)) {
                while (i < n && s.charAt(i) != '\n') i++;
            } else if (s.startsWith("/*", i)) {
                int depth = 0;
                while (i < n) {
                    if (s.startsWith("/*", i)) { depth++; i += 2; }
                    else if (s.startsWith("*/", i)) { depth--; i += 2; if (depth == 0) break; }
                    else { if (s.charAt(i) == '\n') out.append('\n'); i++; }
                }
            } else if (s.startsWith("\"\"\"", i)) {
                i += 3;
                while (i < n && !s.startsWith("\"\"\"", i)) { if (s.charAt(i) == '\n') out.append('\n'); i++; }
                i += 3;
            } else if (c == '"') {
                i++;
                while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') i += s.charAt(i) == '\\' ? 2 : 1;
                i++;
            } else if (c == '\'' && i + 2 < n && (s.charAt(i + 2) == '\'' || s.charAt(i + 1) == '\\')) {
                i++;
                while (i < n && s.charAt(i) != '\'') i += s.charAt(i) == '\\' ? 2 : 1;
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    // ---- selftest ----

    static final String H3 = MODULE + "/src/commonMain/kotlin/com/ditchoom/http/h3/";
    static final Set<String> LISTED = Set.of("Frame.kt");
    static final String BP = "package com.ditchoom.http.h3\n";

    static void selftest() throws IOException {
        Path root = Files.createTempDirectory("http3-codec-isolation");
        write(root, "quic-quiche/src/commonMain/kotlin/com/ditchoom/quic/quiche/Ids.kt",
            "package com.ditchoom.quic.quiche\nvalue class QuicStreamId(val id: Long)\ninternal class HiddenQuic\n");
        write(root, H3 + "Frame.kt", BP + "// QuicStreamId in a comment\nval s = \"QuicStreamId\"\nclass Mine { val h = HiddenQuic }\n");
        write(root, H3 + "Conn.kt", BP + "import com.ditchoom.quic.quiche.QuicStreamId\nval x = QuicStreamId(1)\nclass Connection\n");
        expect(root, 0, "clean codec file and a binding file using QUIC pass");

        write(root, H3 + "Frame.kt", BP + "import com.ditchoom.quic.quiche.QuicStreamId\n");
        expect(root, 2, "codec import of a QUIC type fails (package and name)");
        write(root, H3 + "Frame.kt", BP + "val id = QuicStreamId(1)\n");
        expect(root, 1, "codec use of a QUIC type name fails");
        write(root, H3 + "Frame.kt", BP + "val id = com.ditchoom.quic.quiche.Other\n");
        expect(root, 1, "codec qualified QUIC name fails");
        write(root, H3 + "Frame.kt", BP + "import com.ditchoom.quic.quiche.QuicStreamId as Q\nval id = Q(1)\n");
        expect(root, 2, "codec import alias of a QUIC type fails (package and name)");
        write(root, H3 + "Frame.kt", BP + "val id = com.ditchoom.quic.quiche.QuicStreamId(1)\n");
        expect(root, 2, "codec fully qualified QUIC type fails (package and name)");
        write(root, H3 + "Frame.kt", BP + "val c = Connection()\n");
        expect(root, 1, "codec use of a type declared in a binding file fails");
        write(root, H3 + "Conn.kt", BP + "private class Hidden\ninternal class Connection\n");
        write(root, H3 + "Frame.kt", BP + "val c = Hidden()\n");
        expect(root, 0, "a private binding type is not a binding type");
        write(root, H3 + "Frame.kt", BP);

        Files.delete(root.resolve(H3 + "Frame.kt"));
        expect(root, 1, "a listed file that does not exist fails");
        write(root, H3 + "Frame.kt", BP);

        write(root, "http3/src/commonTest/kotlin/T.kt", "val id = QuicStreamId(1)\n");
        expect(root, 0, "test source sets are not scanned");
        System.out.println("Http3CodecIsolationCheck selftest: every rule catches its planted violation, clean tree passes");
    }

    static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    static void expect(Path root, int failures, String what) throws IOException {
        List<String> got = run(root, LISTED).failures;
        if (got.size() != failures) {
            System.err.println("selftest FAILED: " + what + ": expected " + failures + " failure(s), got " + got);
            System.exit(1);
        }
    }
}
