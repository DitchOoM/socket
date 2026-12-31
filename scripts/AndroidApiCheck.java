import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Fails when compiled classes reference a java.* or javax.* class, method or field that an Android platform's
 * android.jar does not declare. The run-to-completion QUIC core is shared by the JVM and Android; a JDK 9+ API it
 * calls links on the JVM and throws NoSuchMethodError on an older Android runtime, so the check resolves every
 * constant-pool reference against the minSdk android.jar by exact name and descriptor, the way the runtime links.
 *
 *     java scripts/AndroidApiCheck.java <android.jar> <classes dir> [<classes dir>...]
 *     java scripts/AndroidApiCheck.java <android.jar> --published <Maven repository or .aar>...
 *     java scripts/AndroidApiCheck.java --selftest <android.jar>
 *
 * With --published it reads the classes of every .aar in the repository, which is what an app gets: a class shared by
 * the JVM and Android that names a JDK-only one compiles for both and throws a NoClassDefFoundError, a
 * NoSuchFieldError or a NoSuchMethodError on the device. The root build's checkAndroidApi task runs it on the .aar files it builds.
 *
 * A reference that older Android never reaches is accepted by class and member, with what keeps it away: a guard that the check looks
 * for in the compiled code, so that a guard somebody removes is red. Needs a JDK 25 (the class file API).
 *
 * Otherwise only the classes under the given directories are scanned, so the argument names the production classes of the
 * core, not their tests. Scanning no class at all is a failure: a scan that matched nothing must not look clean.
 */
public class AndroidApiCheck {
    /** What an android.jar class declares: its supertypes and its public and protected members. */
    record ApiClass(String superName, List<String> interfaces, Set<String> methods, Set<String> fields) {}

    /** A reference a scanned class makes: [owner] declares (or inherits) [name] with [descriptor]. */
    record Reference(String owner, String name, String descriptor, boolean isClassOnly) {
        String text() {
            return isClassOnly ? owner : owner + "." + name + descriptor;
        }
    }

    static final Map<String, ApiClass> API = new HashMap<>();

    /** Linked by D8's desugaring of invokedynamic, so the runtime never resolves them. */
    static final Set<String> DESUGARED = Set.of("java/lang/invoke/LambdaMetafactory", "java/lang/invoke/StringConcatFactory");

    /** A class that may name members starting with [member] although the android.jar has none: [why], kept true by [guard]. */
    record Accepted(String user, String member, Guard guard, String why) {}

    /** What keeps older Android away from an accepted reference. */
    sealed interface Guard {
        /** Nothing the check can see: a person looked. */
        record Reviewed() implements Guard {}

        /** Every use of the member lies in a try that catches [error], which the older runtime throws there. */
        record Catches(String error) implements Guard {}

        /** The class is an object, and every read of its instance outside it is in [reader] (class.method), right after the instructions [after]. */
        record ObjectReadOnlyAfter(String reader, List<String> after) implements Guard {}
    }

    /** SDK_INT is 29 or more, or the call was tried and is there. */
    static final Guard PUBLIC_ALPN = new Guard.ObjectReadOnlyAfter("com/ditchoom/tcp/EngineAlpn_androidKt.alpnOfThisRuntime",
        List.of("android/os/Build$VERSION.SDK_INT", "29", "IF_ICMPGE", "com/ditchoom/tcp/EngineAlpn_androidKt.hasPublicAlpn", "IFEQ"));

    /** By class and member, never a class as a whole. One that no published class needs any more fails the check too. */
    static final List<Accepted> ACCEPTED = List.of(
        new Accepted("com/ditchoom/io/loop/ConsumerScan", "java/nio/channels/Selector.select", new Guard.Reviewed(),
            "made only where a look at the runtime found these methods (API 33); older Android scans the selected keys"),
        new Accepted("com/ditchoom/tcp/EngineAlpn$Standard",
            "javax/net/ssl/SSLParameters.setApplicationProtocols([Ljava/lang/String;)V", PUBLIC_ALPN,
            "chosen from API 29 on; API 28 takes EngineAlpn.Hidden or Absent"),
        new Accepted("com/ditchoom/tcp/EngineAlpn$Standard",
            "javax/net/ssl/SSLEngine.getApplicationProtocol()Ljava/lang/String;", PUBLIC_ALPN,
            "chosen from API 29 on; API 28 takes EngineAlpn.Hidden or Absent"),
        new Accepted("com/ditchoom/tcp/EngineAlpn_androidKt",
            "javax/net/ssl/SSLParameters.getApplicationProtocols()[Ljava/lang/String;", new Guard.Catches("java/lang/NoSuchMethodError"),
            "the look at the runtime itself: API 28 throws and is answered no"),
        new Accepted("com/ditchoom/websocket/Staging", "java/util/zip/Deflater.setInput(Ljava/nio/ByteBuffer;)V", new Guard.Catches("java/lang/NoSuchMethodError"),
            "zlib on ByteBuffers came with API 35; older Android throws, and the arrays are used from then on"),
        new Accepted("com/ditchoom/websocket/Staging", "java/util/zip/Deflater.deflate(Ljava/nio/ByteBuffer;I)I", new Guard.Catches("java/lang/NoSuchMethodError"),
            "zlib on ByteBuffers came with API 35; older Android throws, and the arrays are used from then on"),
        new Accepted("com/ditchoom/websocket/Staging", "java/util/zip/Inflater.setInput(Ljava/nio/ByteBuffer;)V", new Guard.Catches("java/lang/NoSuchMethodError"),
            "zlib on ByteBuffers came with API 35; older Android throws, and the arrays are used from then on"),
        new Accepted("com/ditchoom/websocket/Staging", "java/util/zip/Inflater.inflate(Ljava/nio/ByteBuffer;)I", new Guard.Catches("java/lang/NoSuchMethodError"),
            "zlib on ByteBuffers came with API 35; older Android throws, and the arrays are used from then on"));

    /** The bytes of every scanned class, for the guards. */
    static final Map<String, byte[]> SCANNED = new TreeMap<>();

    /** The entries of [ACCEPTED] that this run needed. */
    static final Set<Accepted> USED = new HashSet<>();

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--selftest")) {
            System.exit(selftest(Paths.get(args[1])));
        }
        if (args.length < 2) {
            System.err.println("usage: AndroidApiCheck <android.jar> <classes dir or .aar>... | <android.jar> --published <repository> | --selftest <android.jar>");
            System.exit(2);
        }
        loadApi(Paths.get(args[0]));
        List<Path> roots = new ArrayList<>();
        boolean published = args[1].equals("--published");
        if (published) {
            for (int i = 2; i < args.length; i++) roots.addAll(archivesUnder(Paths.get(args[i]))); // a file is its own only entry
        } else {
            for (int i = 1; i < args.length; i++) roots.add(Paths.get(args[i]));
        }
        Map<String, Set<String>> missing = new TreeMap<>();
        int scanned = scan(roots, missing);
        if (scanned == 0) {
            System.err.println("AndroidApiCheck: no class found under " + roots);
            System.exit(1);
        }
        if (!missing.isEmpty()) {
            System.err.println("AndroidApiCheck: " + missing.size() + " JDK reference(s) absent from " + args[0] + ":");
            missing.forEach((reference, users) -> System.err.println("  " + reference + "  <-  " + users));
            System.exit(1);
        }
        List<String> open = brokenGuards(USED);
        if (!open.isEmpty()) {
            open.forEach(o -> System.err.println("AndroidApiCheck: " + o));
            System.exit(1);
        }
        for (Accepted a : ACCEPTED) {
            if (USED.contains(a)) {
                System.out.println("accepted: " + a.user + " names " + a.member + "...: " + a.why);
            } else if (published) {
                System.err.println("AndroidApiCheck: nothing needs the accepted entry " + a.user + " -> " + a.member + " any more; remove it");
                System.exit(1);
            }
        }
        System.out.println("AndroidApiCheck: " + scanned + " classes of " + roots.size() + " places, every other java.*/javax.* reference is in " + args[0]);
    }

    static int selftest(Path androidJar) throws Exception {
        loadApi(androidJar);
        Path work = Files.createTempDirectory("android-api-selftest");
        Path src = work.resolve("Planted.java");
        Files.writeString(src,
            "public class Planted {\n"
                + "  static Object absent() { return java.nio.file.Path.of(\"/proc/net/udp\"); }\n"
                + "  static Object present() { return java.nio.file.Paths.get(\"/proc/net/udp\"); }\n"
                + "}\n");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler.run(null, null, null, "--release", "21", "-d", work.toString(), src.toString()) != 0) return 1;
        Map<String, Set<String>> missing = new TreeMap<>();
        scan(List.of(work), missing);
        boolean flagsPathOf = missing.keySet().stream().anyMatch(r -> r.startsWith("java/nio/file/Path.of("));
        boolean flagsPathsGet = missing.keySet().stream().anyMatch(r -> r.contains("Paths.get"));
        if (!flagsPathOf || flagsPathsGet) {
            System.err.println("AndroidApiCheck selftest FAILED: Path.of flagged=" + flagsPathOf
                + ", Paths.get flagged=" + flagsPathsGet + ", all=" + missing.keySet());
            return 1;
        }
        for (GuardCase c : GUARD_CASES) {
            SCANNED.clear();
            Path dir = Files.createTempDirectory("android-api-selftest");
            Path file = Files.writeString(dir.resolve("Chooser.java"), GUARDED_SOURCE.formatted(c.choose, c.look));
            if (compiler.run(null, null, null, "--release", "21", "-d", dir.toString(), file.toString()) != 0) return 1;
            scan(List.of(dir), new TreeMap<>());
            List<String> broken = brokenGuards(List.of(
                new Accepted("New", "java/nio/file/Path.of", new Guard.ObjectReadOnlyAfter("Chooser.choose",
                    List.of("Chooser.sdk", "29", "IF_ICMPGE", "Chooser.look", "IFEQ")), "planted"),
                new Accepted("Chooser", "java/nio/file/Path.of", new Guard.Catches("java/lang/NoSuchMethodError"), "planted")));
            if (broken.size() != c.broken) {
                System.err.println("AndroidApiCheck selftest FAILED: " + c.name + ": expected " + c.broken + " broken guard(s), got " + broken);
                return 1;
            }
        }
        System.out.println("AndroidApiCheck selftest ok: planted Path.of is caught, Paths.get is not, " + GUARD_CASES.size() + " guard cases");
        return 0;
    }

    /** A program with the two guards, as [choose] and [look] have them: how many the check must call gone. */
    record GuardCase(String name, String choose, String look, int broken) {}

    static final String GUARDED_SOURCE = """
        class New { static final New INSTANCE = new New(); Object path() { return java.nio.file.Path.of("x"); } }
        class Chooser {
            static int sdk;
            static Object choose() { %s }
            static boolean look() { %s }
        }
        """;

    static final List<GuardCase> GUARD_CASES = List.of(
        new GuardCase("both guards", "return sdk >= 29 || look() ? New.INSTANCE : null;",
            "try { return java.nio.file.Path.of(\"x\") != null; } catch (NoSuchMethodError e) { return false; }", 0),
        new GuardCase("no version check", "return New.INSTANCE;",
            "try { return java.nio.file.Path.of(\"x\") != null; } catch (NoSuchMethodError e) { return false; }", 1),
        new GuardCase("a lower version", "return sdk >= 28 || look() ? New.INSTANCE : null;",
            "try { return java.nio.file.Path.of(\"x\") != null; } catch (NoSuchMethodError e) { return false; }", 1),
        new GuardCase("a second reader", "return sdk >= 29 || look() ? New.INSTANCE : New.INSTANCE;",
            "try { return java.nio.file.Path.of(\"x\") != null; } catch (NoSuchMethodError e) { return false; }", 1),
        new GuardCase("no catch", "return sdk >= 29 || look() ? New.INSTANCE : null;", "return java.nio.file.Path.of(\"x\") != null;", 1),
        new GuardCase("a call before the try", "return sdk >= 29 || look() ? New.INSTANCE : null;",
            "java.nio.file.Path.of(\"x\"); try { return java.nio.file.Path.of(\"x\") != null; } catch (NoSuchMethodError e) { return false; }", 1));

    static boolean isJdk(String owner) {
        return owner.startsWith("java/") || owner.startsWith("javax/") || isJdkOnly(owner);
    }

    /** Packages of the JDK that no android.jar declares: a reference to one never resolves there. */
    static boolean isJdkOnly(String owner) {
        return owner.startsWith("com/sun/") || owner.startsWith("sun/") || owner.startsWith("jdk/");
    }

    static int scan(List<Path> roots, Map<String, Set<String>> missing) throws IOException {
        int scanned = 0;
        for (Path root : roots) {
            if (root.toString().endsWith(".aar")) {
                scanned += scanAar(root, missing);
                continue;
            }
            List<Path> classes;
            try (Stream<Path> walk = Files.walk(root)) {
                classes = walk.filter(p -> p.toString().endsWith(".class")).toList();
            }
            for (Path file : classes) {
                scanned++;
                check(Files.readAllBytes(file), missing);
            }
        }
        return scanned;
    }

    /** The classes an app gets from a published library: every one in the archive's classes.jar. */
    static int scanAar(Path aar, Map<String, Set<String>> missing) throws IOException {
        int scanned = 0;
        try (ZipFile zip = new ZipFile(aar.toFile())) {
            ZipEntry jar = zip.getEntry("classes.jar");
            if (jar == null) throw new IOException("no classes.jar in " + aar);
            try (ZipInputStream classes = new ZipInputStream(zip.getInputStream(jar))) {
                for (ZipEntry e = classes.getNextEntry(); e != null; e = classes.getNextEntry()) {
                    if (!e.getName().endsWith(".class")) continue;
                    scanned++;
                    check(classes.readAllBytes(), missing);
                }
            }
        }
        return scanned;
    }

    static void check(byte[] bytes, Map<String, Set<String>> missing) throws IOException {
        ClassFile cf = ClassFile.read(new ByteArrayInputStream(bytes));
        SCANNED.put(cf.name, bytes);
        for (Reference ref : cf.references) {
            if (!isJdk(ref.owner) || DESUGARED.contains(ref.owner)) continue;
            if (!resolves(ref) && !accepted(cf.name, ref.text())) {
                missing.computeIfAbsent(ref.text(), k -> new TreeSet<>()).add(cf.name);
            }
        }
    }

    static boolean accepted(String user, String reference) {
        boolean found = false;
        for (Accepted a : ACCEPTED) {
            if (a.user.equals(user) && reference.startsWith(a.member)) {
                USED.add(a);
                found = true;
            }
        }
        return found;
    }

    /** What is wrong with the guards of [accepted], one line each. */
    static List<String> brokenGuards(Iterable<Accepted> accepted) {
        List<String> broken = new ArrayList<>();
        for (Accepted a : accepted) {
            String what = a.user + " -> " + a.member + " is accepted because of a guard that is gone: ";
            switch (a.guard) {
                case Guard.Reviewed() -> {}
                case Guard.Catches(String error) -> {
                    for (Step use : steps(a.user)) {
                        if (use.text.startsWith(a.member) && !use.caught.contains(error)) {
                            broken.add(what + use.method + " uses it outside a try that catches " + error);
                        }
                    }
                }
                case Guard.ObjectReadOnlyAfter(String reader, List<String> after) -> {
                    int reads = 0;
                    for (String type : SCANNED.keySet()) {
                        if (type.equals(a.user)) continue;
                        List<Step> steps = steps(type);
                        for (int i = 0; i < steps.size(); i++) {
                            Step read = steps.get(i);
                            if (!read.text.equals(a.user + ".INSTANCE")) continue;
                            reads++;
                            List<String> before = new ArrayList<>();
                            for (int k = Math.max(0, i - after.size()); k < i; k++) if (steps.get(k).method.equals(read.method)) before.add(steps.get(k).text);
                            if (!read.method.equals(reader) || !before.equals(after)) {
                                broken.add(what + read.method + " reads the object after " + before + ", not in " + reader + " after " + after);
                            }
                        }
                    }
                    if (reads == 0) broken.add(what + "no scanned class reads the object, so nothing shows the guard");
                }
            }
        }
        return broken;
    }

    /** One instruction of [method] (class.name): the member it names (a method with its descriptor when the JDK declares it), its constant, or its opcode. */
    record Step(String method, String text, Set<String> caught) {}

    static List<Step> steps(String type) {
        List<Step> steps = new ArrayList<>();
        for (MethodModel method : java.lang.classfile.ClassFile.of().parse(SCANNED.get(type)).methods()) {
            CodeAttribute code = method.findAttribute(Attributes.code()).orElse(null);
            if (code == null) continue;
            int at = 0;
            for (CodeElement element : code) {
                if (!(element instanceof Instruction i)) continue;
                String text = switch (i) {
                    case FieldInstruction f -> f.owner().asInternalName() + "." + f.name().stringValue();
                    case InvokeInstruction v -> {
                        String owner = v.owner().asInternalName();
                        yield owner + "." + v.name().stringValue() + (isJdk(owner) ? v.type().stringValue() : "");
                    }
                    case ConstantInstruction c -> String.valueOf(c.constantValue());
                    default -> i.opcode().name();
                };
                Set<String> caught = new HashSet<>();
                for (var handler : code.exceptionHandlers()) {
                    if (at >= code.labelToBci(handler.tryStart()) && at < code.labelToBci(handler.tryEnd())) {
                        handler.catchType().ifPresent(c -> caught.add(c.asInternalName()));
                    }
                }
                steps.add(new Step(type + "." + method.methodName().stringValue(), text, caught));
                at += i.sizeInBytes();
            }
        }
        return steps;
    }

    /** Every release archive of a Maven repository, the Android form of every module in it. */
    static List<Path> archivesUnder(Path repository) throws IOException {
        try (Stream<Path> walk = Files.walk(repository)) {
            return walk.filter(p -> p.toString().endsWith(".aar")).sorted().toList();
        }
    }

    static boolean resolves(Reference ref) {
        if (!API.containsKey(ref.owner)) return false;
        if (ref.isClassOnly) return true;
        boolean isField = !ref.descriptor.startsWith("(");
        String member = ref.name + ref.descriptor;
        return declares(ref.owner, member, isField, new HashSet<>())
            || (!isField && declares("java/lang/Object", member, false, new HashSet<>()));
    }

    static boolean declares(String type, String member, boolean isField, Set<String> seen) {
        ApiClass c = API.get(type);
        if (c == null || !seen.add(type)) return false;
        if ((isField ? c.fields : c.methods).contains(member)) return true;
        if (c.superName != null && declares(c.superName, member, isField, seen)) return true;
        for (String i : c.interfaces) if (declares(i, member, isField, seen)) return true;
        return false;
    }

    static void loadApi(Path androidJar) throws IOException {
        try (ZipFile zip = new ZipFile(androidJar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String n = e.getName();
                if (!n.endsWith(".class") || !isJdk(n)) continue;
                try (InputStream in = zip.getInputStream(e)) {
                    ClassFile cf = ClassFile.read(in);
                    API.put(cf.name, new ApiClass(cf.superName, cf.interfaces, cf.methods, cf.fields));
                }
            }
        }
        if (API.isEmpty()) throw new IOException("no java.* class in " + androidJar);
    }

    /** The parts of a class file the check needs: its declared members and every member reference in its pool. */
    static final class ClassFile {
        String name;
        String superName;
        final List<String> interfaces = new ArrayList<>();
        final Set<String> methods = new HashSet<>();
        final Set<String> fields = new HashSet<>();
        final List<Reference> references = new ArrayList<>();

        static ClassFile read(InputStream raw) throws IOException {
            DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(raw));
            if (in.readInt() != 0xCAFEBABE) throw new IOException("not a class file");
            in.readUnsignedShort();
            in.readUnsignedShort();
            int count = in.readUnsignedShort();
            int[] tag = new int[count];
            Object[] value = new Object[count];
            int[] a = new int[count];
            int[] b = new int[count];
            for (int i = 1; i < count; i++) {
                int t = in.readUnsignedByte();
                tag[i] = t;
                switch (t) {
                    case 1 -> value[i] = in.readUTF();
                    case 3, 4 -> in.readInt();
                    case 5, 6 -> {
                        in.readLong();
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> a[i] = in.readUnsignedShort();
                    case 9, 10, 11, 12, 17, 18 -> {
                        a[i] = in.readUnsignedShort();
                        b[i] = in.readUnsignedShort();
                    }
                    case 15 -> {
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                    }
                    default -> throw new IOException("constant pool tag " + t);
                }
            }
            ClassFile cf = new ClassFile();
            in.readUnsignedShort();
            cf.name = className(tag, value, a, in.readUnsignedShort());
            int sup = in.readUnsignedShort();
            cf.superName = sup == 0 ? null : className(tag, value, a, sup);
            int ifaces = in.readUnsignedShort();
            for (int i = 0; i < ifaces; i++) cf.interfaces.add(className(tag, value, a, in.readUnsignedShort()));
            for (int pass = 0; pass < 2; pass++) {
                int members = in.readUnsignedShort();
                for (int m = 0; m < members; m++) {
                    in.readUnsignedShort();
                    String memberName = (String) value[in.readUnsignedShort()];
                    String desc = (String) value[in.readUnsignedShort()];
                    (pass == 0 ? cf.fields : cf.methods).add(memberName + desc);
                    int attrs = in.readUnsignedShort();
                    for (int k = 0; k < attrs; k++) {
                        in.readUnsignedShort();
                        in.skipNBytes(in.readInt());
                    }
                }
            }
            for (int i = 1; i < count; i++) {
                if (tag[i] == 9 || tag[i] == 10 || tag[i] == 11) {
                    String owner = className(tag, value, a, a[i]);
                    while (owner.startsWith("[")) owner = owner.substring(1);
                    if (owner.startsWith("L") && owner.endsWith(";")) owner = owner.substring(1, owner.length() - 1);
                    else if (owner.length() == 1) continue;
                    String nm = (String) value[a[b[i]]];
                    String desc = (String) value[b[b[i]]];
                    cf.references.add(new Reference(owner, nm, desc, false));
                } else if (tag[i] == 7) {
                    String owner = (String) value[a[i]];
                    if (owner.startsWith("[")) continue;
                    cf.references.add(new Reference(owner, "", "", true));
                }
            }
            return cf;
        }

        private static String className(int[] tag, Object[] value, int[] a, int index) {
            return (String) value[a[index]];
        }
    }
}
