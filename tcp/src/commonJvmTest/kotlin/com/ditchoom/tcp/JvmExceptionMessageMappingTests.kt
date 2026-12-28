package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.WindowsErrnoTable
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [wrapJvmException] classifies a bare IOException by its message, and each OS words the same
 * errno differently. These pin the wordings CI has actually seen, so a host this suite does not
 * run on (Windows, from a Mac) still has its mapping checked on every JVM lane.
 */
class JvmExceptionMessageMappingTests {
    @Test
    fun aPosixResetIsConnectionReset() {
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(
                wrapJvmException(
                    IOException("Connection reset by peer"),
                    WhileDialing.Not(SocketOperation.Read),
                    host = JvmHost.Other,
                    errnos = JdkErrnoTable.NotLocalized,
                ),
            ).failure,
        )
    }

    @Test
    fun aBrokenPipeIsBrokenPipe() {
        assertIs<TransportFailure.Closed.BrokenPipe>(
            assertIs<TransportException>(
                wrapJvmException(
                    IOException("Broken pipe"),
                    WhileDialing.Not(SocketOperation.Read),
                    host = JvmHost.Other,
                    errnos = JdkErrnoTable.NotLocalized,
                ),
            ).failure,
        )
    }

    @Test
    fun aWordIsNotACloseWithoutAType() {
        // J15: no Unix JDK path writes "closed" for a local close (those are AsynchronousCloseException / ClosedChannelException).
        assertIs<IoFault.Unmapped>(
            assertIs<TransportException>(
                wrapJvmException(
                    IOException("Socket closed"),
                    WhileDialing.Not(SocketOperation.Read),
                    host = JvmHost.Other,
                    errnos = JdkErrnoTable.NotLocalized,
                ),
            ).failure,
        )
    }

    @Test
    fun aTypedLocalCloseStaysClosed() {
        assertIs<ClosedFault>(
            assertIs<TransportException>(
                wrapJvmException(java.nio.channels.ClosedChannelException(), WhileDialing.Not(SocketOperation.Read)),
            ).failure,
        )
    }

    @Test
    fun onWindowsTheSystemsWordsAreNotReadAndTheMessageIsKeptAsDetail() {
        // These come from FormatMessage (SocketDispatcher.c:78,138,188,274, Net.c:283, SocketDispatcher.c:286): the user's language.
        for (text in listOf(
            "An existing connection was forcibly closed by the remote host",
            "An established connection was aborted by the software in your host machine",
            "The remote computer refused the network connection",
            "Broken pipe",
            "Socket closed",
            // The Unix JDK's wording, not the Windows JDK's: no Windows path writes it.
            "Network is unreachable (connect failed)",
            // A translation of a table text is not the table's text.
            "Das Netzwerk ist nicht erreichbar: connect",
        )) {
            val failure =
                assertIs<TransportException>(
                    wrapJvmException(
                        IOException(text),
                        WhileDialing.Not(SocketOperation.Read),
                        host = JvmHost.Windows,
                        errnos = JdkErrnoTable.Unavailable("JDK 17"),
                    ),
                ).failure
            val unmapped = assertIs<IoFault.Unmapped>(failure, text)
            assertEquals(PlatformDetail.Text(text), unmapped.platform)
            assertEquals(PlatformCode.Jdk("java.io.IOException"), unmapped.code)
        }
        // A type still names the error.
        assertIs<TransportFailure.Connect.HostUnreachable>(
            assertIs<TransportException>(
                wrapJvmException(java.net.NoRouteToHostException("anything"), dialing, JvmHost.Windows),
            ).failure,
        )
    }

    /** Every Winsock error that says a connection is gone, on its reads, writes and shutdowns, by its number and not by its words. */
    @Test
    fun onWindowsAnOpenConnectionThatIsGoneIsNamedByItsNumberInAnyLanguage() {
        val table = WindowsErrnoTable.build { winsock -> "Winsock-Fehler Nummer $winsock.\r\n" }
        val said =
            listOf(
                10050 to LossKind.NetworkGone, // WSAENETDOWN
                10051 to LossKind.PeerUnanswered, // WSAENETUNREACH
                10052 to LossKind.PeerUnanswered, // WSAENETRESET
                10053 to LossKind.DestroyedByOs, // WSAECONNABORTED
                10060 to LossKind.PeerUnanswered, // WSAETIMEDOUT
                10064 to LossKind.PeerUnanswered, // WSAEHOSTDOWN
                10065 to LossKind.PeerUnanswered, // WSAEHOSTUNREACH
            )
        for (site in listOf(SocketOperation.Read, SocketOperation.Write, SocketOperation.Shutdown)) {
            fun failureOf(winsock: Int) =
                wrapJvmException(IOException("Winsock-Fehler Nummer $winsock"), WhileDialing.Not(site), JvmHost.Windows, table).failure
            for ((winsock, why) in said) {
                assertEquals(why, assertIs<TransportFailure.Closed.LinkLost>(failureOf(winsock), "$site $winsock").why, "$site $winsock")
            }
            assertIs<TransportFailure.Closed.ConnectionReset>(failureOf(10054), "$site")
        }
    }

    @Test
    fun onWindowsTheJdksFixedResetsAreRead() {
        // SocketChannelImpl.java:399 (a read), SocketDispatcher.c:186,272 (a write) and net_util_md.c:64 + 167 (a call's NET_ThrowNew).
        for (text in listOf("Connection reset", "Connection reset by peer", "Connection reset by peer: shutdown")) {
            val failure =
                assertIs<TransportException>(
                    wrapJvmException(IOException(text), WhileDialing.Not(SocketOperation.Read), host = JvmHost.Windows),
                ).failure
            assertIs<TransportFailure.Closed.ConnectionReset>(failure, text)
        }
    }

    @Test
    fun onWindowsTheJdksFixedTableTextsAreRead() {
        // NET_ThrowNew writes "<winsock_errors text>: <call>" (net_util_md.c:56-100,167): the same English in every display language.
        assertIs<TransportFailure.Connect.NetworkUnreachable>(
            assertIs<TransportException>(
                wrapJvmException(java.net.SocketException("Network is unreachable: connect"), dialing, JvmHost.Windows),
            ).failure,
        )
        assertIs<TransportFailure.Connect.NetworkUnreachable>(
            assertIs<TransportException>(
                wrapJvmException(java.net.SocketException("Network is unreachable: getsockopt"), dialing, JvmHost.Windows),
            ).failure,
        )
        assertEquals(
            LossKind.DestroyedByOs,
            assertIs<TransportFailure.Closed.LinkLost>(
                assertIs<TransportException>(
                    wrapJvmException(
                        java.net.SocketException("Software caused connection abort: shutdown"),
                        WhileDialing.Not(SocketOperation.Read),
                        host = JvmHost.Windows,
                    ),
                ).failure,
            ).why,
        )
        for (text in listOf("Host is down: shutdown", "No route to host: shutdown", "Connection timed out: shutdown")) {
            assertEquals(
                LossKind.PeerUnanswered,
                assertIs<TransportFailure.Closed.LinkLost>(
                    assertIs<TransportException>(
                        wrapJvmException(IOException(text), WhileDialing.Not(SocketOperation.Read), host = JvmHost.Windows),
                    ).failure,
                ).why,
                text,
            )
        }
    }

    @Test
    fun theTableTextsNoArmReadsStayDetailOnWindows() {
        // "Permission denied" and "Invalid argument" arms are Linux-sourced (L18, L23b): not extended to Windows.
        for (text in listOf("Permission denied: connect", "Invalid argument: connect")) {
            val failure = assertIs<TransportException>(wrapJvmException(IOException(text), dialing, JvmHost.Windows)).failure
            assertIs<IoFault.Unmapped>(failure, text)
        }
    }

    @Test
    fun otherHostsKeepTheEnglishPhrasesWhereNoTableExists() {
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(
                wrapJvmException(
                    IOException("Connection reset by peer"),
                    WhileDialing.Not(SocketOperation.Read),
                    host = JvmHost.Other,
                    errnos = JdkErrnoTable.NotLocalized,
                ),
            ).failure,
        )
    }

    private val dialing = WhileDialing.To(Dialed.Target(Dial("h", 1)))

    // glibc's German catalog words, as a Linux JVM under de_DE.UTF-8 would build the table.
    private val german =
        JdkErrnoTable.Built(
            arrayOf(
                "Die Operation ist nicht erlaubt",
                "Keine Berechtigung",
                "Datenübergabe unterbrochen (Pipe)",
                "Das Netzwerk ist nicht erreichbar",
                "Verbindungsaufbau abgebrochen",
                "Verbindung wurde vom Kommunikationspartner zurückgesetzt",
                "Zeitüberschreitung der Verbindung",
                "Verbindungsaufbau abgelehnt",
                "Der Host ist ausgefallen",
                "Zu dem Host gibt es keine Route",
                "Das Netzwerk ist nicht aktiv",
            ),
            intArrayOf(
                JdkErrnoTable.EPERM,
                JdkErrnoTable.EACCES,
                JdkErrnoTable.EPIPE,
                JdkErrnoTable.ENETUNREACH,
                JdkErrnoTable.ECONNABORTED,
                JdkErrnoTable.ECONNRESET,
                JdkErrnoTable.ETIMEDOUT,
                JdkErrnoTable.ECONNREFUSED,
                JdkErrnoTable.EHOSTDOWN,
                JdkErrnoTable.EHOSTUNREACH,
                JdkErrnoTable.ENETDOWN,
            ),
        )

    private fun mapped(
        ex: IOException,
        context: WhileDialing = WhileDialing.Not(SocketOperation.Read),
        table: JdkErrnoTable = german,
    ) = assertIs<TransportException>(wrapJvmException(ex, context, JvmHost.Other, table)).failure

    @Test
    fun theTableFindsTheErrnoOfATranslatedMessageWithOrWithoutTheJdkSuffix() {
        assertEquals(JdkErrnoTable.ECONNREFUSED, german.errnoOf("Verbindungsaufbau abgelehnt"))
        assertEquals(JdkErrnoTable.ECONNREFUSED, german.errnoOf("Verbindungsaufbau abgelehnt (connect failed)"))
        assertEquals(JdkErrnoTable.NO_ERRNO, german.errnoOf("Verbindungsaufbau abgelehnte Sache"))
        assertEquals(JdkErrnoTable.NO_ERRNO, german.errnoOf("Connection refused"))
        assertEquals(JdkErrnoTable.NO_ERRNO, german.errnoOf(""))
    }

    @Test
    fun aTranslatedRefusalIsRefused() {
        assertIs<TransportFailure.Connect.Refused>(
            mapped(java.net.ConnectException("Verbindungsaufbau abgelehnt (connect failed)"), dialing),
        )
    }

    @Test
    fun aTranslatedConnectTimeoutIsATimeout() {
        assertIs<TransportFailure.Connect.OsTimedOut>(
            mapped(java.net.ConnectException("Zeitüberschreitung der Verbindung (connect failed)"), dialing),
        )
    }

    @Test
    fun aTranslatedUnreachableIsUnreachable() {
        assertIs<TransportFailure.Connect.NetworkUnreachable>(
            mapped(java.net.SocketException("Das Netzwerk ist nicht erreichbar (connect failed)"), dialing),
        )
        assertIs<TransportFailure.Connect.HostUnreachable>(mapped(java.net.ConnectException("Zu dem Host gibt es keine Route"), dialing))
    }

    /** ENETDOWN is this device's own network: no way out at a connect, and on an open link the network went, which nobody had to wait for. */
    @Test
    fun aNetworkThatIsDownIsNoUnnamedErrorInAnyLanguage() {
        for ((words, table) in listOf("Network is down" to JdkErrnoTable.NotLocalized, "Das Netzwerk ist nicht aktiv" to german)) {
            assertIs<TransportFailure.Connect.NetworkUnreachable>(mapped(java.net.SocketException(words), dialing, table), words)
            val lost = assertIs<TransportFailure.Closed.LinkLost>(mapped(IOException(words), table = table), words)
            assertEquals(LossKind.NetworkGone, lost.why, words)
        }
    }

    @Test
    fun aTranslatedReadWriteErrorMapsLikeItsEnglishTwin() {
        assertIs<TransportFailure.Closed.ConnectionReset>(mapped(IOException("Verbindung wurde vom Kommunikationspartner zurückgesetzt")))
        assertIs<TransportFailure.Closed.BrokenPipe>(mapped(IOException("Datenübergabe unterbrochen (Pipe)")))
        assertIs<TransportFailure.Closed.LinkLost>(mapped(IOException("Zeitüberschreitung der Verbindung")))
        assertIs<TransportFailure.Closed.LinkLost>(mapped(IOException("Verbindungsaufbau abgebrochen")))
        assertIs<TransportFailure.Closed.LinkLost>(mapped(IOException("Der Host ist ausgefallen")))
    }

    @Test
    fun aTranslatedPermissionErrorIsAccessDeniedOnlyWhileDialing() {
        assertIs<TransportFailure.Connect.AccessDenied>(mapped(IOException("Keine Berechtigung"), dialing))
        assertIs<IoFault.Unmapped>(mapped(IOException("Keine Berechtigung")))
    }

    @Test
    fun aMissingTableIsNamedInTheFailureDetail() {
        val failure =
            mapped(IOException("Verbindungsaufbau abgelehnt"), table = JdkErrnoTable.Unavailable("tcpnat is not on the classpath"))
        assertIs<IoFault.Unmapped>(failure)
        val text = failure.description
        assertTrue(text.contains("errno table unavailable: tcpnat is not on the classpath"), text)
    }

    @Test
    fun aHostWithoutTranslationKeepsTheEnglishArms() {
        assertIs<TransportFailure.Connect.Refused>(
            mapped(java.net.ConnectException("Connection refused (connect failed)"), dialing, JdkErrnoTable.NotLocalized),
        )
    }
}
