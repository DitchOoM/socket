import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The agent's reporter (see NativeAbortAgent): a SIGABRT handler on each C runtime a Windows JVM's native code may abort
 * through (msvcrt, which MinGW-built DLLs such as quiche_jni.dll use, and ucrtbase, the JVM's own). It prints every Java
 * thread's state and stack, with the thread that aborted named, to stderr and to native-abort-<pid>.txt, then returns,
 * after which the runtime ends the process as it would have.
 */
public final class NativeAbortHandler {
    private static final int SIGABRT = 6;
    private static final Arena ARENA = Arena.global();
    private static volatile Path file;

    private NativeAbortHandler() {}

    public static void install(String directory) throws Throwable {
        Path dir = Path.of(directory.isEmpty() ? "." : directory).toAbsolutePath();
        Files.createDirectories(dir);
        file = dir.resolve("native-abort-" + ProcessHandle.current().pid() + ".txt");
        Linker linker = Linker.nativeLinker();
        MemorySegment handler = linker.upcallStub(
            MethodHandles.lookup().findStatic(NativeAbortHandler.class, "onAbort", MethodType.methodType(void.class, int.class)),
            FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT),
            ARENA);
        FunctionDescriptor signal = FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS);
        for (String runtime : new String[] {"msvcrt", "ucrtbase"}) {
            var found = SymbolLookup.libraryLookup(runtime, ARENA).find("signal");
            if (found.isEmpty()) {
                System.err.println("[native-abort-agent] " + runtime + " has no signal(): no reporter there");
                continue;
            }
            linker.downcallHandle(found.get(), signal).invokeWithArguments(SIGABRT, handler);
        }
        System.err.println("[native-abort-agent] abort() reporter on msvcrt and ucrtbase; a report goes to stderr and " + file);
    }

    static void onAbort(int signal) {
        StringBuilder out = new StringBuilder(8192);
        Thread aborted = Thread.currentThread();
        out.append("\n[native-abort-agent] native abort() (signal ").append(signal).append(") on thread '")
            .append(aborted.getName()).append("' (").append(aborted.threadId()).append("); every Java thread:\n");
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            Thread t = e.getKey();
            out.append(t == aborted ? "=> \"" : "\"").append(t.getName()).append("\" ").append(t.getState()).append('\n');
            for (StackTraceElement frame : e.getValue()) out.append("    at ").append(frame).append('\n');
        }
        String report = out.toString();
        PrintStream err = System.err;
        err.print(report);
        err.flush();
        Path to = file;
        if (to == null) return;
        try (FileOutputStream f = new FileOutputStream(to.toFile(), true)) {
            f.write(report.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // stderr already has it.
        }
    }
}
