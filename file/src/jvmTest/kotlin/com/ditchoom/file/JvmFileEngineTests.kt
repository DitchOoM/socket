@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.path.InvalidPath
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What only a real disk and the real lane can show: descriptors, a full lane, a file cut while it is read, links, rights. */
class JvmFileEngineTests {
    private val fs = FileSystem.System

    private fun dir(): Path = Files.createTempDirectory("file-engine").also { it.toFile().deleteOnExit() }

    private fun path(p: Path): FilePath = FilePath.of(p.toString()).fold({ it }, { error("$it") })

    private fun targetOf(descriptor: Path): String? =
        try {
            Files.readSymbolicLink(descriptor).toString()
        } catch (_: NoSuchFileException) {
            // swallowed-cause-ok: a descriptor that closed since it was listed, the listing's own among them, is not open
            null
        }

    /**
     * The files at or under [dir] this process has open, as the system names them. Not the process's count of descriptors: the JVM opens and
     * closes files of its own while a test runs. None on a system that has neither way to ask (Windows).
     */
    private fun openUnder(dir: Path): List<String>? {
        val real = dir.toRealPath().toString()
        val linux = Path.of("/proc/self/fd")
        val names =
            when {
                Files.isDirectory(linux) ->
                    Files.newDirectoryStream(linux).use { all -> all.mapNotNull(::targetOf) }
                Files.isExecutable(LSOF) ->
                    ProcessBuilder(LSOF.toString(), "-p", ProcessHandle.current().pid().toString(), "-Fn")
                        .redirectErrorStream(true)
                        .start()
                        .inputStream
                        .bufferedReader()
                        .useLines { lines -> lines.filter { it.startsWith("n") }.map { it.substring(1) }.toList() }
                else -> return null
            }
        return names.filter { it == real || it.startsWith("$real/") }
    }

    @Test
    fun noDescriptorIsLeftAfterOpensClosesFailuresAndCancels() =
        runBlocking {
            val d = dir()
            // Windows has no equivalent in the JDK, so the leak is checked on the Unix hosts.
            assumeTrue("this system has no way to ask which files a process has open", openUnder(d) != null)
            val file = path(d.resolve("f"))
            fs.write(file) { write(FilePosition.Start, "x".toReadBuffer()) }.fold({ }, { error("$it") })
            repeat(5_000) {
                fs.read(file) { size() }.fold({ }, { error("$it") })
                fs.write(file) { truncate(1.bytes) }.fold({ }, { error("$it") })
                fs.append(file) { append("y".toReadBuffer()) }.fold({ }, { error("$it") })
                fs.read(path(d.resolve("missing"))) { Outcome.Ok }.fold({ error("opened a missing file") }, { })
                fs.read(path(d)) { Outcome.Ok }.fold({ error("opened a directory") }, { })
                // A block that throws, and a block cancelled while it runs.
                try {
                    fs.read<Unit>(file) { error("boom") }
                } catch (_: IllegalStateException) {
                }
            }
            val inside = CompletableDeferred<Unit>()
            val job =
                async {
                    fs.read<Unit>(file) {
                        inside.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                }
            inside.await()
            assertEquals(1, openUnder(d)?.size, "the file a block has open is seen")
            job.cancelAndJoin()
            assertEquals(emptyList(), openUnder(d), "files left open")
        }

    @Test
    fun aFullLaneAnswersBusyAndTheCallsInsideStillFinish() =
        runBlocking {
            val pool = Executors.newFixedThreadPool(1)
            try {
                val lane = FileLane(pool.asCoroutineDispatcher(), capacity = 1)
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val first =
                    async(kotlinx.coroutines.Dispatchers.Default) {
                        lane.run {
                            started.countDown()
                            release.await()
                            Outcome.ok(1)
                        }
                    }
                started.await()
                val second = lane.run { Outcome.ok(2) }
                assertSame(FileFailure.Busy, second.fold({ error("ran") }, { it }))
                release.countDown()
                assertEquals(1, first.await().fold({ it }, { error("$it") }))
                assertEquals(0, lane.busy)
                assertEquals(3, lane.run { Outcome.ok(3) }.fold({ it }, { error("$it") }))
            } finally {
                pool.shutdownNow()
            }
        }

    @Test
    fun aFileCutWhileItIsReadEndsTheReadInsteadOfFailingIt() =
        runBlocking {
            val d = dir()
            val file = path(d.resolve("cut"))
            fs.write(file) { write(FilePosition.Start, "0123456789".toReadBuffer()) }.fold({ }, { error("$it") })
            fs
                .read(file) {
                    val into = BufferFactory.Default.allocate(4.bytes)
                    read(FilePosition.Start, into).fold({ assertEquals(4, it.count) }, { error("$it") })
                    Files.write(d.resolve("cut"), ByteArray(2))
                    val rest = BufferFactory.Default.allocate(8.bytes)
                    // Bytes 4.. no longer exist: the end, not an error.
                    assertTrue(read(FilePosition.Start + 4.bytes, rest).fold({ it.isEnd }, { error("$it") }))
                    into.freeIfNeeded()
                    rest.freeIfNeeded()
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aSymbolicLinkIsFollowedAndAFileBehindItIsReadAndWritten() =
        runBlocking {
            val d = dir()
            val target = d.resolve("target")
            Files.write(target, "abc".toByteArray())
            val link = d.resolve("link")
            Files.createSymbolicLink(link, target)
            val size = fs.read(path(link)) { size() }.fold({ it }, { error("$it") })
            assertEquals(3.bytes, size)
            fs.write(path(link)) { write(FilePosition.endOf(size), "d".toReadBuffer()) }.fold({ }, { error("$it") })
            assertEquals("abcd", String(Files.readAllBytes(target)))
            // A listing names the link as what it is, not what it points at.
            var kind: FileKind? = null
            fs.listEach(path(d)) { p, k -> if (p.name == "link") kind = k }.fold({ }, { error("$it") })
            assertEquals(FileKind.Other, kind)
        }

    @Test
    fun aJoinNeverClimbsOutOfItsDirectory() {
        val root = FilePath.of("/srv/data").fold({ it }, { error("$it") })
        assertIs<InvalidPath>(root.resolve("../etc/passwd").fold({ error("joined") }, { it }))
        assertIs<InvalidPath>(root.resolve("a/../../b").fold({ error("joined") }, { it }))
        assertIs<InvalidPath>(root.resolve("/etc/passwd").fold({ error("joined") }, { it }))
    }

    @Test
    fun aFileTheProcessMayNotOpenIsAccessDenied() =
        runBlocking {
            val d = dir()
            val file = d.resolve("secret")
            Files.write(file, "x".toByteArray())
            if (!file.toFile().setReadable(false, false) || file.toFile().canRead()) return@runBlocking // running as root
            assertIs<FileFailure.AccessDenied>(fs.read(path(file)) { Outcome.Ok }.fold({ error("opened") }, { it }))
        }

    @Test
    fun anEntryDeletedDuringTheListingIsLeftOut() =
        runBlocking {
            val d = dir()
            val names = listOf("a", "b", "c")
            for (name in names) Files.createFile(d.resolve(name))
            val seen = ArrayList<FileKind>()
            fs
                .listEach(path(d)) { entry, kind ->
                    seen += kind
                    for (name in names) if (name != entry.name) Files.deleteIfExists(d.resolve(name))
                }.fold({ }, { error("$it") })
            assertEquals(listOf(FileKind.File), seen)
        }

    private companion object {
        val LSOF: Path = Path.of("/usr/sbin/lsof")
    }
}
