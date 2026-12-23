@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.SocketChannel
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The libc texts behind a JDK socket exception, built in this module without `:tcp-natives`. */
class HostErrnoTableTests {
    init {
        // As before a socket is opened: reading the table never builds it.
        prepareHostErrnoTable(
            com.ditchoom.io.OffCaller
                .vouchedOwnThread(),
        )
    }

    private val linux = System.getProperty("os.name") == "Linux"
    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /**
     * Whether this run has the JDK 21 classes. The JDK's version does not say it: the JNI lane on JDK 21 runs the base classes, as a
     * JDK 17 consumer gets them. The build states which ones it put on the classpath.
     */
    private val ffm =
        when (val backend = System.getProperty("quiche.expectedJvmBackend")) {
            "ffm" -> true
            "jni" -> false
            else -> error("the build must name the backend under test in quiche.expectedJvmBackend, was $backend")
        }

    @Test
    fun theJdk21ClassesBuildTheTableFromLibcOnLinux() {
        if (!linux || !ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Built>(table, "FFM strerror_r must build the table on Linux with the JDK 21 classes: $table")
        // The JDK's own text for these errnos, in this process's locale (English where no catalog is installed).
        val refused = libcText(JdkErrnoTable.ECONNREFUSED)
        assertEquals(JdkErrnoTable.ECONNREFUSED, table.errnoOf(refused))
        assertEquals(JdkErrnoTable.ECONNREFUSED, table.errnoOf("$refused (Connection refused)"))
        assertEquals(JdkErrnoTable.NO_ERRNO, table.errnoOf("not an errno text"))
    }

    @Test
    fun descriptorExhaustionIsReadFromTheTable() {
        if (!linux || !ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Built>(table)
        val emfile = libcText(JdkErrnoTable.EMFILE)
        val enfile = libcText(JdkErrnoTable.ENFILE)
        assertEquals(JdkErrnoTable.EMFILE, table.errnoOf(emfile))
        assertEquals(JdkErrnoTable.ENFILE, table.errnoOf(enfile))
    }

    @Test
    fun theBaseClassesHaveNoTableOnLinuxAndNameWhy() {
        if (!linux || ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Unavailable>(table)
        assertTrue(table.reason.isNotEmpty())
        assertEquals(JdkErrnoTable.NO_ERRNO, table.errnoOf("Too many open files"))
    }

    @Test
    fun otherHostsAreNotLocalized() {
        if (linux || windows) return
        assertEquals(JdkErrnoTable.NotLocalized, hostErrnoTable())
    }

    @Test
    fun theWindowsTableHoldsTheSystemsWordsForTheWinsockErrors() {
        if (!windows || !ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Built>(table)
        // The words are the system's, in its language; the JDK's refused connect is its own English text ("Connection refused: connect"),
        // which the mapping reads as English whatever the table says. English Windows only: no other language has been tried.
        if (Locale.getDefault().language == "en") {
            assertEquals(JdkErrnoTable.EMFILE, table.errnoOf("Too many open sockets: bind"))
            assertEquals(JdkErrnoTable.ECONNRESET, table.errnoOf("An existing connection was forcibly closed by the remote host: read"))
        }
    }

    @Test
    fun theBaseClassesHaveNoTableOnWindowsAndNameWhy() {
        if (!windows || ffm) return
        assertEquals(JdkErrnoTable.NotLocalized, hostErrnoTable())
    }

    @Test
    fun theJdksOwnRefusedConnectMessageIsFoundInTheTableInThisLocale() {
        if (!linux || !ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Built>(table)
        val message = refusedConnectMessage()
        // Under a translated LC_ALL (SOCKET_EXPECT_TRANSLATED_LOCALE=1, set by CI's locale step) the JDK's words are not English:
        // a run that was meant to prove the translated path and saw English would pass on the English table alone.
        if (System.getenv("SOCKET_EXPECT_TRANSLATED_LOCALE") == "1") {
            assertNotEquals("Connection refused", message.substringBefore(" ("), "the translated locale did not reach the JDK: $message")
        }
        assertEquals(JdkErrnoTable.ECONNREFUSED, table.errnoOf(message), "the table does not hold the JDK's own words: $message")
    }

    /** The text libc gives [errno] in this process's locale: English when the JDK's own words are English, else asked of the same libc in a child with this environment. */
    private fun libcText(errno: Int): String {
        val english =
            when (errno) {
                JdkErrnoTable.ECONNREFUSED -> "Connection refused"
                JdkErrnoTable.EMFILE -> "Too many open files"
                JdkErrnoTable.ENFILE -> "Too many open files in system"
                else -> error("no English text for $errno")
            }
        if (refusedConnectMessage().substringBefore(" (") == "Connection refused") return english
        val script = "import locale, os; locale.setlocale(locale.LC_ALL, ''); print(os.strerror($errno), end='')"
        val process = ProcessBuilder("python3", "-c", script).redirectErrorStream(true).start()
        val text = process.inputStream.readBytes().toString(Charsets.UTF_8)
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "python3 strerror($errno) failed: $text" }
        return text
    }

    private fun refusedConnectMessage(): String {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        try {
            SocketChannel.open().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port)) }
        } catch (e: java.io.IOException) {
            return e.message.orEmpty()
        }
        error("a connect to a closed loopback port succeeded")
    }
}
