package com.ditchoom.testkit.jit

import com.ditchoom.outcome.Value
import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryPoolMXBean
import javax.management.ObjectName
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Runs [round] until [quiet] rounds ran on settled code, and returns what those rounds measured.
 *
 * An allocation gate counts the code the JVM settles on: C2's escape analysis removes objects that C1 and the
 * interpreter allocate (a suspend function's continuation, a list's iterator). With compilation in the background, when
 * C2 gets a method depends on how busy the host is: a loaded runner's queue held a gate's caller in C1 for all of its
 * rounds, and HotSpot's tiered policy raises its thresholds as the queue grows. So the JVM must compile on the thread
 * that crossed a threshold (`-Xbatch`), which makes the compiled state a function of the calls made, never of the host's
 * load; without it this throws [BackgroundCompilationException]. A round during which code was compiled or installed
 * is not counted, so the rounds counted ran on code their calls no longer change. A gate takes the least of the values,
 * so a one-off charge in a quiet round still passes.
 */
inline fun <T> settledRounds(
    quiet: Int,
    within: Duration = SETTLE_WITHIN,
    round: () -> T,
): List<T> {
    when (Jit.compilation()) {
        Compilation.Synchronous -> Unit
        Compilation.Background -> throw BackgroundCompilationException()
    }
    val started = TimeSource.Monotonic.markNow()
    val counted = ArrayList<T>(quiet)
    var ran = 0
    while (counted.size < quiet) {
        val left = within - started.elapsedNow()
        when (val idle = Jit.awaitIdle(left)) {
            is JitIdle.Idle -> Unit
            is JitIdle.Busy -> throw JitNotSettledException(counted.size, quiet, ran, within, JitRound.Compiling(idle.compiling))
        }
        val code = Jit.code()
        val value = round()
        ran++
        when (val after = Jit.roundSince(code)) {
            JitRound.Quiet -> counted += value
            is JitRound.Compiling, JitRound.Installed ->
                if (started.elapsedNow() >= within) throw JitNotSettledException(counted.size, quiet, ran, within, after)
        }
    }
    return counted
}

/** How long [settledRounds] waits, in all, for the rounds it counts. */
val SETTLE_WITHIN: Duration = 120.seconds

/** HotSpot's JIT compiler, read through its diagnostic commands and its code heaps. */
object Jit {
    private val server = ManagementFactory.getPlatformMBeanServer()
    private val diagnostics = ObjectName("com.sun.management:type=DiagnosticCommand")
    private val codeHeaps: List<MemoryPoolMXBean> = ManagementFactory.getMemoryPoolMXBeans().filter { it.name.startsWith("CodeHeap") }
    private val poll = 5.milliseconds

    /** Waits until no method is compiling or queued for compilation, for at most [within]. */
    fun awaitIdle(within: Duration): JitIdle {
        val started = TimeSource.Monotonic.markNow()
        while (true) {
            val compiling = compiling()
            if (compiling.isEmpty()) return JitIdle.Idle
            if (started.elapsedNow() >= within) return JitIdle.Busy(compiling)
            Thread.sleep(poll.inWholeMilliseconds)
        }
    }

    /** Whether a method is compiled on the thread that crossed its threshold (`-Xbatch`) or on the compiler threads. */
    fun compilation(): Compilation =
        when (ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java).getVMOption("BackgroundCompilation").value) {
            "false" -> Compilation.Synchronous
            else -> Compilation.Background
        }

    /** The code installed now, as each code heap's used bytes: a compile that lands changes them. */
    fun code(): InstalledCode = InstalledCode(codeHeaps.map { it.usage.used })

    /** Whether anything was compiled or queued since [before] was read: [JitRound.Quiet] only if neither. */
    fun roundSince(before: InstalledCode): JitRound {
        val compiling = compiling()
        return when {
            compiling.isNotEmpty() -> JitRound.Compiling(compiling)
            code() != before -> JitRound.Installed
            else -> JitRound.Quiet
        }
    }

    /** The methods compiling and queued, one line each, from `jcmd Compiler.queue`'s own report. */
    private fun compiling(): List<String> {
        val report = server.invoke(diagnostics, "compilerQueue", arrayOf<Any>(arrayOf<String>()), arrayOf(Array<String>::class.java.name))
        return report
            .toString()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "Empty" && !it.endsWith(":") }
            .toList()
    }
}

/** The code heaps' used bytes at one moment. */
data class InstalledCode(
    val usedPerHeap: List<Long>,
)

/** Whether HotSpot's compiler queues are empty. */
sealed interface JitIdle {
    data object Idle : JitIdle

    @Value
    class Busy(
        val compiling: List<String>,
    ) : JitIdle
}

/** What the JIT did while a round ran. */
sealed interface JitRound {
    /** Nothing compiled, queued or installed: the round ran on the code it started with. */
    data object Quiet : JitRound

    /** Methods still compiling or queued, as HotSpot lists them. */
    @Value
    class Compiling(
        val methods: List<String>,
    ) : JitRound

    /** Nothing is queued now, but code was installed while the round ran. */
    data object Installed : JitRound
}

/** The JIT did not settle for [wanted] quiet rounds within [within]: the gate measured nothing it can stand on. */
class JitNotSettledException(
    val quiet: Int,
    val wanted: Int,
    val ran: Int,
    val within: Duration,
    val last: JitRound,
) : AssertionError("$quiet of $wanted rounds ran on settled code ($ran run) within $within; the JIT at the end: $last")

/** How HotSpot compiles a method whose calls crossed a threshold. */
sealed interface Compilation {
    /** On the calling thread, which waits for the code (`-Xbatch`): the same calls reach the same code on any host. */
    data object Synchronous : Compilation

    /** On the compiler threads, while the caller runs on: when the code lands depends on how busy the host is. */
    data object Background : Compilation
}

/** A gate ran in a JVM that compiles in the background, so what it measured would depend on the host's load. */
class BackgroundCompilationException :
    AssertionError(
        "this JVM compiles in the background, so which code a round measures depends on the host's load; " +
            "run allocation gates with -Xbatch (their Gradle tasks pass it)",
    )
