package com.ditchoom.socket.tools.heap

import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.sun.management.HotSpotDiagnosticMXBean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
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
