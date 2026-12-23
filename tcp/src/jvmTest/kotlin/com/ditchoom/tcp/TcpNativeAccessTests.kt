package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testshared.ChildJvm
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** A program may run where native access is refused outright (JDK 24 and newer). TCP needs none: it only goes without what `tcp-natives` measures. */
class TcpNativeAccessTests {
    @Test
    fun aListenerAndAConnectionOpenWhereNativeAccessIsDenied() {
        if (Runtime.version().feature() < 24) return
        assertEquals(List(2) { "opened" }, answersOfAChild("--illegal-native-access=deny"))
    }

    private fun answersOfAChild(flag: String): List<String> =
        ChildJvm.answers(TcpNativeAccessChild::class.java, TcpNativeAccessChild.ANSWER, listOf(flag))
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
