package com.ditchoom.tcp

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the system did with the connection whose accept it refused for want of a descriptor. */
private enum class RefusedConnection {
    /** Linux: it stays in the listener's queue and is accepted once a descriptor is free. */
    StaysQueued,

    /** Darwin: `accept` took it off the queue before it asked for the descriptor, and closed it. Its client reads the end of the stream. */
    ClosedBySystem,
}

/**
 * A real listener in a process with no descriptor left. The order is forced: a client connects while the table is full, and the
 * descriptors are freed only after the child's observer heard the refused accept (`REFUSED`), so the accept met the full table on
 * every run. Then a second client connects and the listener serves it. What became of the first client is the system's doing
 * ([RefusedConnection]) and is asserted as such. The child JVM runs under a low `ulimit -n`, fills its own table, and ends by itself
 * (see [FullDescriptorTableChild]). Skipped where there is no `sh` (Windows).
 */
class FullDescriptorTableTests {
    @Test
    fun aListenerWhoseProcessRanOutOfDescriptorsServesTheNextClientOnceOneIsFree() {
        val system = System.getProperty("os.name")
        if (system.startsWith("Windows")) return
        val refused = if (system.startsWith("Mac")) RefusedConnection.ClosedBySystem else RefusedConnection.StaysQueued
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = "ulimit -n 256 && exec \"\$0\" -cp \"\$1\" com.ditchoom.tcp.FullDescriptorTableChild 90000"
        val builder = ProcessBuilder("sh", "-c", command, java, System.getProperty("java.class.path")).redirectErrorStream(true)
        // A locale whose words are none of the JDK's English ones, where the host has one; the listener does not decide by words.
        builder.environment()["LC_ALL"] = "de_DE.UTF-8"
        val child = builder.start()
        val lines = child.inputStream.bufferedReader()
        try {
            val seen = StringBuilder()

            fun next(word: String): String {
                while (true) {
                    val line =
                        lines.readLine() ?: run {
                            // The pipe is closed: the child is gone, and its exit code and everything it said (its stderr is merged in) is the evidence.
                            val code = if (child.waitFor(10, TimeUnit.SECONDS)) child.exitValue().toString() else "still running"
                            val watchdog = FullDescriptorTableChild.WATCHDOG_EXIT
                            error("the child ended before $word (exit code $code, $watchdog = its watchdog): $seen")
                        }
                    seen.appendLine(line)
                    if (line.startsWith(word)) return line
                    check(!line.startsWith("Exception")) { "the child failed: $seen" }
                }
            }

            fun say(word: String) {
                child.outputStream.write("$word\n".toByteArray())
                child.outputStream.flush()
            }

            fun connect(port: Int) = Socket().also { it.connect(InetSocketAddress("127.0.0.1", port), 10_000) }

            fun servedPort() = next("SERVED ").removePrefix("SERVED ").toInt()
            val port = next("PORT ").removePrefix("PORT ").toInt()
            next("FULL")
            // The kernel completes this handshake; the child's accept has no descriptor for it.
            connect(port).use { first ->
                next("REFUSED")
                when (refused) {
                    RefusedConnection.ClosedBySystem -> {
                        assertEquals(-1, first.getInputStream().read(), "the system closed the connection whose accept it refused: $seen")
                        say("FREE")
                        next("FREED")
                    }
                    RefusedConnection.StaysQueued -> {
                        say("FREE")
                        next("FREED")
                        assertEquals(first.localPort, servedPort(), "the connection that waited in the queue is served first: $seen")
                    }
                }
                connect(port).use { second ->
                    assertEquals(second.localPort, servedPort(), "the client that came after the shortage is served: $seen")
                }
            }
            say("END")
        } finally {
            child.destroy()
        }
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child ends by itself")
    }
}
