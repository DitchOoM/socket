package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.IoFault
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
            assertIs<TransportException>(wrapJvmException(IOException("Connection reset by peer"))).failure,
        )
    }

    @Test
    fun aWindowsResetIsConnectionResetNotAGenericClose() {
        // WSAECONNRESET (10054), from Windows JVM Tests on PR #797. Its "closed" used to map to General.
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(
                wrapJvmException(IOException("An existing connection was forcibly closed by the remote host")),
            ).failure,
        )
    }

    @Test
    fun aWindowsLocalAbortIsConnectionResetNotAGenericIoError() {
        // WSAECONNABORTED (10053): Windows words a write on a connection its own stack aborted (the peer reset it first) this way.
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(
                wrapJvmException(IOException("An established connection was aborted by the software in your host machine")),
            ).failure,
        )
    }

    @Test
    fun aBrokenPipeIsBrokenPipe() {
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(wrapJvmException(IOException("Broken pipe"))).failure)
    }

    @Test
    fun aWordIsNotACloseWithoutAType() {
        // J15: no Unix JDK path writes "closed" for a local close (those are AsynchronousCloseException / ClosedChannelException).
        assertIs<IoFault.Platform>(
            assertIs<TransportException>(wrapJvmException(IOException("Socket closed"), host = JvmHost.Other)).failure,
        )
    }

    @Test
    fun aTypedLocalCloseStaysClosed() {
        assertIs<ClosedFault>(assertIs<TransportException>(wrapJvmException(java.nio.channels.ClosedChannelException())).failure)
    }

    @Test
    fun onWindowsOnlyTheTypeAndTheJdksFixedResetAreRead() {
        // The system's words are in the user's language, so no Windows phrase is matched: the message is kept as detail.
        for (text in listOf(
            "An existing connection was forcibly closed by the remote host",
            "An established connection was aborted by the software in your host machine",
            "The remote computer refused the network connection",
            "Connection reset by peer",
            "Broken pipe",
            "Socket closed",
        )) {
            val failure = assertIs<TransportException>(wrapJvmException(IOException(text), host = JvmHost.Windows)).failure
            assertIs<IoFault.Platform>(failure, text)
            assertEquals(text, failure.description)
        }
        // SocketChannelImpl's own literal, not the system's.
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(wrapJvmException(java.net.SocketException("Connection reset"), host = JvmHost.Windows)).failure,
        )
        // A type still names the error.
        assertIs<TransportFailure.Connect.HostUnreachable>(
            assertIs<TransportException>(
                wrapJvmException(java.net.NoRouteToHostException("anything"), dialing, JvmHost.Windows),
            ).failure,
        )
    }

    @Test
    fun otherHostsKeepTheEnglishPhrasesWhereNoTableExists() {
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(wrapJvmException(IOException("Connection reset by peer"), host = JvmHost.Other)).failure,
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
            ),
        )

    private fun mapped(
        ex: IOException,
        context: WhileDialing = WhileDialing.Not,
        table: JdkErrnoTable = german,
    ) = assertIs<TransportException>(wrapJvmException(ex, context, JvmHost.Other, table)).failure

    @Test
    fun theTableFindsTheErrnoOfATranslatedMessageWithOrWithoutTheJdkSuffix() {
        assertEquals(JdkErrnoTable.ECONNREFUSED, german.errnoOf("Verbindungsaufbau abgelehnt"))
        assertEquals(JdkErrnoTable.ECONNREFUSED, german.errnoOf("Verbindungsaufbau abgelehnt (connect failed)"))
        assertEquals(JdkErrnoTable.NO_ERRNO, german.errnoOf("Verbindungsaufbau abgelehnte Sache"))
        assertEquals(JdkErrnoTable.NO_ERRNO, german.errnoOf("Connection refused"))
        assertEquals(JdkErrnoTable.NO_ERRNO, german.errnoOf(null))
    }

    @Test
    fun aTranslatedRefusalIsRefused() {
        assertIs<TransportFailure.Connect.Refused>(
            mapped(java.net.ConnectException("Verbindungsaufbau abgelehnt (connect failed)"), dialing),
        )
    }

    @Test
    fun aTranslatedConnectTimeoutIsATimeout() {
        assertIs<TransportFailure.Timeout.Platform>(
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
        assertIs<IoFault.Platform>(mapped(IOException("Keine Berechtigung")))
    }

    @Test
    fun aMissingTableIsNamedInTheFailureDetail() {
        val failure =
            mapped(IOException("Verbindungsaufbau abgelehnt"), table = JdkErrnoTable.Unavailable("tcpnat is not on the classpath"))
        assertIs<IoFault.Platform>(failure)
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
