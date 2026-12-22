package com.ditchoom.tcp

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A real listener in a process with no descriptor left: a client connects while the table is full, descriptors are freed, and the
 * listener serves that client. The child JVM runs under a low `ulimit -n`, fills its own table, and ends by itself (see
 * [FullDescriptorTableChild]). Skipped where there is no `sh` (Windows).
 */
class FullDescriptorTableTests {
    @Test
    fun aListenerWhoseProcessRanOutOfDescriptorsServesTheNextClientOnceOneIsFree() {
        if (System.getProperty("os.name").startsWith("Windows")) return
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
            val port = next("PORT ").removePrefix("PORT ").toInt()
            next("FULL")
            // The kernel completes this handshake; the child's accept finds no descriptor for it until some are freed.
            Socket().use { client ->
                client.connect(InetSocketAddress("127.0.0.1", port), 10_000)
                child.outputStream.write("FREE\n".toByteArray())
                child.outputStream.flush()
                next("SERVED")
            }
        } finally {
            child.destroy()
        }
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child ends by itself")
    }
}
