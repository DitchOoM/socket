import java.lang.instrument.Instrumentation;

/**
 * CI only, never published: a Java agent every Windows test JVM is started with (`-PtestJvmAgent=<jar>`), so a native
 * abort() names itself before the process ends. On Windows abort() exits with code 3 and prints nothing, and a test JVM
 * that died there says only "exit value 3". Compiled for Java 17 so any test launcher loads it; the reporter itself
 * uses the foreign function API, final from JDK 22, so on an older launcher this says so and installs nothing.
 * The agent's argument is the directory each report is also written to, relative to the test worker's directory.
 */
public final class NativeAbortAgent {
    private NativeAbortAgent() {}

    public static void premain(String directory, Instrumentation unused) {
        if (!System.getProperty("os.name", "").startsWith("Windows")) return;
        int feature = Runtime.version().feature();
        if (feature < 22) {
            System.err.println("[native-abort-agent] JDK " + feature + " has no final foreign function API: no abort() reporter in this JVM"
                + " (quiche_jni.dll's own reporter still prints the native frames)");
            return;
        }
        try {
            Class.forName("NativeAbortHandler").getMethod("install", String.class).invoke(null, directory == null ? "" : directory);
        } catch (ReflectiveOperationException | LinkageError e) {
            System.err.println("[native-abort-agent] the abort() reporter could not be installed: " + e);
        }
    }
}
