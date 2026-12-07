package consumer.smoke

import java.io.PrintStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * Windows only, and in this test JVM only: a native abort() names itself before the process ends. On Windows abort()
 * exits with code 3 and prints nothing, and the published quiche_jni.dll carries no reporter of its own, so without
 * this a dying smoke says only "exit value 3". Each C runtime keeps its own SIGABRT handler: the DLL's msvcrt and the
 * JVM's ucrtbase both get one, which prints every Java thread's stack (the thread that aborted is the one inside a
 * native call) and returns, after which the runtime ends the process as it would have.
 */
internal object NativeAbortReport {
    private const val SIGABRT = 6
    private val arena = Arena.global()

    @Volatile
    private var out: PrintStream? = null

    fun install(stderr: PrintStream) {
        if (!System.getProperty("os.name").startsWith("Windows") || out != null) return
        out = stderr
        val linker = Linker.nativeLinker()
        val handler =
            linker.upcallStub(
                MethodHandles.lookup().findStatic(
                    NativeAbortReport::class.java,
                    "onAbort",
                    MethodType.methodType(Void.TYPE, Int::class.javaPrimitiveType),
                ),
                FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT),
                arena,
            )
        val signalType = FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
        for (runtime in listOf("msvcrt", "ucrtbase")) {
            val signal = SymbolLookup.libraryLookup(runtime, arena).find("signal").orElseThrow()
            linker.downcallHandle(signal, signalType).invokeWithArguments(SIGABRT, handler)
            stderr.println("[consumer-smoke] native abort() reporter on $runtime")
        }
    }

    @JvmStatic
    fun onAbort(signal: Int) {
        val stderr = out ?: return
        stderr.println("\n[consumer-smoke] native abort() (signal $signal) on thread '${Thread.currentThread().name}'; every thread:")
        for ((thread, frames) in Thread.getAllStackTraces()) {
            stderr.println("\"${thread.name}\" ${thread.state}")
            frames.forEach { stderr.println("    at $it") }
        }
        stderr.flush()
    }
}
