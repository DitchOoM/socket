import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.constant.ConstantDescs;
import java.lang.reflect.AccessFlag;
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
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import javax.tools.ToolProvider;

/**
 * No two of our classes initialise each other. A thread holds a class while it runs its initialiser, so when A's initialiser needs B and B's
 * needs A, a thread that begins with A and one that begins with B wait for each other for ever, on the JVM and on Android: no deadline,
 * interrupt or close ends such a wait, and no deadlock detector names it.
 *
 *     java scripts/ClassInitCheck.java <jar, aar or class directory> ...      (JDK 24 or newer)
 *     java scripts/ClassInitCheck.java --selftest
 *
 * What makes one: a sealed class whose companion holds a value of a subclass, an interface with a default method whose companion holds an
 * implementation, two objects that read each other. What breaks it: the value in an object of its own, read through a getter.
 *
 * A class needs its superclass, and the interfaces above it that have a body to run, before itself. Its initialiser needs every class of
 * which it reads a static field, calls a static method or makes an instance, and what the methods it calls need, as far as the calls name
 * them; a lambda it makes runs later and does not count. The body of an enum constant is a class only its enum can make: one way in.
 *
 * Jars are read twice, as JDK 17 and as JDK 21 and newer read them; the archives for Android are a set of their own.
 * The root build's `checkClassInit` task builds the published jars and runs this on them.
 */
public final class ClassInitCheck {
    private static final int DEEPEST_CALL = 12;

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--selftest")) System.exit(selfTest());
        if (args.length == 0) {
            System.err.println("usage: ClassInitCheck <jar, aar or class directory> ... | --selftest");
            System.exit(2);
        }
        Map<String, Map<String, ClassModel>> sets = new LinkedHashMap<>();
        for (String a : args) {
            Path path = Path.of(a);
            if (a.endsWith(".aar")) {
                readAar(path, sets.computeIfAbsent("Android", k -> new TreeMap<>()));
            } else if (Files.isDirectory(path)) {
                readDirectory(path, sets.computeIfAbsent("classes", k -> new TreeMap<>()));
            } else {
                for (int jdk : new int[] {17, 21}) readJar(path, jdk, sets.computeIfAbsent("JDK " + jdk, k -> new TreeMap<>()));
            }
        }
        int found = 0;
        for (var set : sets.entrySet()) {
            List<String> problems = new Graph(set.getValue()).cycles();
            for (String p : problems) System.err.println("  - " + set.getKey() + ": " + p);
            System.out.println("ClassInitCheck: " + set.getKey() + ": " + set.getValue().size() + " classes -> " + problems.size() + " circle(s)");
            if (set.getValue().isEmpty()) found++;
            found += problems.size();
        }
        System.exit(found == 0 ? 0 : 1);
    }

    private static void keep(byte[] bytes, Map<String, ClassModel> into) {
        ClassModel model = ClassFile.of().parse(bytes);
        into.put(model.thisClass().asInternalName(), model);
    }

    private static void readDirectory(Path path, Map<String, ClassModel> into) throws IOException {
        try (Stream<Path> all = Files.walk(path)) {
            for (Path p : all.filter(f -> f.toString().endsWith(".class")).toList()) keep(Files.readAllBytes(p), into);
        }
    }

    private static void readJar(Path path, int jdk, Map<String, ClassModel> into) throws IOException {
        try (JarFile jar = new JarFile(path.toFile(), false, JarFile.OPEN_READ, Runtime.Version.parse("" + jdk))) {
            for (var e : jar.versionedStream().filter(x -> x.getName().endsWith(".class")).toList()) {
                try (InputStream in = jar.getInputStream(e)) {
                    keep(in.readAllBytes(), into);
                }
            }
        }
    }

    private static void readAar(Path path, Map<String, ClassModel> into) throws IOException {
        try (ZipFile aar = new ZipFile(path.toFile())) {
            var classes = aar.getEntry("classes.jar");
            if (classes == null) return;
            try (var jar = new ZipInputStream(new ByteArrayInputStream(aar.getInputStream(classes).readAllBytes()))) {
                for (var e = jar.getNextEntry(); e != null; e = jar.getNextEntry()) {
                    if (e.getName().endsWith(".class")) keep(jar.readAllBytes(), into);
                }
            }
        }
    }

    /** Which class needs which before it is initialised, and why. */
    private static final class Graph {
        private final Map<String, ClassModel> classes;
        private final Map<String, Map<String, String>> needs = new TreeMap<>();

        Graph(Map<String, ClassModel> classes) {
            this.classes = classes;
            for (var entry : classes.entrySet()) {
                String name = entry.getKey();
                ClassModel model = entry.getValue();
                model.superclass().ifPresent(s -> {
                    if (!isEnum(s.asInternalName())) need(name, s.asInternalName(), "its superclass");
                });
                if (!model.flags().has(AccessFlag.INTERFACE)) needInterfaces(name, model);
                MethodModel initialiser = method(name, ConstantDescs.CLASS_INIT_NAME, "()V");
                if (initialiser != null && initialiser.parent().orElseThrow() == model) follow(name, initialiser, name, "", new HashSet<>(), 0);
            }
        }

        private boolean isEnum(String name) {
            ClassModel model = classes.get(name);
            return model != null && model.flags().has(AccessFlag.ENUM);
        }

        private void need(String who, String what, String why) {
            if (!who.equals(what) && classes.containsKey(what)) needs.computeIfAbsent(who, k -> new TreeMap<>()).putIfAbsent(what, why);
        }

        /** An interface is initialised before a class below it only when it declares a method with a body that is not static. */
        private void needInterfaces(String name, ClassModel model) {
            Deque<String> open = new ArrayDeque<>();
            model.interfaces().forEach(i -> open.add(i.asInternalName()));
            Set<String> seen = new HashSet<>();
            while (!open.isEmpty()) {
                String above = open.poll();
                ClassModel it = classes.get(above);
                if (it == null || !seen.add(above)) continue;
                if (it.methods().stream().anyMatch(m -> !m.flags().has(AccessFlag.STATIC) && !m.flags().has(AccessFlag.ABSTRACT))) {
                    need(name, above, "an interface of it with a default method");
                }
                it.interfaces().forEach(i -> open.add(i.asInternalName()));
            }
        }

        private MethodModel method(String owner, String name, String type) {
            for (String at = owner; at != null && classes.containsKey(at); ) {
                ClassModel model = classes.get(at);
                for (MethodModel m : model.methods()) {
                    if (m.methodName().equalsString(name) && m.methodType().equalsString(type)) return m;
                }
                at = model.superclass().map(s -> s.asInternalName()).orElse(null);
            }
            return null;
        }

        private void follow(String who, MethodModel method, String owner, String path, Set<String> seen, int depth) {
            if (method == null || depth > DEEPEST_CALL || method.code().isEmpty()) return;
            if (!seen.add(owner + "." + method.methodName() + method.methodType())) return;
            for (CodeElement e : method.code().get()) {
                switch (e) {
                    case FieldInstruction f -> {
                        if (f.opcode() == Opcode.GETSTATIC || f.opcode() == Opcode.PUTSTATIC) {
                            need(who, f.owner().asInternalName(), "its initialiser" + path + " uses the static field " + f.name());
                        }
                    }
                    case NewObjectInstruction n -> need(who, n.className().asInternalName(), "its initialiser" + path + " makes one");
                    case InvokeInstruction i -> {
                        String on = i.owner().asInternalName();
                        if (!classes.containsKey(on)) continue;
                        String name = i.name().stringValue();
                        if (i.opcode() == Opcode.INVOKESTATIC) need(who, on, "its initialiser" + path + " calls " + name);
                        follow(who, method(on, name, i.type().stringValue()), on, path + " > " + shortened(on) + "." + name, seen, depth + 1);
                    }
                    default -> {
                    }
                }
            }
        }

        /** Each set of classes that need each other, with what each needs of the others. */
        List<String> cycles() {
            List<String> out = new ArrayList<>();
            Map<String, Integer> index = new HashMap<>();
            Map<String, Integer> low = new HashMap<>();
            Deque<String> stack = new ArrayDeque<>();
            Set<String> onStack = new HashSet<>();
            for (String c : classes.keySet()) if (!index.containsKey(c)) visit(c, index, low, stack, onStack, out);
            return out;
        }

        private void visit(
                String at, Map<String, Integer> index, Map<String, Integer> low, Deque<String> stack, Set<String> onStack, List<String> out) {
            index.put(at, index.size());
            low.put(at, index.get(at));
            stack.push(at);
            onStack.add(at);
            for (String next : needs.getOrDefault(at, Map.of()).keySet()) {
                if (!index.containsKey(next)) {
                    visit(next, index, low, stack, onStack, out);
                    low.merge(at, low.get(next), Math::min);
                } else if (onStack.contains(next)) {
                    low.merge(at, index.get(next), Math::min);
                }
            }
            if (!low.get(at).equals(index.get(at))) return;
            Set<String> circle = new TreeSet<>();
            String popped;
            do {
                popped = stack.pop();
                onStack.remove(popped);
                circle.add(popped);
            } while (!popped.equals(at));
            if (circle.size() > 1) out.add(told(circle));
        }

        private String told(Set<String> circle) {
            StringBuilder text = new StringBuilder("two threads can wait for each other for ever in these initialisers:");
            for (String c : circle) {
                needs.get(c).forEach((what, why) -> {
                    if (circle.contains(what)) text.append("\n      ").append(shown(c)).append(" needs ").append(shown(what)).append(": ").append(why);
                });
            }
            return text.toString();
        }
    }

    private static String shown(String name) {
        return name.replace('/', '.');
    }

    private static String shortened(String name) {
        return name.substring(name.lastIndexOf('/') + 1);
    }

    /** Compiles small sources, with a circle and without. */
    private static int selfTest() throws Exception {
        record Case(String what, String source, String expected) {}
        List<Case> cases = List.of(
                new Case("a parent that holds a child", "class P { static final P NONE = new C(); } class C extends P {}", "P needs C"),
                new Case("the same value in a holder", "class P { static P none() { return H.NONE; } } class C extends P {} class H { static final P NONE = new C(); }", ""),
                new Case("an interface with a default method that holds an implementation",
                        "interface I { I NONE = new N(); default void m() {} } class N implements I {}", "N needs I"),
                new Case("an interface with no body that holds an implementation", "interface I { I NONE = new N(); void m(); } class N implements I { public void m() {} }", ""),
                new Case("two objects that read each other", "class A { static int a = B.b; } class B { static int b = A.a; }", "A needs B"),
                new Case("a circle through a method", "class A { static int a = f(); static int f() { return new K().g(); } }"
                        + " class K { int g() { return B.b; } } class B { static int b = A.a; }", "B needs A"),
                new Case("a lambda that runs later", "class A { static final java.util.function.IntSupplier S = () -> B.b; } class B { static Object b0 = A.S; static int b = 1; }", ""),
                new Case("an enum constant with a body", "enum E { ONE { int v() { return 1; } }; abstract int v(); }", ""));
        int failures = 0;
        for (Case c : cases) {
            Path dir = Files.createTempDirectory("class-init");
            Path source = Files.writeString(dir.resolve("Source.java"), c.source());
            Path out = Files.createDirectory(dir.resolve("out"));
            if (ToolProvider.getSystemJavaCompiler().run(null, null, null, "-nowarn", "-d", out.toString(), source.toString()) != 0) return 1;
            Map<String, ClassModel> classes = new TreeMap<>();
            readDirectory(out, classes);
            List<String> found = new Graph(classes).cycles();
            if (c.expected().isEmpty() ? !found.isEmpty() : found.stream().noneMatch(p -> p.contains(c.expected()))) {
                System.err.println("SELFTEST: " + c.what() + ": expected '" + c.expected() + "', found " + found);
                failures++;
            }
            try (Stream<Path> all = Files.walk(dir)) {
                for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
        System.out.println(failures == 0 ? "selftest ok: " + cases.size() + " sources" : "selftest failed: " + failures);
        return failures == 0 ? 0 : 1;
    }
}
