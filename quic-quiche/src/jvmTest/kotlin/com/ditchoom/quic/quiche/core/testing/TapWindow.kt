package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.core.edge.OwnedFactory
import com.ditchoom.quic.quiche.core.edge.PoolOwner
import com.ditchoom.quic.quiche.core.edge.PoolOwners
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Who took each pool run that is out and nobody named, for the span of one test: every run taken from the process's pool while the
 * window is open and still out when it is read is listed with its size class, the stack that took it (nearest frames), the thread,
 * the time since the window opened and [TakerOrigin], whether the taker is the window's own test, another test's code still running
 * in the same JVM, or a library thread. Test code only: the take sites come from [PoolTap], which the module's `jvmTest` runs the
 * pool with (`buildPoolTapJar`); when the stock pool is in use the listing says so and names nothing it cannot see.
 *
 * What it writes it also appends, as it goes, to `jvm-logs/unnamed-runs-<name>-<pid>.txt` under the directory `quiche.currentTest`
 * names (the build's `build/jvm-logs`, which every lane uploads), so a job that is stopped keeps what was read so far.
 */
internal class TapWindow private constructor(
    private val name: String,
    /** The class of the test that opened the window: a take from its code is the test's own. */
    private val thisTest: String,
    private val file: File?,
) : AutoCloseable {
    private val began: Long = System.nanoTime()
    private val installed: Boolean

    /** The threads alive when the window opened: a library thread among them was started by something that ran before this test. */
    private val runningAtOpen: Set<Long> =
        Thread.getAllStackTraces().keys.mapTo(HashSet()) {
            @Suppress("DEPRECATION")
            it.id
        }

    init {
        PoolTap.open()
        installed = PoolTap.installed()
        line(
            "window '$name' opened for $thisTest; pool tap ${if (installed) "installed" else "NOT installed (the stock pool: no take site can be named)"}",
        )
    }

    override fun close() {
        line("window '$name' closed after ${sinceBegan(System.nanoTime())} ms")
        PoolTap.close()
    }

    /** Appends [text] to the window's log file, now. */
    fun line(text: String) {
        file?.appendText("+${sinceBegan(System.nanoTime())} ms $text\n")
    }

    private fun sinceBegan(at: Long): Long = (at - began) / NANOS_PER_MS

    /** One unnamed run that is out, told by what the tap saw of its take. */
    class Entry internal constructor(
        val poolClass: String,
        val capacity: Int,
        val origin: TakerOrigin,
        val thread: String?,
        val msSinceOpen: Long?,
        val site: String,
    ) {
        fun text(): String =
            "$poolClass $capacity B, ${msSinceOpen?.let { "taken +$it ms" } ?: "taken before the window"}, thread ${thread ?: "?"}, " +
                "${origin.label}${if (site.isEmpty()) "" else ", at $site"}"
    }

    /** The unnamed runs of [owners], each with where it was taken; those taken before the window are counted by class, not listed. */
    fun unnamed(owners: PoolOwners): Pair<List<Entry>, Map<String, Int>> {
        val takes = PoolTap.takes()
        val mine = OwnedFactory.threadsSeen()
        val seen = ArrayList<Entry>()
        val before = HashMap<String, Int>()
        for (held in owners.held) {
            if (held.owner !is PoolOwner.Unnamed) continue
            val take = takes[held.run.address]
            if (take == null || take.at < began) {
                before.merge(held.run.poolClass, 1, Int::plus)
                continue
            }
            val frames = frames(take.where)
            val origin = originOf(frames, take.thread, mine, alreadyRunning = take.threadId in runningAtOpen)
            seen +=
                Entry(
                    held.run.poolClass,
                    held.run.capacity,
                    origin,
                    take.thread,
                    sinceBegan(take.at),
                    frames.filter { !isHarness(it.className) }.take(SITE_FRAMES).joinToString(" <- ") { show(it) },
                )
        }
        return seen.sortedBy { it.msSinceOpen } to before.toSortedMap()
    }

    /** The listing of [owners]'s unnamed runs, written to the log with [label] and returned: one line per run taken in the window. */
    fun record(
        label: String,
        owners: PoolOwners,
        shown: Int = Int.MAX_VALUE,
    ): String {
        val (seen, before) = unnamed(owners)
        val head =
            "$label: ${owners.unnamed} unnamed runs out, ${seen.size} of them taken in this window " +
                "(${seen.count { it.origin.foreign }} by a foreign taker), ${before.values.sum()} not seen by the tap " +
                "(taken before the window opened${if (installed) "" else " or the tap is not installed"}) by class $before"
        val text =
            head + seen.take(shown).joinToString("") { "\n  ${it.text()}" } +
                if (seen.size > shown) "\n  and ${seen.size - shown} more in the log" else ""
        file?.appendText("+${sinceBegan(System.nanoTime())} ms " + head + seen.joinToString("") { "\n  ${it.text()}" } + "\n")
        return text
    }

    /** Who took a run, from the frames of its take (nearest first, the pool's own left out), its thread and the threads of this test's connections. */
    fun originOf(
        frames: List<StackTraceElement>,
        thread: String,
        mine: Set<String>,
        /** Whether the taking thread was alive before the window opened: a loop an earlier test started and did not stop. */
        alreadyRunning: Boolean = false,
    ): TakerOrigin {
        val testFrames = frames.filter { isTestCode(it.className) }
        val own = testFrames.firstOrNull { it.className.substringBefore('$') == thisTest }
        // Helpers of the test source set sit nearest on a stack; the outermost test frame is the test whose work this is.
        val outermost = testFrames.lastOrNull()
        return when {
            own != null -> TakerOrigin.ThisTest(show(own))
            outermost != null -> TakerOrigin.OtherTest(outermost.className.substringBefore('$'), show(outermost))
            // A coroutine's name rides on the thread while it runs (`loop @coroutine#7`): the thread's own name is what repeats.
            thread.substringBefore(" @") in mine.mapTo(HashSet()) { it.substringBefore(" @") } -> TakerOrigin.LoopOfThisTest(thread)
            else -> TakerOrigin.ThreadOfNoConnectionOfThisTest(thread, alreadyRunning)
        }
    }

    private fun frames(where: Throwable): List<StackTraceElement> =
        where.stackTrace.filter {
            !it.className.startsWith("com.ditchoom.buffer.pool.") &&
                !it.className.startsWith("kotlin.coroutines") &&
                !it.className.startsWith("kotlinx.coroutines") &&
                !it.className.startsWith("com.ditchoom.buffer.BufferFactory") &&
                !it.className.startsWith("jdk.internal.reflect") &&
                !it.className.startsWith("java.lang.reflect") &&
                !it.className.contains("PoolTap")
        }

    private fun show(e: StackTraceElement): String = "${e.className.substringAfterLast('.')}.${e.methodName}(${e.fileName}:${e.lineNumber})"

    private fun isHarness(cls: String) = cls.substringBefore('$').substringAfterLast('.') in HARNESS

    private fun isTestCode(cls: String): Boolean = !isHarness(cls) && inTestClasses.computeIfAbsent(cls) { codeOf(it) == testClasses }

    private fun codeOf(cls: String): Any? =
        try {
            Class
                .forName(cls, false, TapWindow::class.java.classLoader)
                .protectionDomain
                ?.codeSource
                ?.location
        } catch (_: Throwable) {
            null
        }

    companion object {
        private const val SITE_FRAMES = 6
        private val HARNESS = setOf("TapWindow", "OwnedFactory", "TakerOrigin")
        private const val NANOS_PER_MS = 1_000_000L

        /** Where this module's compiled test classes are: a frame of a class from there is test code. */
        private val testClasses: Any? =
            TapWindow::class.java.protectionDomain
                ?.codeSource
                ?.location

        private val inTestClasses = ConcurrentHashMap<String, Boolean>()

        /** A window named [name] for the test class [thisTest], logging to `jvm-logs` when the build names it. */
        fun open(
            name: String,
            thisTest: Class<*>,
        ): TapWindow {
            val dir = System.getProperty("quiche.currentTest")?.let(::File)
            val file =
                dir?.takeIf { it.isDirectory || it.mkdirs() }?.let {
                    File(it, "unnamed-runs-$name-${ProcessHandle.current().pid()}.txt")
                }
            return TapWindow(name, thisTest.name, file)
        }
    }
}

/** Who took a run: the test that opened the window, another test's code, or a thread the library owns. */
internal sealed interface TakerOrigin {
    val label: String

    /** Whether the taker is not the window's test (another test's code or a thread that served none of its connections). */
    val foreign: Boolean

    /** A frame of the window's own test class is on the take's stack. */
    class ThisTest(
        val frame: String,
    ) : TakerOrigin {
        override val label get() = "THIS TEST ($frame)"
        override val foreign get() = false
    }

    /** A frame of another test class is on the take's stack: that test's work is still running in the same JVM. */
    class OtherTest(
        val testClass: String,
        val frame: String,
    ) : TakerOrigin {
        override val label get() = "FOREIGN, another test's code $testClass ($frame)"
        override val foreign get() = true
    }

    /** No test frame; the thread also took memory for a connection or listener of the window's test, so it is a loop of this test's (and maybe others'). */
    class LoopOfThisTest(
        val thread: String,
    ) : TakerOrigin {
        override val label get() = "library thread that served this test's connections"
        override val foreign get() = false
    }

    /** No test frame, and the thread took nothing for a connection or listener of the window's test. */
    class ThreadOfNoConnectionOfThisTest(
        val thread: String,
        /** Whether the thread was alive before the window opened, so something that ran before this test started it. */
        val alreadyRunning: Boolean = false,
    ) : TakerOrigin {
        override val label get() =
            "FOREIGN, a library thread that took no memory for this test's connections or listeners, " +
                if (alreadyRunning) "alive before this test began (a loop an earlier test did not stop)" else "started during this test"
        override val foreign get() = true
    }
}
