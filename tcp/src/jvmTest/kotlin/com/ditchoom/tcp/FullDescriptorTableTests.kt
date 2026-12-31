package com.ditchoom.tcp

import org.junit.Assume
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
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
 * ([RefusedConnection]) and is asserted as such. The second row fills the table before the process opened any socket: its first
 * open is refused, and after the descriptors are freed it opens a listener that serves. In both rows the process afterwards
 * still asks the JDK's management bean and makes a TLS engine. The child JVM runs under a low `ulimit -n`, fills its own table,
 * and ends by itself (see [FullDescriptorTableChild]). Skipped where there is no `sh` (Windows).
 */
class FullDescriptorTableTests {
    /** The child of one row, and the parent's side of their lines. */
    private class Child(
        row: String,
    ) {
        val system: String = System.getProperty("os.name")
        private val process: Process
        private val lines: java.io.BufferedReader
        val seen = StringBuilder()

        init {
            val java = File(System.getProperty("java.home"), "bin/java").path
            val command = "ulimit -n 256 && exec \"\$0\" -cp \"\$1\" com.ditchoom.tcp.FullDescriptorTableChild 90000 \"\$2\""
            val builder = ProcessBuilder("sh", "-c", command, java, System.getProperty("java.class.path"), row).redirectErrorStream(true)
            // A locale whose words are none of the JDK's English ones, where the host has one; the listener does not decide by words.
            builder.environment()["LC_ALL"] = "de_DE.UTF-8"
            process = builder.start()
            lines = process.inputStream.bufferedReader()
        }

        fun next(word: String): String {
            while (true) {
                val line =
                    lines.readLine() ?: run {
                        // The pipe is closed: the child is gone, and its exit code and everything it said (its stderr is merged in) is the evidence.
                        val code = if (process.waitFor(10, TimeUnit.SECONDS)) process.exitValue().toString() else "still running"
                        val watchdog = FullDescriptorTableChild.WATCHDOG_EXIT
                        error("the child ended before $word (exit code $code, $watchdog = its watchdog): $seen")
                    }
                seen.appendLine(line)
                if (line.startsWith(word)) return line
                if (line.startsWith("Exception")) {
                    // The stack follows the line, and the child ends after it (or its watchdog ends it): all of it is the evidence.
                    seen.append(lines.readText())
                    error("the child failed: $seen")
                }
            }
        }

        fun say(word: String) {
            process.outputStream.write("$word\n".toByteArray())
            process.outputStream.flush()
        }

        fun connect(port: Int) = Socket().also { it.connect(InetSocketAddress("127.0.0.1", port), 10_000) }

        fun servedPort() = next("SERVED ").removePrefix("SERVED ").toInt()

        fun port() = next("PORT ").removePrefix("PORT ").toInt()

        /** The management bean answers and a TLS engine is made in the same process. */
        fun assertTheJdkStillWorks() {
            assertEquals("JMX true", next("JMX "), "$seen")
            assertEquals("TLS true", next("TLS "), "$seen")
        }

        /** Linux reads a refusal by errno from a table built when a socket was opened; Darwin's libc has one language and no table. */
        fun assertTheTableIsThere() = assertEquals(if (system == "Linux") "TABLE Built" else "TABLE NotLocalized", next("TABLE "), "$seen")

        fun <T> use(block: Child.() -> T) {
            try {
                block()
            } finally {
                process.destroy()
            }
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the child ends by itself")
        }
    }

    @Test
    fun aListenerWhoseProcessRanOutOfDescriptorsServesTheNextClientOnceOneIsFree() {
        Assume.assumeFalse(NO_TABLE_TO_FILL, System.getProperty("os.name").startsWith("Windows"))
        Child(FullDescriptorTableChild.BOUND_FIRST).use {
            val refused = if (system.startsWith("Mac")) RefusedConnection.ClosedBySystem else RefusedConnection.StaysQueued
            val port = port()
            next("FULL")
            // The kernel completes this handshake; the child's accept has no descriptor for it.
            connect(port).use { first ->
                // The first refusal of this process: it is mapped (a full descriptor table, by errno or by its words) without loading anything.
                assertContains(next("REFUSED"), "DescriptorsExhausted", message = "$seen")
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
            say("TLS")
            assertTheTableIsThere()
            assertTheJdkStillWorks()
            say("END")
        }
    }

    @Test
    fun aProcessWhoseTableWasFullBeforeItsFirstSocketOpensOneOnceDescriptorsAreFree() {
        Assume.assumeFalse(NO_TABLE_TO_FILL, System.getProperty("os.name").startsWith("Windows"))
        Child(FullDescriptorTableChild.FULL_FIRST).use {
            next("FULL")
            // The first open of this process meets the full table: it is refused, and nothing was loaded for it.
            assertContains(next("OPEN"), "DescriptorsExhausted", message = "$seen")
            say("FREE")
            next("FREED")
            say("TLS")
            next("TABLE ")
            assertTheJdkStillWorks()
            say("OPEN")
            val port = port()
            // The table is built at this open, the first with descriptors to spare.
            assertTheTableIsThere()
            assertTheJdkStillWorks()
            connect(port).use { client ->
                assertEquals(client.localPort, servedPort(), "the listener opened after the shortage serves: $seen")
            }
            say("END")
        }
    }

    /** The accepted connection's own needs meet the full table, not its accept: a loop that runs takes it, and the listener serves on. */
    @Test
    fun aListenerServesOnWhileEachConnectionTakesTheLastDescriptor() {
        Assume.assumeFalse(NO_TABLE_TO_FILL, System.getProperty("os.name").startsWith("Windows"))
        Child(FullDescriptorTableChild.ONE_FOR_THE_CONNECTION).use {
            val port = port()
            next("ONE")
            repeat(3) {
                connect(port).use { client ->
                    assertEquals(client.localPort, servedPort(), "$seen")
                    assertEquals(-1, client.getInputStream().read(), "$seen")
                }
                // Our end is closed now, so the child gives the descriptor back; Darwin closes a client that comes before it has.
                next("FREED")
            }
            say("END")
        }
    }

    /** A socket whose loop cannot be made is closed, and its opener hears the shortage by its name. */
    @Test
    fun aDialAndABindWithNoDescriptorLeftForTheirLoopSaySoAndKeepNone() {
        Assume.assumeFalse(NO_TABLE_TO_FILL, System.getProperty("os.name").startsWith("Windows"))
        Child(FullDescriptorTableChild.NONE_FOR_THE_LOOP).use {
            for (word in listOf("DIAL", "BIND")) {
                assertContains(next(word), "DescriptorsExhausted", message = "$seen")
                assertEquals("LEFT 1", next("LEFT"), "the socket was left open: $seen")
            }
        }
    }
}

/** Why these tests end as skipped on Windows: a handle there has no table of a few thousand places that a child process can be made to fill. */
private const val NO_TABLE_TO_FILL = "Windows has no limit of descriptors a test can fill (a process holds handles by the million)"
