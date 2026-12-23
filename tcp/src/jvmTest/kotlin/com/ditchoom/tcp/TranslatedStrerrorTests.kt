package com.ditchoom.tcp

import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A real refused connect, in a child JVM started under a non-English locale: the JDK's message is then glibc's translated
 * `strerror` text, and the library's client must still name the refusal. Linux and Windows (on Windows the JDK's words are `FormatMessage`'s, in
 * the language of the machine, and the child runs under it; the table is the one `FormatMessageW` gives the Winsock errors). Darwin's libc is not
 * localized.
 *
 * The child runs under the first of de_DE, fr_FR, es_ES, ja_JP the host's `locale -a` lists; with none installed it runs under the
 * host's own locale and the message is the English one, so what the test proves then is the table path, and it says so.
 */
class TranslatedStrerrorTests {
    @Test
    fun aRefusedConnectIsRefusedUnderANonEnglishLocale() {
        val host = System.getProperty("os.name").orEmpty()
        if (host != "Linux" && !host.startsWith("Windows")) return
        val locale = installedNonEnglishLocale()
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(java, "-cp", System.getProperty("java.class.path"), RefusedChild::class.java.name)
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        if (locale != null) {
            builder.environment()["LANG"] = locale
            builder.environment()["LC_ALL"] = locale
            builder.environment().remove("LANGUAGE")
        }
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "child did not finish: $output")
        assertEquals(0, process.exitValue(), output)
        println("TranslatedStrerrorTests locale=${locale ?: "none installed (host default)"} child: $output")
        // CI's locale step sets SOCKET_EXPECT_TRANSLATED_LOCALE=1: the JDK's words must then really be translated, or a pass proves nothing.
        if (System.getenv("SOCKET_EXPECT_TRANSLATED_LOCALE") == "1") {
            assertTrue(locale != null, "no translated locale is installed, but this run was meant to use one")
            assertTrue(!output.contains("message=Connection refused"), "the JDK's words are still English: $output")
        }
        assertTrue(output.contains("mapped=Connect.Refused"), output)
        assertTrue(output.contains("table=Built"), output)
    }

    private fun installedNonEnglishLocale(): String? {
        val listed =
            try {
                val p = ProcessBuilder("locale", "-a").redirectErrorStream(true).start()
                val text = p.inputStream.bufferedReader().readText()
                p.waitFor(10, TimeUnit.SECONDS)
                text.lines().map { it.trim() }
            } catch (_: java.io.IOException) {
                emptyList()
            }
        // A locale the run's own environment names (LC_ALL: CI's locale step, or a LOCPATH archive) counts even if `locale -a` omits it.
        System.getenv("LC_ALL")?.takeIf { it.isNotEmpty() && it != "C" && it != "POSIX" && !it.startsWith("en") }?.let { return it }
        return listOf("de_DE.UTF-8", "fr_FR.UTF-8", "es_ES.UTF-8", "ja_JP.UTF-8").firstOrNull { want ->
            listed.any { it.equals(want, true) || it.equals(want.replace("UTF-8", "utf8"), true) }
        }
    }
}

/**
 * The child JVM: dials a loopback port nothing listens on through this library's own client, the path a user takes, and prints what
 * it answered and what table its mapping read. The JDK's own words for the same refusal come from a bare connect made afterwards,
 * which opens nothing the library prepared: they are printed to show the locale was translated.
 */
object RefusedChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val why = kotlinx.coroutines.runBlocking { dialFailure("127.0.0.1", port) }
        val failure = assertIs<Unreachable>(why).why
        val name = if (failure is TransportFailure.Connect.Refused) "Connect.Refused" else failure::class.simpleName
        val message =
            try {
                SocketChannel.open().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port)) }
                "no failure"
            } catch (e: java.io.IOException) {
                e.message
            }
        println("message=$message table=${hostErrnoTable()::class.simpleName} mapped=$name")
    }
}
