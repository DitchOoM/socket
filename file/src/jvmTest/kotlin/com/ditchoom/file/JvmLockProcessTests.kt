package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Another process: takes the lock of its first argument, does what a program does beside it, says so, and stays until it is killed. */
object LockChild {
    @JvmStatic
    fun main(args: Array<String>) =
        runBlocking {
            val dir = FilePath.of(args[0]).fold({ it }, { error("$it") })
            val fs = FileSystem.System
            val first = fs.lock(dir).fold({ it }, { error("$it") })
            // Each of these would end a POSIX lock that sat on the data, or that a second try opened the lock file for.
            val second = fs.lock(dir).fold({ it }, { error("$it") })
            fs.append(dir.resolve("data").fold({ it }, { error("$it") })) { Outcome.Ok }.fold({ }, { error("$it") })
            println("CHILD $first / $second")
            System.`in`.read()
            Unit
        }
}

/** The lock against real processes, killed with SIGKILL by their process handle. */
class JvmLockProcessTests {
    private val fs = FileSystem.System

    private fun dir(): Path =
        Files.createTempDirectory("lock-process").also { d ->
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    d.toFile().deleteRecursively()
                },
            )
        }

    private fun path(p: Path): FilePath = FilePath.of(p.toString()).fold({ it }, { error("$it") })

    private suspend fun ask(p: Path): LockAnswer = fs.lock(path(p)).fold({ it }, { error("$it") })

    private fun child(dir: Path): Pair<Process, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), LockChild::class.java.name, dir.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        val said =
            process.inputStream
                .bufferedReader()
                .lineSequence()
                .firstOrNull { it.startsWith("CHILD ") }
        return process to (said ?: error("the child ended with ${process.waitFor()}"))
    }

    @Test
    fun aLockLastsAsLongAsItsProcessAndEndsWithItsDeath() =
        runBlocking {
            val dir = dir()
            val (process, said) = child(dir)
            try {
                kotlin.test.assertEquals("CHILD LockAnswer.Held(FileLock(path=$dir)) / LockAnswer.HeldByAnother", said)
                assertSame(LockAnswer.HeldByAnother, ask(dir))
            } finally {
                process.destroyForcibly().waitFor()
            }
            val mine = assertIs<LockAnswer.Held>(ask(dir)).lock
            val (other, refused) = child(dir)
            other.destroyForcibly().waitFor()
            kotlin.test.assertEquals("CHILD LockAnswer.HeldByAnother / LockAnswer.HeldByAnother", refused)
            mine.release()
        }

    @Test
    fun aTryAgainstALockThisJvmTookWithoutTheEngineLeavesThatLockInPlace() =
        runBlocking {
            val dir = dir()
            val file = dir.resolve(".lock")
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { foreign ->
                val lock = foreign.tryLock()
                kotlin.test.assertNotNull(lock)
                repeat(2) { assertSame(LockAnswer.HeldByAnother, ask(dir)) }
                val (process, said) = child(dir)
                process.destroyForcibly().waitFor()
                kotlin.test.assertEquals("CHILD LockAnswer.HeldByAnother / LockAnswer.HeldByAnother", said)
            }
            assertIs<LockAnswer.Held>(ask(dir)).lock.release()
        }

    @Test
    fun aLockFileDeletedByItsHolderMakesRoomForAFreshOne() =
        runBlocking {
            val dir = dir()
            val first = assertIs<LockAnswer.Held>(ask(dir)).lock
            Files.delete(dir.resolve(".lock"))
            first.release()
            val next = assertIs<LockAnswer.Held>(ask(dir)).lock
            assertSame(LockAnswer.HeldByAnother, ask(dir))
            next.release()
        }

    @Test
    fun aSymbolicLinkLeadsToTheSameLock() =
        runBlocking {
            val dir = dir()
            val file = Files.createFile(dir.resolve("data"))
            val link = Files.createSymbolicLink(dir.resolve("link"), file)
            val lock = assertIs<LockAnswer.Held>(ask(link)).lock
            assertSame(LockAnswer.HeldByAnother, ask(file))
            lock.release()
        }
}
