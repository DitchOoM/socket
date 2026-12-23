package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** A program may run where native access is refused outright (JDK 24 and newer). TCP needs none: it only goes without what `tcp-natives` measures. */
class TcpNativeAccessTests {
    @Test
    fun aListenerAndAConnectionOpenWhereNativeAccessIsDenied() {
        if (Runtime.version().feature() < 24) return
        assertEquals(List(2) { "opened" }, answersOfAChild("--illegal-native-access=deny"))
    }

    private fun answersOfAChild(flag: String): List<String> {
        val kept = ManagementFactory.getRuntimeMXBean().inputArguments.filterNot { it.startsWith("--enable-native-access") }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command =
            listOf(java) + kept + flag + listOf("-cp", System.getProperty("java.class.path"), TcpNativeAccessChild::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the child did not exit within $CHILD_SECONDS s:\n${output.joinToString("\n")}")
        }
        val answers = output.filter { it.startsWith(TcpNativeAccessChild.ANSWER) }.map { it.removePrefix(TcpNativeAccessChild.ANSWER) }
        if (answers.isEmpty()) fail("the child exited ${process.exitValue()} without an answer:\n${output.joinToString("\n")}")
        return answers
    }

    private companion object {
        const val CHILD_SECONDS = 60L
    }
}

/** A process with the flag [TcpNativeAccessTests] starts it with: prints what a listener and a connection to it answer, twice. */
internal object TcpNativeAccessChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        repeat(2) {
            val answer = runCatching { runBlocking { openBoth() } }.fold({ "opened" }, { "threw $it" })
            println(ANSWER + answer)
        }
        Runtime.getRuntime().halt(0)
    }

    private suspend fun openBoth() {
        val listener = PlatformTcpListener.allocate()
        val accepted = listener.bindLoopback()
        try {
            val client =
                TcpConnection
                    .connect(Dial("127.0.0.1", listener.port().number), TcpConfig.client(TransportConfig.Default.leaked()))
                    .orReturn { error("no connection: $it") }
            accepted.first().close()
            client.close()
        } finally {
            listener.close()
        }
    }
}
