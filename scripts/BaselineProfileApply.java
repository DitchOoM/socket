import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Puts a generated baseline profile into AARs that were built without one: the step of its own that lets the AARs be built, validated and
 * staged while the profile (an emulator job) is still being generated.
 *
 *     java scripts/BaselineProfileApply.java --repo <maven repository directory> --bundle <dir> --modules <baseline-profile-modules.txt> [--version <v>] [--delta <dir>]
 *     java scripts/BaselineProfileApply.java --selftest
 *
 * For each artifactId of the module list, the AAR of the repository gets `baseline-prof.txt` from `<bundle>/<artifactId>/baseline-prof.txt`, and
 * nothing else of it changes: every other entry is copied byte for byte (its compressed bytes, its header, its place), the new entry is
 * placed where AGP places it (before META-INF/com/android/build/gradle/aar-metadata.properties, after proguard.txt and the rest) and written as AGP writes one (deflate level 6, the fixed 1980-02-01 time, the
 * same header fields as its neighbours), so the AAR is the file AGP would have built with the profile in its source set. The module
 * metadata (`<artifactId>-<version>.module`) names the AAR with its size and four hashes: they are rewritten to the new bytes, and so is
 * a checksum file (`.md5`, `.sha1`, `.sha256`, `.sha512`) beside the AAR or the module if there is one. An AAR that already has a profile, a
 * module of the list without a profile in the bundle, or a bundle file that is empty is a failure: nothing here guesses.
 *
 * With --delta, the files that changed (each AAR, its module metadata and its checksum files) are also copied to <dir> under the same path
 * relative to the repository: that directory is what a later job lays over a copy of the repository that has the AARs without a profile.
 */
public final class BaselineProfileApply {
    static final String PROFILE = "baseline-prof.txt";
    static final int LOCAL = 0x04034b50;
    static final int CENTRAL = 0x02014b50;
    static final int END = 0x06054b50;

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--selftest")) System.exit(selfTest());
        Path repo = null;
        Path bundle = null;
        Path modules = null;
        String version = null;
        Path delta = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--repo" -> repo = Path.of(args[++i]);
                case "--bundle" -> bundle = Path.of(args[++i]);
                case "--modules" -> modules = Path.of(args[++i]);
                case "--version" -> version = args[++i];
                case "--delta" -> delta = Path.of(args[++i]);
                default -> usage();
            }
        }
        if (repo == null || bundle == null || modules == null) usage();
        List<String> done = new ArrayList<>();
        for (String artifact : artifacts(modules)) {
            Path aar = aarOf(repo, artifact, version);
            if (aar == null) throw new IOException(artifact + ": no AAR under " + repo + " to put the profile into");
            Path profile = bundle.resolve(artifact).resolve(PROFILE);
            if (!Files.isRegularFile(profile)) throw new IOException(artifact + ": no profile in the bundle (" + profile + ")");
            byte[] content = Files.readAllBytes(profile);
            if (content.length == 0) throw new IOException(artifact + ": the profile is empty (" + profile + ")");
            List<Path> changed = apply(aar, content);
            if (delta != null) {
                for (Path file : changed) {
                    Path to = delta.resolve(repo.relativize(file));
                    Files.createDirectories(to.getParent());
                    Files.copy(file, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            done.add(artifact);
            System.out.println("BaselineProfileApply: " + artifact + " <- " + content.length + " bytes of profile");
        }
        System.out.println("BaselineProfileApply: " + done.size() + " AARs now carry their profile");
    }

    static void usage() {
        System.err.println("usage: BaselineProfileApply --repo <dir> --bundle <dir> --modules <baseline-profile-modules.txt> [--version <v>] [--delta <dir>] | --selftest");
        System.exit(2);
    }

    static List<String> artifacts(Path modules) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(modules)) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] cols = t.split("\\s+");
            if (cols.length < 2) throw new IOException(modules + ": a line is `<gradle path> <artifactId>`, got: " + line);
            out.add(cols[1]);
        }
        if (out.isEmpty()) throw new IOException(modules + " names no module");
        return out;
    }

    static Path aarOf(Path repo, String artifact, String version) throws IOException {
        Path dir = repo.resolve("com/ditchoom").resolve(artifact);
        if (!Files.isDirectory(dir)) return null;
        if (version != null) {
            Path p = dir.resolve(version).resolve(artifact + "-" + version + ".aar");
            return Files.isRegularFile(p) ? p : null;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .map(v -> v.resolve(artifact + "-" + v.getFileName() + ".aar"))
                    .filter(Files::isRegularFile)
                    .findFirst()
                    .orElse(null);
        }
    }

    // ── one AAR ───────────────────────────────────────────────────────────────────────────────────────────────────────

    /** One entry of the central directory, and its local part (header, data, descriptor) exactly as the file has it. */
    record Part(String name, byte[] central, byte[] local, int localOffset) {}

    /** Writes the profile into [aar] and what names the AAR's bytes; answers every file it wrote. */
    static List<Path> apply(Path aar, byte[] profile) throws IOException {
        List<Path> changed = new ArrayList<>();
        changed.add(aar);
        byte[] before = Files.readAllBytes(aar);
        byte[] after = withProfile(before, profile);
        Files.write(aar, after);
        String fileName = aar.getFileName().toString();
        Path module = aar.resolveSibling(fileName.substring(0, fileName.length() - ".aar".length()) + ".module");
        if (Files.isRegularFile(module)) {
            Files.writeString(module, withHashes(Files.readString(module), fileName, after), StandardCharsets.UTF_8);
            changed.add(module);
        }
        for (Path file : List.of(aar, module)) {
            for (String[] sum : new String[][] {{"md5", "MD5"}, {"sha1", "SHA-1"}, {"sha256", "SHA-256"}, {"sha512", "SHA-512"}}) {
                Path side = file.resolveSibling(file.getFileName() + "." + sum[0]);
                if (Files.isRegularFile(side)) {
                    Files.writeString(side, hex(sum[1], Files.readAllBytes(file)), StandardCharsets.UTF_8);
                    changed.add(side);
                }
            }
        }
        return changed;
    }

    static byte[] withProfile(byte[] zip, byte[] profile) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int eocd = -1;
        for (int i = zip.length - 22; i >= Math.max(0, zip.length - 22 - 65535); i--) {
            if (b.getInt(i) == END) { eocd = i; break; }
        }
        if (eocd < 0) throw new IOException("not a zip: no end of central directory");
        int count = b.getShort(eocd + 10) & 0xFFFF;
        int cdSize = b.getInt(eocd + 12);
        int cdOffset = b.getInt(eocd + 16);
        int commentLen = b.getShort(eocd + 20) & 0xFFFF;
        byte[] comment = java.util.Arrays.copyOfRange(zip, eocd + 22, eocd + 22 + commentLen);
        if (count == 0xFFFF || cdOffset == -1) throw new IOException("zip64 is not read here");

        List<Part> parts = new ArrayList<>();
        int[] localOffsets = new int[count];
        int pos = cdOffset;
        List<int[]> spans = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (b.getInt(pos) != CENTRAL) throw new IOException("central directory entry " + i + " is damaged");
            int nameLen = b.getShort(pos + 28) & 0xFFFF;
            int extraLen = b.getShort(pos + 30) & 0xFFFF;
            int cmtLen = b.getShort(pos + 32) & 0xFFFF;
            localOffsets[i] = b.getInt(pos + 42);
            int len = 46 + nameLen + extraLen + cmtLen;
            spans.add(new int[] {pos, len});
            pos += len;
        }
        if (pos != cdOffset + cdSize) throw new IOException("central directory size does not add up");
        Integer[] order = new Integer[count];
        for (int i = 0; i < count; i++) order[i] = i;
        java.util.Arrays.sort(order, Comparator.comparingInt(i -> localOffsets[i]));
        byte[][] locals = new byte[count][];
        for (int k = 0; k < count; k++) {
            int i = order[k];
            int end = k + 1 < count ? localOffsets[order[k + 1]] : cdOffset;
            locals[i] = java.util.Arrays.copyOfRange(zip, localOffsets[i], end);
        }
        int jar = -1;
        for (int i = 0; i < count; i++) {
            int[] s = spans.get(i);
            int nameLen = b.getShort(s[0] + 28) & 0xFFFF;
            String name = new String(zip, s[0] + 46, nameLen, StandardCharsets.UTF_8);
            parts.add(new Part(name, java.util.Arrays.copyOfRange(zip, s[0], s[0] + s[1]), locals[i], localOffsets[i]));
            if (name.equals(PROFILE)) throw new IOException("the AAR already has a " + PROFILE + ": it was built with a profile, and this would replace it");
            if (name.equals("classes.jar")) jar = i;
        }
        if (jar < 0) throw new IOException("the AAR has no classes.jar");

        // The new entry copies its neighbour's header fields (version, flags, time, attributes): it is written as AGP writes every entry.
        Part template = parts.get(jar);
        ByteBuffer t = ByteBuffer.wrap(template.central).order(ByteOrder.LITTLE_ENDIAN);
        byte[] name = PROFILE.getBytes(StandardCharsets.UTF_8);
        Deflater deflater = new Deflater(6, true);
        deflater.setInput(profile);
        deflater.finish();
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!deflater.finished()) packed.write(buf, 0, deflater.deflate(buf));
        deflater.end();
        CRC32 crc = new CRC32();
        crc.update(profile);

        ByteBuffer loc = ByteBuffer.allocate(30 + name.length + packed.size()).order(ByteOrder.LITTLE_ENDIAN);
        loc.putInt(LOCAL);
        loc.putShort(t.getShort(6)); // version needed
        loc.putShort(t.getShort(8)); // flags (UTF-8 names, no data descriptor)
        loc.putShort((short) ZipEntry.DEFLATED);
        loc.putShort(t.getShort(12)); // time
        loc.putShort(t.getShort(14)); // date
        loc.putInt((int) crc.getValue());
        loc.putInt(packed.size());
        loc.putInt(profile.length);
        loc.putShort((short) name.length);
        loc.putShort((short) 0);
        loc.put(name);
        loc.put(packed.toByteArray());

        ByteBuffer cen = ByteBuffer.allocate(46 + name.length).order(ByteOrder.LITTLE_ENDIAN);
        cen.put(template.central, 0, 46);
        cen.putInt(0, CENTRAL);
        cen.putShort(10, (short) ZipEntry.DEFLATED);
        cen.putInt(16, (int) crc.getValue());
        cen.putInt(20, packed.size());
        cen.putInt(24, profile.length);
        cen.putShort(28, (short) name.length);
        cen.putShort(30, (short) 0);
        cen.putShort(32, (short) 0);
        cen.position(46);
        cen.put(name);
        Part added = new Part(PROFILE, cen.array(), loc.array(), -1);
        // AGP writes it after the entries a library has (proguard.txt, lint.jar, assets, ...) and right before the AAR's own metadata.
        int at = jar + 1;
        for (int i = 0; i < parts.size(); i++) if (parts.get(i).name.equals("META-INF/com/android/build/gradle/aar-metadata.properties")) at = i;
        parts.add(at, added);

        ByteArrayOutputStream out = new ByteArrayOutputStream(zip.length + loc.capacity() + cen.capacity());
        int[] newOffsets = new int[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            newOffsets[i] = out.size();
            out.write(parts.get(i).local());
        }
        int newCd = out.size();
        for (int i = 0; i < parts.size(); i++) {
            byte[] c = parts.get(i).central().clone();
            ByteBuffer.wrap(c).order(ByteOrder.LITTLE_ENDIAN).putInt(42, newOffsets[i]);
            out.write(c);
        }
        int cdLen = out.size() - newCd;
        ByteBuffer end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        end.putInt(END);
        end.putShort((short) 0);
        end.putShort((short) 0);
        end.putShort((short) parts.size());
        end.putShort((short) parts.size());
        end.putInt(cdLen);
        end.putInt(newCd);
        end.putShort((short) comment.length);
        out.write(end.array());
        out.write(comment);
        return out.toByteArray();
    }

    // ── the module metadata ───────────────────────────────────────────────────────────────────────────────────────────

    /** [json] with the size and the four hashes of every file object that names [fileName] set to those of [bytes]. */
    static String withHashes(String json, String fileName, byte[] bytes) {
        String needle = "\"url\": \"" + fileName + "\"";
        StringBuilder out = new StringBuilder();
        int from = 0;
        int changed = 0;
        while (true) {
            int at = json.indexOf(needle, from);
            if (at < 0) break;
            int open = json.lastIndexOf('{', at);
            int close = json.indexOf('}', at);
            String object = json.substring(open, close + 1);
            object = replace(object, "size", Long.toString(bytes.length), false);
            object = replace(object, "sha512", hex("SHA-512", bytes), true);
            object = replace(object, "sha256", hex("SHA-256", bytes), true);
            object = replace(object, "sha1", hex("SHA-1", bytes), true);
            object = replace(object, "md5", hex("MD5", bytes), true);
            out.append(json, from, open).append(object);
            from = close + 1;
            changed++;
        }
        if (changed == 0) throw new IllegalStateException("the module metadata names no file " + fileName);
        return out.append(json.substring(from)).toString();
    }

    static String replace(String object, String key, String value, boolean quoted) {
        Pattern p = Pattern.compile("(\"" + key + "\":\\s*)" + (quoted ? "\"[0-9a-fA-F]+\"" : "[0-9]+"));
        Matcher m = p.matcher(object);
        if (!m.find()) throw new IllegalStateException("a file object without " + key + ": " + object);
        return m.replaceFirst(Matcher.quoteReplacement(m.group(1) + (quoted ? "\"" + value + "\"" : value)));
    }

    static String hex(String algorithm, byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── self-test ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** An AAR written like AGP's: no descriptors, UTF-8 flag, a fixed time, deflate level 6, unix attributes. */
    static byte[] agpLike(String[] names, byte[][] contents) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<byte[]> centrals = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            byte[] name = names[i].getBytes(StandardCharsets.UTF_8);
            Deflater d = new Deflater(6, true);
            d.setInput(contents[i]);
            d.finish();
            ByteArrayOutputStream packed = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!d.finished()) packed.write(buf, 0, d.deflate(buf));
            CRC32 crc = new CRC32();
            crc.update(contents[i]);
            ByteBuffer l = ByteBuffer.allocate(30 + name.length + packed.size()).order(ByteOrder.LITTLE_ENDIAN);
            l.putInt(LOCAL).putShort((short) 20).putShort((short) 2048).putShort((short) 8).putShort((short) 0).putShort((short) 0x0021);
            l.putInt((int) crc.getValue()).putInt(packed.size()).putInt(contents[i].length).putShort((short) name.length).putShort((short) 0);
            l.put(name).put(packed.toByteArray());
            ByteBuffer c = ByteBuffer.allocate(46 + name.length).order(ByteOrder.LITTLE_ENDIAN);
            c.putInt(CENTRAL).putShort((short) 0x031e).putShort((short) 20).putShort((short) 2048).putShort((short) 8).putShort((short) 0).putShort((short) 0x0021);
            c.putInt((int) crc.getValue()).putInt(packed.size()).putInt(contents[i].length).putShort((short) name.length).putShort((short) 0).putShort((short) 0);
            c.putShort((short) 0).putShort((short) 0).putInt(0x81A40000).putInt(out.size());
            c.put(name);
            centrals.add(c.array());
            out.write(l.array());
        }
        int cd = out.size();
        for (byte[] c : centrals) out.write(c);
        ByteBuffer e = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        e.putInt(END).putShort((short) 0).putShort((short) 0).putShort((short) names.length).putShort((short) names.length);
        e.putInt(out.size() - cd).putInt(cd).putShort((short) 0);
        out.write(e.array());
        return out.toByteArray();
    }

    static int selfTest() throws IOException {
        int failures = 0;
        Path dir = Files.createTempDirectory("baseline-profile-apply");
        try {
            String[] names = {"R.txt", "AndroidManifest.xml", "classes.jar", "proguard.txt", "META-INF/com/android/build/gradle/aar-metadata.properties"};
            byte[][] contents = {new byte[0], "<manifest/>".getBytes(), "classes".repeat(300).getBytes(), "-keep class x\n".getBytes(), "minCompileSdk=36\n".getBytes()};
            byte[] profile = "# header\nLcom/x/Io;\nHSPLcom/x/Io;->run()V\n".getBytes();
            Path aar = dir.resolve("com/ditchoom/io-android/1/io-android-1.aar");
            Files.createDirectories(aar.getParent());
            Files.write(aar, agpLike(names, contents));
            Path module = aar.resolveSibling("io-android-1.module");
            Files.writeString(module,
                "{\n  \"variants\": [\n    {\n      \"name\": \"releaseApiElements-published\",\n      \"files\": [\n        {\n          \"name\": \"io-release.aar\",\n"
                + "          \"url\": \"io-android-1.aar\",\n          \"size\": 1,\n          \"sha512\": \"aa\",\n          \"sha256\": \"bb\",\n          \"sha1\": \"cc\",\n          \"md5\": \"dd\"\n        }\n      ]\n    },\n"
                + "    {\n      \"name\": \"releaseRuntimeElements-published\",\n      \"files\": [\n        {\n          \"name\": \"io-release.aar\",\n"
                + "          \"url\": \"io-android-1.aar\",\n          \"size\": 1,\n          \"sha512\": \"aa\",\n          \"sha256\": \"bb\",\n          \"sha1\": \"cc\",\n          \"md5\": \"dd\"\n        }\n      ]\n    }\n  ]\n}\n");
            Path sidecar = aar.resolveSibling("io-android-1.aar.sha1");
            Files.writeString(sidecar, "stale");
            Path bundle = dir.resolve("bundle/io-android");
            Files.createDirectories(bundle);
            Files.write(bundle.resolve(PROFILE), profile);
            Path modules = dir.resolve("modules.txt");
            Files.writeString(modules, "# c\n:io\tio-android\n");

            byte[] original = Files.readAllBytes(aar);
            apply(aar, profile);
            byte[] now = Files.readAllBytes(aar);

            // What the file now is: every old entry as it was, and the profile in its place with its content.
            try (ZipFile z = new ZipFile(aar.toFile())) {
                List<String> seen = new ArrayList<>();
                z.stream().forEach(e -> seen.add(e.getName()));
                if (!seen.equals(List.of("R.txt", "AndroidManifest.xml", "classes.jar", "proguard.txt", PROFILE, names[4]))) { System.err.println("selftest: order is " + seen); failures++; }
                if (!java.util.Arrays.equals(z.getInputStream(z.getEntry(PROFILE)).readAllBytes(), profile)) { System.err.println("selftest: the profile's content"); failures++; }
                for (int i = 0; i < names.length; i++) {
                    if (!java.util.Arrays.equals(z.getInputStream(z.getEntry(names[i])).readAllBytes(), contents[i])) { System.err.println("selftest: " + names[i] + " changed"); failures++; }
                }
            }
            // Byte for byte: the file AGP-like code writes with the profile in its place is the file this made.
            String[] withNames = {names[0], names[1], names[2], names[3], PROFILE, names[4]};
            byte[][] withContents = {contents[0], contents[1], contents[2], contents[3], profile, contents[4]};
            if (!java.util.Arrays.equals(now, agpLike(withNames, withContents))) { System.err.println("selftest: the AAR is not the file a build with the profile writes"); failures++; }
            // And the other entries' bytes are the original's, in order: the old file is a prefix of the new local parts up to the profile.
            if (!startsWith(now, java.util.Arrays.copyOf(original, 30 + "R.txt".length() + 2))) { System.err.println("selftest: the first entry's bytes moved"); failures++; }

            String json = Files.readString(module);
            String sha = hex("SHA-256", now);
            if (json.split("\"sha256\": \"" + sha + "\"", -1).length != 3 || !json.contains("\"size\": " + now.length) || json.contains("\"aa\"")) { System.err.println("selftest: the module metadata keeps the old hashes: " + json); failures++; }
            if (!Files.readString(sidecar).equals(hex("SHA-1", now))) { System.err.println("selftest: the checksum file was not rewritten"); failures++; }

            // Twice is refused: the second profile would replace the first without a word.
            try { apply(aar, profile); System.err.println("selftest: an AAR with a profile was changed"); failures++; } catch (IOException expected) { /* refused */ }
            // Reproducible: the same inputs, the same bytes.
            Path other = dir.resolve("again.aar");
            Files.write(other, original);
            Files.write(other, withProfile(original, profile));
            if (!java.util.Arrays.equals(Files.readAllBytes(other), now)) { System.err.println("selftest: two runs gave different bytes"); failures++; }
        } finally {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        if (failures == 0) System.out.println("BaselineProfileApply selftest ok");
        return failures == 0 ? 0 : 1;
    }

    static boolean startsWith(byte[] whole, byte[] prefix) {
        if (whole.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (whole[i] != prefix[i]) return false;
        return true;
    }
}
