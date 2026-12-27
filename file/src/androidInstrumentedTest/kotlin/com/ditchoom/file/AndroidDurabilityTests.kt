package com.ditchoom.file

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs

private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** A fresh directory in the app's own files, on the device's real storage. */
private fun freshDir(): File = Files.createTempDirectory(context.filesDir.toPath(), "file-durable").toFile()

private fun path(file: File): FilePath = FilePath.of(file.path).fold({ it }, { error("$it") })

/** The platform engine keeps the contract the in-memory file system keeps, on a device. */
@RunWith(AndroidJUnit4::class)
class AndroidFileSystemContractTests : FileContract() {
    override suspend fun rig(): FileRig = FileRig(FileSystem.System, path(freshDir()))
}

/** Another process, started by `app_process` from this test's own package: takes the lock and stays until it is killed. */
object AndroidLockChild {
    @JvmStatic
    fun main(args: Array<String>) =
        runBlocking {
            val dir = path(File(args[0]))
            val fs = FileSystem.System
            val first = fs.engine.lock(dir).fold<Any>({ it }, { it })
            val second = fs.engine.lock(dir).fold<Any>({ it }, { it })
            fs.append(dir.resolve("data").fold({ it }, { error("$it") })) { Outcome.Ok }.fold({ }, { error("$it") })
            println("CHILD $first / $second")
            System.`in`.read()
            Unit
        }
}

/** The lock against real processes of the app, killed with SIGKILL, and the measurement of [appendBench] on request. */
@RunWith(AndroidJUnit4::class)
class AndroidDurabilityTests {
    private suspend fun ask(dir: File): Any =
        FileSystem.System.engine
            .lock(path(dir))
            .fold<Any>({ it }, { it })

    private fun child(dir: File): Pair<Process, String> {
        val builder = ProcessBuilder("/system/bin/app_process", "/", AndroidLockChild::class.java.name, dir.path)
        builder.environment()["CLASSPATH"] = InstrumentationRegistry.getInstrumentation().context.packageCodePath
        val process = builder.redirectErrorStream(true).start()
        val lines = ArrayList<String>()
        for (line in process.inputStream.bufferedReader().lineSequence()) {
            if (line.startsWith("CHILD ")) return process to line
            lines += line
        }
        error("the child ended with ${process.waitFor()}: $lines")
    }

    @Test
    fun aLockLastsAsLongAsItsProcessAndEndsWithItsDeath() =
        runBlocking {
            val dir = freshDir()
            val (process, said) = child(dir)
            try {
                assertEquals("CHILD FileLock(path=$dir) / Failure/FileFailure.Locked(path=$dir)", said)
                assertIs<FileFailure.Locked>(ask(dir))
            } finally {
                process.destroyForcibly().waitFor()
            }
            val mine = assertIs<FileLock>(ask(dir))
            val (other, refused) = child(dir)
            other.destroyForcibly().waitFor()
            assertEquals(
                "CHILD Failure/FileFailure.Locked(path=$dir) / Failure/FileFailure.Locked(path=$dir)",
                refused,
            )
            mine.release()
        }

    /** `-Pandroid.testInstrumentationRunnerArguments.fileBench=1` prints the numbers to the log; without it this is not a test. */
    @Test
    fun appendBenchOnRequest() =
        runBlocking {
            if (InstrumentationRegistry.getArguments().getString("fileBench") == null) return@runBlocking
            appendBench("Android API ${android.os.Build.VERSION.SDK_INT}", path(freshDir()))
        }
}
