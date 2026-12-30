import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.constant.DirectMethodHandleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/**
 * The foreign bindings build their handles once, when the library is loaded, and never inside a call. Linking a downcall takes the
 * JDK milliseconds, and a layout's accessor is built under a cache the whole process shares: built at a first call, it keeps every
 * connection of that loop waiting, and a second loop waits for the first.
 *
 *     java scripts/FfmFirstUseCheck.java <jar or class directory> ...      (JDK 24 or newer; a jar is read as JDK 21+ reads it)
 *     java scripts/FfmFirstUseCheck.java --selftest
 *
 * Read from the compiled classes, not the sources, so nothing is guessed from text:
 * 1. A call that builds a handle, a layout or a descriptor is made only by a static initialiser, or by a method only those call.
 * 2. A segment is read and written only through a `ValueLayout` constant whose accessor some static initialiser has built.
 * 3. A class that builds such things in its static initialiser is initialised by a load: reachable from one of [LOADS].
 *
 * 4. Each of [LOADS] and [ONCE] begins with `MemorySegment`: it is the first class of `java.lang.foreign` it reaches, its own class's
 *    initialiser included. On JDK 21 that package's classes initialise each other in circles, and two threads that enter a circle at two
 *    places wait for each other for ever (`com.ditchoom.io.ForeignMemory`). One way in for all is what rules that out.
 *
 * A call on a handle that adapts it (`invoke`, `asType`, `bindTo`, ...) counts as a build: only `invokeExact` and a `VarHandle` access are
 * free of a first use.
 *
 * A lambda made by a static initialiser runs later, so what it does does not count as the initialiser's. The root build's
 * `checkFfmFirstUse` task builds the published jars and runs this on them.
 */
public final class FfmFirstUseCheck {
    private static final String TIER = "com/ditchoom/";

    /** Where a binding is loaded: `class.method`, and why no loop's thread is there. */
    private static final Map<String, String> LOADS = Map.of(
            TIER + "quic/quiche/FfmQuicheApi$Companion.create", "loadQuicheApi, called on the set-up lane (OnSetupLane)",
            TIER + "udp/natives/FfmQnet.load", "openFfmQnet, the loader of the qnet binding",
            TIER + "tcp/natives/TcpNatTier.best", "TcpNatLibrary's load, which takes an OffCaller proof",
            TIER + "network/FfmRoutingSocketNetworkMonitor.start", "a monitor's constructor; its reader has a thread of its own",
            TIER + "file/AccessLists.of", "the replace path in JvmReplacementAccess, on the file engine's lane; `give` only follows a call of `of`",
            TIER + "file/SystemWords.of", "the file engine's lane, after a file call failed",
            TIER + "file/OsBattery.percent", "PowerSource.read, on Dispatchers.IO");

    /** What runs once in a process and off every loop, by a proof its caller has to hold: it may link where it stands. */
    private static final Map<String, String> ONCE = Map.of(
            TIER + "quic/quiche/HostErrno_jvmKt.buildHostErrnoTable", "PreparedErrnoTable.prepare(OffCaller) runs it and keeps the table",
            TIER + "tcp/natives/WindowsFormatMessage.table", "HostErrnoTable.prepare(OffCaller) runs it and keeps the table");

    private static final Set<String> BUILDERS = Set.of(
            "nativeLinker", "downcallHandle", "upcallStub", "libraryLookup", "loaderLookup", "of", "ofVoid", "varHandle", "byteOffset",
            "byteOffsetHandle", "sliceHandle", "arrayElementVarHandle", "scaleHandle", "structLayout", "sequenceLayout", "unionLayout",
            "paddingLayout", "withOrder", "withByteAlignment", "withName", "withTargetLayout", "withoutTargetLayout");
    private static final Set<String> BUILDER_OWNERS = Set.of("Linker", "SymbolLookup", "FunctionDescriptor");
    /**
     * What a call on an existing handle does that has a first-use cost of its own: `invoke` adapts the handle's type to the call site's on
     * the way (a lambda form per shape), the others build a new handle. `invokeExact`, a `VarHandle` access and `MethodHandle.type` do none
     * of that. `invokeWithArguments` boxes its arguments and adapts the handle to a generic shape: the file engine's 14 call sites were made
     * exact calls, so it is named here with the rest and a new one fails the build.
     */
    private static final Map<String, Set<String>> HANDLE_ADAPTERS = Map.of(
            "java/lang/invoke/MethodHandle", Set.of("invoke", "bindTo", "asType", "asSpreader", "asCollector",
                    "asVarargsCollector", "asFixedArity", "withVarargs", "invokeWithArguments"),
            "java/lang/invoke/VarHandle", Set.of("withInvokeExactBehavior", "withInvokeBehavior", "toMethodHandle"));
    private static final Set<String> ACCESSES = Set.of("get", "set", "getAtIndex", "setAtIndex");

    /** One method: what it calls, what it makes a lambda of, whose initialiser it runs, and what it does itself. */
    private static final class Body {
        final Set<String> calls = new LinkedHashSet<>();
        final Set<String> lambdas = new LinkedHashSet<>();
        final Set<String> initialises = new LinkedHashSet<>();
        final Set<String> builds = new TreeSet<>();
        /** The layout types of its segment accesses, and the `ValueLayout` constants it names, each `field:type`. */
        final Set<String> accesses = new TreeSet<>();
        final Set<String> layouts = new TreeSet<>();
        /** What it reaches, in the order of its code: `<class>` it initialises, a method it calls (`owner.name(type)`). */
        final List<String> order = new ArrayList<>();
    }

    private record Rules(Map<String, String> loads, Map<String, String> once) {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--selftest")) System.exit(selfTest());
        if (args.length == 0) {
            System.err.println("usage: FfmFirstUseCheck <jar or class directory> ... | --selftest");
            System.exit(2);
        }
        Map<String, byte[]> classes = new TreeMap<>();
        for (String a : args) read(Path.of(a), classes);
        List<String> problems = check(classes, new Rules(LOADS, ONCE));
        for (String p : problems) System.err.println("  - " + p);
        System.out.println("FfmFirstUseCheck: " + classes.size() + " classes -> " + problems.size() + " problem(s)");
        System.exit(problems.isEmpty() ? 0 : 1);
    }

    /** The classes of [path] by their names; a class of `META-INF/versions/21` takes the place of the one it shadows. */
    private static void read(Path path, Map<String, byte[]> into) throws IOException {
        if (Files.isDirectory(path)) {
            try (Stream<Path> all = Files.walk(path)) {
                for (Path p : all.filter(f -> f.toString().endsWith(".class")).toList()) {
                    into.put(named(path.relativize(p).toString().replace('\\', '/')), Files.readAllBytes(p));
                }
            }
            return;
        }
        try (JarFile jar = new JarFile(path.toFile(), false, JarFile.OPEN_READ, Runtime.Version.parse("21"))) {
            for (var e : jar.versionedStream().filter(x -> x.getName().endsWith(".class")).toList()) {
                try (var in = jar.getInputStream(e)) {
                    into.put(named(e.getName()), in.readAllBytes());
                }
            }
        }
    }

    private static String named(String file) {
        return file.substring(0, file.length() - ".class".length());
    }

    private static List<String> check(Map<String, byte[]> classes, Rules rules) {
        Map<String, Body> bodies = new TreeMap<>();
        for (byte[] bytes : classes.values()) readClass(ClassFile.of().parse(bytes), bodies);
        List<String> problems = new ArrayList<>();
        for (Map<String, String> named : List.of(rules.loads(), rules.once())) {
            for (String root : named.keySet()) {
                if (matching(bodies, root).isEmpty()) problems.add(shown(root) + " is named in this check and is in no class given: a check of nothing");
            }
        }

        Set<String> initialisers = new HashSet<>();
        for (String m : bodies.keySet()) if (m.contains(".<clinit>")) initialisers.add(m);
        Set<String> once = new HashSet<>();
        for (String o : rules.once().keySet()) once.addAll(matching(bodies, o));
        Set<String> atInit = onlyUsedBy(bodies, initialisers, false);
        Set<String> allowed = onlyUsedBy(bodies, once, true);
        allowed.addAll(atInit);

        Set<String> built = new TreeSet<>();
        for (String m : atInit) {
            Body b = bodies.get(m);
            for (String l : b.layouts) if (b.accesses.contains(l.substring(l.indexOf(':') + 1))) built.add(l);
        }
        bodies.forEach((m, b) -> {
            if (allowed.contains(m)) return;
            for (String what : b.builds) problems.add(shown(m) + " calls " + what + " each time it runs: build it in a static initialiser");
            for (String type : b.accesses) {
                List<String> used = b.layouts.stream().filter(l -> l.endsWith(":" + type)).toList();
                if (used.isEmpty()) problems.add(shown(m) + " reads or writes a segment through a " + type + " that is no ValueLayout constant");
                for (String l : used) {
                    if (!built.contains(l)) {
                        problems.add(shown(m) + " is the first to use " + l.substring(0, l.indexOf(':'))
                                + ": no static initialiser reads or writes a segment through it");
                    }
                }
            }
        });

        Set<String> loaded = loadedBy(bodies, rules.loads().keySet());
        for (String init : initialisers) {
            String owner = init.substring(0, init.indexOf('.'));
            if (buildsWhenInitialised(bodies, init) && !loaded.contains(owner)) {
                problems.add(owner.replace('/', '.') + " builds handles when it is initialised, and no load initialises it: the first call does");
            }
        }
        for (Map<String, String> named : List.of(rules.loads(), rules.once())) {
            for (String root : named.keySet()) {
                for (String m : matching(bodies, root)) {
                    // A lambda of the root's runs after what stands before it there.
                    if (m.contains("$lambda$")) continue;
                    String first = firstForeign(bodies, m);
                    if (!first.isEmpty() && !first.equals(SEGMENT)) {
                        problems.add(shown(m) + " enters java.lang.foreign by " + first.substring(first.lastIndexOf('/') + 1)
                                + ": read MemorySegment.NULL before it, or a thread that enters by MemorySegment and this one can wait for each other for ever");
                    }
                }
            }
        }
        return problems;
    }

    private static final String SEGMENT = "java/lang/foreign/MemorySegment";

    /** The first class of `java.lang.foreign` that [root] initialises or calls, its own class's initialiser first; empty when it reaches none. */
    private static String firstForeign(Map<String, Body> bodies, String root) {
        Set<String> seen = new HashSet<>();
        String owner = root.substring(0, root.indexOf('.'));
        // A companion's method runs once the class around it is initialised.
        String first = owner.endsWith("$Companion")
                ? firstForeignIn(bodies, owner.substring(0, owner.length() - "$Companion".length()) + ".<clinit>()V", seen)
                : "";
        if (first.isEmpty()) first = firstForeignIn(bodies, owner + ".<clinit>()V", seen);
        return first.isEmpty() ? firstForeignIn(bodies, root, seen) : first;
    }

    private static String firstForeignIn(Map<String, Body> bodies, String method, Set<String> seen) {
        Body b = bodies.get(method);
        if (b == null || !seen.add(method)) return "";
        for (String reached : b.order) {
            int dot = reached.indexOf('.');
            String owner = dot < 0 ? reached : reached.substring(0, dot);
            if (owner.startsWith("java/lang/foreign/")) return owner;
            String first = firstForeignIn(bodies, dot < 0 ? owner + ".<clinit>()V" : reached, seen);
            if (!first.isEmpty()) return first;
        }
        return "";
    }

    private static Set<String> matching(Map<String, Body> bodies, String classAndName) {
        Set<String> out = new HashSet<>();
        // Kotlin mangles a method that takes or answers a value class (`create-abc123`) and an internal one (`load$module`).
        for (String m : bodies.keySet()) {
            if (m.startsWith(classAndName) && "(-$".indexOf(m.charAt(classAndName.length())) >= 0) out.add(m);
        }
        return out;
    }

    /** [from] and every method that only they, or methods like that, use. A lambda counts as a use, and as theirs only [withLambdas]. */
    private static Set<String> onlyUsedBy(Map<String, Body> bodies, Set<String> from, boolean withLambdas) {
        Map<String, Set<String>> callers = new TreeMap<>();
        Set<String> made = new HashSet<>();
        bodies.forEach((m, b) -> {
            for (String c : b.calls) callers.computeIfAbsent(c, k -> new HashSet<>()).add(m);
            for (String l : b.lambdas) {
                made.add(l);
                if (withLambdas) callers.computeIfAbsent(l, k -> new HashSet<>()).add(m);
            }
        });
        // Down from every method that has a caller, until nothing falls out: a cycle no initialiser enters is not kept.
        Set<String> kept = new HashSet<>(from);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (var e : callers.entrySet()) {
                if (!bodies.containsKey(e.getKey()) || kept.contains(e.getKey())) continue;
                if (!withLambdas && made.contains(e.getKey())) continue;
                if (kept.containsAll(e.getValue())) grew |= kept.add(e.getKey());
            }
        }
        return kept;
    }

    private static boolean buildsWhenInitialised(Map<String, Body> bodies, String initialiser) {
        Deque<String> open = new ArrayDeque<>(List.of(initialiser));
        Set<String> seen = new HashSet<>(open);
        while (!open.isEmpty()) {
            Body b = bodies.get(open.poll());
            if (b == null) continue;
            if (!b.builds.isEmpty() || !b.accesses.isEmpty()) return true;
            for (String c : b.calls) if (seen.add(c)) open.add(c);
        }
        return false;
    }

    /** The classes that are initialised by the time one of [loads] has run, as far as its calls name them. */
    private static Set<String> loadedBy(Map<String, Body> bodies, Set<String> loads) {
        Deque<String> open = new ArrayDeque<>();
        for (String l : loads) open.addAll(matching(bodies, l));
        Set<String> seen = new HashSet<>(open);
        Set<String> classes = new HashSet<>();
        while (!open.isEmpty()) {
            String m = open.poll();
            Body b = bodies.get(m);
            if (b == null) continue;
            Set<String> next = new LinkedHashSet<>(b.calls);
            Set<String> initialised = new LinkedHashSet<>(b.initialises);
            initialised.add(m.substring(0, m.indexOf('.')));
            for (String c : initialised) {
                classes.add(c);
                next.add(c + ".<clinit>()V");
            }
            for (String n : next) if (seen.add(n)) open.add(n);
        }
        return classes;
    }

    private static void readClass(ClassModel model, Map<String, Body> bodies) {
        String owner = model.thisClass().asInternalName();
        for (MethodModel method : model.methods()) {
            if (method.code().isEmpty()) continue;
            Body body = new Body();
            bodies.put(owner + "." + method.methodName().stringValue() + method.methodType().stringValue(), body);
            for (CodeElement e : method.code().get()) readInstruction(e, body);
        }
    }

    private static void readInstruction(CodeElement e, Body body) {
        switch (e) {
            case InvokeInstruction i -> {
                String owner = i.owner().asInternalName();
                String name = i.name().stringValue();
                String type = i.type().stringValue();
                body.calls.add(owner + "." + name + type);
                if (i.opcode() == Opcode.INVOKESTATIC) {
                    body.initialises.add(owner);
                    body.order.add(owner);
                }
                body.order.add(owner + "." + name + type);
                if (builds(owner, name)) body.builds.add(owner.substring(owner.lastIndexOf('/') + 1) + "." + name);
                if (owner.equals("java/lang/foreign/MemorySegment") && ACCESSES.contains(name)) {
                    body.accesses.add(type.substring(2, type.indexOf(';')));
                }
            }
            case InvokeDynamicInstruction i -> {
                for (var a : i.bootstrapArgs()) {
                    if (a instanceof DirectMethodHandleDesc h) {
                        String d = h.owner().descriptorString();
                        body.lambdas.add(d.substring(1, d.length() - 1) + "." + h.methodName() + h.lookupDescriptor());
                    }
                }
            }
            case FieldInstruction f -> {
                String owner = f.owner().asInternalName();
                if (f.opcode() == Opcode.GETSTATIC || f.opcode() == Opcode.PUTSTATIC) {
                    body.initialises.add(owner);
                    body.order.add(owner);
                }
                String type = f.type().stringValue();
                if (owner.equals("java/lang/foreign/ValueLayout")) {
                    body.layouts.add(f.name().stringValue() + ":" + type.substring(1, type.length() - 1));
                }
            }
            case NewObjectInstruction n -> {
                body.initialises.add(n.className().asInternalName());
                body.order.add(n.className().asInternalName());
            }
            default -> {
            }
        }
    }

    private static boolean builds(String owner, String name) {
        if (owner.equals("java/lang/invoke/MethodHandles")) return true;
        if (HANDLE_ADAPTERS.getOrDefault(owner, Set.of()).contains(name)) return true;
        if (!owner.startsWith("java/lang/foreign/")) return false;
        String simple = owner.substring("java/lang/foreign/".length());
        return (BUILDER_OWNERS.contains(simple) || simple.contains("Layout")) && BUILDERS.contains(name);
    }

    private static String shown(String method) {
        int end = method.indexOf('(');
        return (end < 0 ? method : method.substring(0, end)).replace('/', '.');
    }

    /** Compiles small bindings, each with one fault, and one with none. */
    private static int selfTest() throws Exception {
        String head = "import java.lang.foreign.*; import java.lang.invoke.*; import static java.lang.foreign.ValueLayout.*;\n";
        String calls = "class Calls { static final MethodHandle H = Lib.link(\"abs\", FunctionDescriptor.of(JAVA_INT, JAVA_INT)); }\n"
                + "class Lib { static MethodHandle link(String n, FunctionDescriptor d) { Linker l = Linker.nativeLinker();"
                + " return l.downcallHandle(l.defaultLookup().find(n).get(), d); } }\n";
        String accessors = "class Accessors { static final Object ON = null; static { try (Arena a = Arena.ofConfined()) {"
                + " MemorySegment s = a.allocate(8, 8); s.set(JAVA_INT, 0, s.get(JAVA_INT, 0)); } } }\n";
        String load = "class Api { static Api load() { Object n = MemorySegment.NULL; Object a = Accessors.ON; Object b = Calls.H; return new Api(); }\n";
        record Case(String what, String source, String expected) {}
        List<Case> cases = List.of(
                new Case("a clean binding", head + calls + accessors + load
                        + " int abs(int v) throws Throwable { return (int) Calls.H.invokeExact(v); }"
                        + " int at(MemorySegment s) { return s.get(JAVA_INT, 4); } }", ""),
                new Case("a downcall linked per call", head + calls + accessors + load
                        + " int abs(int v) throws Throwable { return (int) Lib.link(\"abs\", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(v); } }",
                        "Api.abs calls FunctionDescriptor.of"),
                new Case("a linker function a call reaches", head + calls + accessors + load
                        + " MethodHandle h(FunctionDescriptor d) { return Lib.link(\"abs\", d); } }", "Lib.link calls Linker.downcallHandle"),
                new Case("a layout nobody read at load", head + calls + accessors + load
                        + " boolean at(MemorySegment s) { return s.get(JAVA_BOOLEAN, 4); } }", "Api.at is the first to use JAVA_BOOLEAN"),
                new Case("a layout of the same type nobody read at load", head + calls + accessors + load
                        + " int at(MemorySegment s) { return s.get(JAVA_INT_UNALIGNED, 1); } }", "Api.at is the first to use JAVA_INT_UNALIGNED"),
                new Case("a layout made on the way", head + calls + accessors + load
                        + " int at(MemorySegment s) { return s.get(JAVA_INT.withByteAlignment(1), 1); } }", "withByteAlignment each time"),
                new Case("a layout handed in", head + calls + accessors + load
                        + " int at(MemorySegment s, OfInt how) { return s.get(how, 1); } }", "that is no ValueLayout constant"),
                new Case("a var handle built per call", head + calls + accessors + load
                        + " VarHandle at() { return JAVA_INT.varHandle(); } }", "varHandle each time"),
                new Case("handles the load does not initialise", head + calls + accessors
                        + "class Api { static Api load() { Object a = Accessors.ON; return new Api(); }"
                        + " int abs(int v) throws Throwable { return (int) Calls.H.invokeExact(v); } }", "Calls builds handles when it is initialised"),
                new Case("a handle invoked with an adapting call", head + calls + accessors + load
                        + " int abs(int v) throws Throwable { return (int) Calls.H.invoke(v); } }", "Api.abs calls MethodHandle.invoke"),
                new Case("a handle adapted on the way", head + calls + accessors + load
                        + " MethodHandle h() { return Calls.H.asType(MethodType.methodType(long.class, long.class)); } }",
                        "Api.h calls MethodHandle.asType"),
                new Case("a handle invoked with its arguments in a list", head + calls + accessors + load
                        + " Object abs(int v) throws Throwable { return Calls.H.invokeWithArguments(v); } }",
                        "Api.abs calls MethodHandle.invokeWithArguments"),
                new Case("a handle adapted by an initialiser, called exactly", head + calls + accessors + load
                        + " static final Object N = MemorySegment.NULL; static final MethodHandle WIDE = Calls.H.asType(MethodType.methodType(long.class, long.class));"
                        + " long abs(long v) throws Throwable { return (long) WIDE.invokeExact(v); } }", ""),
                new Case("a lambda an initialiser made", head + calls + accessors + load
                        + " static final java.util.function.Supplier<MethodHandle> LATER = () -> MethodHandles.constant(int.class, 1); }",
                        "MethodHandles.constant each time"),
                new Case("a load that enters by another class", head + calls + accessors + load.replace("Object n = MemorySegment.NULL; ", "") + " }",
                        "Api.load enters java.lang.foreign by Arena"),
                new Case("a load that reads the segment too late", head + calls + accessors
                        + load.replace("Object n = MemorySegment.NULL; Object a = Accessors.ON;", "Object a = Accessors.ON; Object n = MemorySegment.NULL;") + " }",
                        "Api.load enters java.lang.foreign by Arena"),
                new Case("a load that is gone", head + calls + accessors + load.replace("load()", "open()") + " }", "Api.load is named in this check"));
        int failures = 0;
        for (Case c : cases) {
            Path dir = Files.createTempDirectory("ffm-first-use");
            Path source = Files.writeString(dir.resolve("Binding.java"), c.source());
            Path out = Files.createDirectory(dir.resolve("out"));
            if (ToolProvider.getSystemJavaCompiler().run(null, null, null, "-nowarn", "-d", out.toString(), source.toString()) != 0) return 1;
            Map<String, byte[]> classes = new TreeMap<>();
            read(out, classes);
            List<String> found = check(classes, new Rules(Map.of("Api.load", "the load"), Map.of()));
            boolean ok = c.expected().isEmpty() ? found.isEmpty() : found.stream().anyMatch(p -> p.contains(c.expected()));
            if (!ok) {
                System.err.println("SELFTEST: " + c.what() + ": expected '" + c.expected() + "', found " + found);
                failures++;
            }
            try (Stream<Path> all = Files.walk(dir)) {
                for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
        System.out.println(failures == 0 ? "selftest ok: " + cases.size() + " bindings" : "selftest failed: " + failures);
        return failures == 0 ? 0 : 1;
    }
}
