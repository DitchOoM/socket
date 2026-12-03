package com.ditchoom.socket.tools.heap

import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.sun.management.HotSpotDiagnosticMXBean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.launch
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A JVM heap dump holding coroutines parked on known lines: the analyzer names each one's frames by file and line. */
class SuspendedCoroutinesTests {
    private val fixtures = File("src/test/kotlin/com/ditchoom/socket/tools/heap/HeapFixtures.kt")

    private fun lineOf(mark: String): Int = fixtures.readLines().indexOfFirst { it.endsWith("// parks: $mark") } + 1

    @Test
    fun aHeapDumpsSuspendedCoroutinesAreListedFrameByFrameWithFileAndLineAndNamedInTheManifest() =
        recordedBlocking {
            val gate = CompletableDeferred<Int>()
            // Undispatched: each runs to its first suspension before launch returns.
            val reader = launch(CoroutineName("heap-reader"), CoroutineStart.UNDISPATCHED) { HeapFixtures.readerParks(gate) }
            val writer = launch(CoroutineName("heap-writer"), CoroutineStart.UNDISPATCHED) { HeapFixtures.writerParks(gate) }
            val flight = Files.createTempDirectory("core-flight").toFile()
            try {
                val heap = File(flight, "HeapTests/parked.hprof").apply { parentFile.mkdirs() }
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java).dumpHeap(heap.path, true)
                File(flight, "HeapTests/unreadable.hprof").writeText("not a heap dump")
                File(flight, "manifest.jsonl").writeText(
                    "{\"test\":\"HeapTests.parked\",\"lane\":\"a-lane\",\"files\":[\"core-flight/HeapTests/parked.hprof\"]}\n" +
                        "{\"test\":\"HeapTests.unreadable\",\"lane\":\"a-lane\",\"files\":[\"core-flight/HeapTests/unreadable.hprof\"]}\n",
                )
                val outcomes = analyzeHeaps(flight, LoadedSites(javaClass.classLoader)).associateBy { it.hprof.name }
                assertIs<Analyzed.Written>(outcomes.getValue("parked.hprof"))
                assertIs<Analyzed.Failed>(outcomes.getValue("unreadable.hprof"))
                val text = File(flight, "HeapTests/parked.suspended.txt").readText()
                val readerChain = chainOf(text, "heap-reader")
                assertEquals(
                    "at com.ditchoom.socket.tools.heap.HeapFixtures.readerParks(HeapFixtures.kt:${lineOf("reader")})",
                    readerChain[1].trim(),
                    "the reader's innermost frame: $readerChain",
                )
                val writerChain = chainOf(text, "heap-writer")
                assertEquals(
                    listOf(
                        "at com.ditchoom.socket.tools.heap.HeapFixtures.nested(HeapFixtures.kt:${lineOf("writer inner")})",
                        "at com.ditchoom.socket.tools.heap.HeapFixtures.writerParks(HeapFixtures.kt:${lineOf("writer outer")})",
                    ),
                    writerChain.drop(1).take(2).map { it.trim() },
                    "the writer's frames, innermost first: $writerChain",
                )
                assertEquals(
                    listOf(
                        "{\"test\":\"HeapTests.parked\",\"lane\":\"a-lane\",\"files\":[\"core-flight/HeapTests/parked.hprof\"," +
                            "\"core-flight/HeapTests/parked.suspended.txt\"]}",
                        "{\"test\":\"HeapTests.unreadable\",\"lane\":\"a-lane\",\"files\":[\"core-flight/HeapTests/unreadable.hprof\"]}",
                    ),
                    File(flight, "manifest.jsonl").readLines(),
                )
            } finally {
                flight.deleteRecursively()
                gate.complete(1)
                reader.join()
                writer.join()
            }
        }

    @Test
    fun aDexsDebugMetadataMapsALabelToTheSameLinesAsTheClassFile() =
        recordedBlocking {
            val name = "com.ditchoom.socket.tools.heap.HeapFixtures\$readerParks\$1"
            val classFile = File(javaClass.classLoader.getResource(name.replace('.', '/') + ".class")!!.toURI())
            val out = Files.createTempDirectory("dex").toFile()
            try {
                D8.run(
                    D8Command
                        .builder()
                        .addProgramFiles(classFile.toPath())
                        .setMinApiLevel(28)
                        .setDisableDesugaring(true)
                        .setOutput(out.toPath(), OutputMode.DexIndexed)
                        .build(),
                )
                val fromDex = assertIs<DebugSite.Found>(sitesOf(listOf(File(out, "classes.dex"))).siteOf(name))
                val fromClass = assertIs<DebugSite.Found>(LoadedSites(javaClass.classLoader).siteOf(name))
                assertEquals(fromClass.frameAt(1), fromDex.frameAt(1))
                assertEquals(
                    "com.ditchoom.socket.tools.heap.HeapFixtures.readerParks(HeapFixtures.kt:${lineOf("reader")})",
                    fromDex.frameAt(1),
                )
            } finally {
                out.deleteRecursively()
            }
        }

    @Test
    fun aCpuTaskInTheQueueOfAWorkerWithoutACpuPermitIsNamedStranded() =
        recordedBlocking {
            val dispatcher = schedulerOfOneCpu("held-fixture")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val worker = AtomicReference<Thread>()
            val holder =
                CoroutineScope(dispatcher).launch {
                    // Dispatched from this worker: it waits in the worker's own queue while this coroutine holds the thread.
                    launch(CoroutineName("held-task")) { }
                    worker.set(Thread.currentThread())
                    entered.countDown()
                    release.await()
                }
            entered.await()
            val thread = worker.get()
            val state = thread.javaClass.getDeclaredField("state").apply { isAccessible = true }
            val running = state.get(thread)
            // A worker that took a blocking task gave its CPU permit back and is DORMANT after it; which worker the
            // scheduler leaves that way is a race it gives a test no hold on, so the state is set by hand.
            state.set(thread, java.lang.Enum.valueOf(running.javaClass.asSubclass(Enum::class.java), "DORMANT"))
            val flight = Files.createTempDirectory("core-flight").toFile()
            try {
                val heap = File(flight, "held.hprof")
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java).dumpHeap(heap.path, true)
                val lines = suspendedIn(heap, LoadedSites(javaClass.classLoader)).lines()
                val at = lines.indexOfFirst { it.startsWith("  held-fixture-worker-") && " DORMANT: holds " in it }
                assertTrue(at >= 0, "the fixture's worker is listed DORMANT: ${lines.filter { "held-fixture" in it }}")
                assertTrue(
                    lines[at + 1].trim().startsWith("STRANDED cpu ") && "resuming \"held-task\"" in lines[at + 1],
                    "its held task is named stranded: ${lines.subList(at, minOf(lines.size, at + 3))}",
                )
            } finally {
                state.set(thread, running)
                release.countDown()
                holder.join()
                dispatcher.close()
                flight.deleteRecursively()
            }
        }

    /** A scheduler of its own with one CPU permit, the same class `Dispatchers.Default` runs on. */
    private fun schedulerOfOneCpu(name: String): ExecutorCoroutineDispatcher =
        Class
            .forName("kotlinx.coroutines.scheduling.SchedulerCoroutineDispatcher")
            .getDeclaredConstructor(Int::class.java, Int::class.java, Long::class.java, String::class.java)
            .apply { isAccessible = true }
            .newInstance(1, 2, 60_000_000_000L, name) as ExecutorCoroutineDispatcher

    /** The lines of the chain whose coroutine is named [name]: its header, then a frame per line. */
    private fun chainOf(
        text: String,
        name: String,
    ): List<String> {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("coroutine \"$name\"") }
        assertTrue(start >= 0, "a chain for $name: $text")
        val end = (start + 1 until lines.size).firstOrNull { !lines[it].startsWith("  ") } ?: lines.size
        return lines.subList(start, end)
    }
}
