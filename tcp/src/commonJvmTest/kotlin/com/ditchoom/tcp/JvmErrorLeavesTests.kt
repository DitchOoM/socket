package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * One row of the error map for every new leaf on the JVM: the errno table names the errno of a message in ANY language (the
 * "localized" table words every errno as `L10N-<errno>`, which no English phrase matches), and the English words are the fallback of
 * a host with no table. Rows J2, J2b, J3, J11, J12, J12b, J13, J17, L16, L20-L22, L24 of platform-error-map-2026-12-20.
 */
class JvmErrorLeavesTests {
    private val port = LocalPort.At(Port(8080))
    private val binding = WhileDialing.Binding(port)
    private val dialing = WhileDialing.To(Dialed.Target(Dial("h", 1)))

    /** A table in a language nobody reads: every errno's text is `L10N-<errno>`, so only the errno table can name one. */
    private val localized =
        JdkErrnoTable.Built(
            Array(JdkErrnoTable.LINUX_ERRNOS.size) { "L10N-${JdkErrnoTable.LINUX_ERRNOS[it]}" },
            JdkErrnoTable.LINUX_ERRNOS,
        )

    private fun viaTable(
        errno: Int,
        make: (String) -> IOException,
        context: WhileDialing,
    ): TransportFailure =
        assertIs<TransportException>(wrapJvmException(make("L10N-$errno (call failed)"), context, JvmHost.Other, localized)).failure

    private fun viaEnglish(
        ex: IOException,
        context: WhileDialing,
        host: JvmHost = JvmHost.Other,
    ): TransportFailure = assertIs<TransportException>(wrapJvmException(ex, context, host, JdkErrnoTable.NotLocalized)).failure

    private fun assertFacts(
        failure: TransportFailure,
        state: FailureFacts.State,
        cause: FailureFacts.Cause,
        retry: FailureFacts.Retry,
    ) {
        assertEquals(state, failure.state, "$failure")
        assertEquals(cause, failure.cause, "$failure")
        assertEquals(retry, failure.retry, "$failure")
    }

    // ---- Connect.OsTimedOut (J2, L9) ----

    @Test
    fun j2_aConnectTimeoutByErrnoInAnyLanguageIsOsTimedOut() {
        val failure = viaTable(JdkErrnoTable.ETIMEDOUT, ::ConnectException, dialing)
        assertIs<TransportFailure.Connect.OsTimedOut>(failure)
        assertFacts(failure, FailureFacts.State.NeverOpened, FailureFacts.Cause.Network, FailureFacts.Retry.Transient)
    }

    @Test
    fun j2_aConnectTimeoutInEnglishIsOsTimedOut() {
        assertIs<TransportFailure.Connect.OsTimedOut>(viaEnglish(ConnectException("Connection timed out"), dialing))
    }

    @Test
    fun j2_aTimeoutOutsideAConnectIsUnmappedNotATimeout() {
        val failure = viaTable(JdkErrnoTable.ETIMEDOUT, ::ConnectException, WhileDialing.Not(SocketOperation.Accept))
        assertEquals(
            IoFault.Unmapped(SocketOperation.Accept, PlatformCode.Errno(JdkErrnoTable.ETIMEDOUT), (failure as IoFault.Unmapped).platform),
            failure,
        )
    }

    // ---- Connect.NoLocalPort (L22) ----

    @Test
    fun l22_eaddrnotavailAtAConnectIsNoLocalPortInAnyLanguage() {
        val failure = viaTable(JdkErrnoTable.EADDRNOTAVAIL, ::BindException, dialing)
        assertIs<TransportFailure.Connect.NoLocalPort>(failure)
        assertFacts(failure, FailureFacts.State.NeverOpened, FailureFacts.Cause.Local, FailureFacts.Retry.Transient)
    }

    @Test
    fun l22_theEnglishWordsOfGlibcAndDarwinAreNoLocalPortAtAConnect() {
        for (text in listOf("Cannot assign requested address (connect failed)", "Can't assign requested address")) {
            assertIs<TransportFailure.Connect.NoLocalPort>(viaEnglish(BindException(text), dialing), text)
        }
    }

    @Test
    fun l22_eaddrinuseAtAConnectHasNoPathAndIsUnmapped() {
        val failure = viaTable(JdkErrnoTable.EADDRINUSE, ::BindException, dialing)
        assertEquals(PlatformCode.Errno(JdkErrnoTable.EADDRINUSE), assertIs<IoFault.Unmapped>(failure).code)
        assertEquals(SocketOperation.Connect, failure.site)
    }

    // ---- Listen.* (L19, L20, L21; J11, J12, J12b) ----

    @Test
    fun l20_anAddressInUseAtABindIsAddressInUseInAnyLanguage() {
        val failure = viaTable(JdkErrnoTable.EADDRINUSE, ::BindException, binding)
        assertEquals(port, assertIs<TransportFailure.Listen.AddressInUse>(failure).port)
        assertFacts(failure, FailureFacts.State.NeverOpened, FailureFacts.Cause.Local, FailureFacts.Retry.Transient)
    }

    @Test
    fun l21_anAddressNotLocalAtABindIsAddressNotLocalInAnyLanguage() {
        val failure = viaTable(JdkErrnoTable.EADDRNOTAVAIL, ::BindException, binding)
        assertIs<TransportFailure.Listen.AddressNotLocal>(failure)
        assertFacts(failure, FailureFacts.State.NeverOpened, FailureFacts.Cause.Local, FailureFacts.Retry.OnNetworkChange)
    }

    @Test
    fun aZoneNameNoInterfaceHasAtABindIsAddressNotLocalOnEveryHost() {
        // Inet6Address.checkedNetworkInterface, for the literal a bind parses: the same exception and words on Linux, macOS and Windows.
        for (host in listOf(JvmHost.Other, JvmHost.Windows)) {
            assertIs<TransportFailure.Listen.AddressNotLocal>(
                viaEnglish(java.net.UnknownHostException("no such interface nosuch0"), binding, host),
            )
        }
    }

    @Test
    fun l19_aPermissionDeniedAtABindIsPermissionDeniedInAnyLanguage() {
        val failure = viaTable(JdkErrnoTable.EACCES, ::BindException, binding)
        assertEquals(port, assertIs<TransportFailure.Listen.PermissionDenied>(failure).port)
        assertFacts(failure, FailureFacts.State.NeverOpened, FailureFacts.Cause.Local, FailureFacts.Retry.NotAsIs)
    }

    @Test
    fun theEnglishBindWordsOfEveryHostAreTheListenLeaves() {
        for (text in listOf("Address already in use", "Address already in use (Bind failed)")) {
            assertIs<TransportFailure.Listen.AddressInUse>(viaEnglish(BindException(text), binding), text)
        }
        for (text in listOf("Cannot assign requested address", "Can't assign requested address")) {
            assertIs<TransportFailure.Listen.AddressNotLocal>(viaEnglish(BindException(text), binding), text)
        }
        assertIs<TransportFailure.Listen.PermissionDenied>(viaEnglish(BindException("Permission denied"), binding))
    }

    @Test
    fun onWindowsTheJdksFixedBindTextsAreTheListenLeaves() {
        // NET_ThrowNew writes "<winsock_errors text>: <call>" (net_util_md.c): the same English in every display language.
        assertIs<TransportFailure.Listen.AddressInUse>(viaEnglish(BindException("Address already in use: bind"), binding, JvmHost.Windows))
        assertIs<TransportFailure.Listen.AddressNotLocal>(
            viaEnglish(BindException("Cannot assign requested address: bind"), binding, JvmHost.Windows),
        )
        assertIs<TransportFailure.Listen.PermissionDenied>(viaEnglish(BindException("Permission denied: bind"), binding, JvmHost.Windows))
        // A translation of a table text is not the table's text.
        assertIs<IoFault.Unmapped>(viaEnglish(BindException("Die Adresse wird bereits verwendet: bind"), binding, JvmHost.Windows))
    }

    @Test
    fun aBindFailureThatIsNoneOfTheThreeIsUnmappedAtListen() {
        val failure = viaTable(JdkErrnoTable.EPERM, ::SocketException, binding)
        assertEquals(SocketOperation.Listen, assertIs<IoFault.Unmapped>(failure).site)
    }

    // ---- Io.CallRejected (L24, L24b, L24c) and Io.Unmapped (J3, J13, J17) ----

    @Test
    fun l24_enotconnOnAReadWriteOrShutdownIsACallTheLibraryMadeWrongly() {
        for (site in listOf(SocketOperation.Read, SocketOperation.Write, SocketOperation.Shutdown)) {
            val failure = viaTable(JdkErrnoTable.ENOTCONN, ::IOException, WhileDialing.Not(site))
            val rejected = assertIs<IoFault.CallRejected>(failure, "$site")
            assertEquals(site, rejected.operation)
            assertEquals(PlatformCode.Errno(JdkErrnoTable.ENOTCONN), rejected.code)
            assertEquals(FailureFacts.Cause.Defect, rejected.cause)
            assertEquals(FailureFacts.Retry.NotAsIs, rejected.retry)
        }
    }

    @Test
    fun j3_enotconnAtAConnectHasNoPathAndIsUnmapped() {
        val failure = viaTable(JdkErrnoTable.ENOTCONN, ::ConnectException, dialing)
        assertEquals(PlatformCode.Errno(JdkErrnoTable.ENOTCONN), assertIs<IoFault.Unmapped>(failure).code)
        assertEquals(FailureFacts.Cause.Unknown, failure.cause)
        assertEquals(FailureFacts.Retry.NotAsIs, failure.retry)
    }

    @Test
    fun j2b_aHangUpAfterAcceptingNamesNoErrnoAndIsUnmapped() {
        val failure = viaEnglish(ConnectException("Connection closed (peer closed connection after accepting)"), dialing)
        assertEquals(PlatformCode.Jdk("java.net.ConnectException"), assertIs<IoFault.Unmapped>(failure).code)
    }

    @Test
    fun j13_aProtocolExceptionIsUnmappedWithItsClassAsTheCode() {
        val failure = viaEnglish(ProtocolException("Protocol error"), dialing)
        assertEquals(PlatformCode.Jdk("java.net.ProtocolException"), assertIs<IoFault.Unmapped>(failure).code)
    }

    @Test
    fun j17_anythingElseIsUnmappedAtItsSiteWithTheWordsAsDetail() {
        for (site in SocketOperation.entries) {
            val failure = viaEnglish(IOException("Disk error or something"), WhileDialing.Not(site))
            val unmapped = assertIs<IoFault.Unmapped>(failure, "$site")
            assertEquals(site, unmapped.site)
            assertEquals(PlatformCode.Jdk("java.io.IOException"), unmapped.code)
            assertEquals(PlatformDetail.Text("Disk error or something"), unmapped.platform)
            assertEquals(FailureFacts.Cause.Unknown, unmapped.cause)
            assertEquals(FailureFacts.Retry.NotAsIs, unmapped.retry)
        }
    }

    @Test
    fun l2_aRefusalOutsideAConnectIsACallRejected() {
        val failure = viaTable(JdkErrnoTable.ECONNREFUSED, ::ConnectException, WhileDialing.Not(SocketOperation.Read))
        assertEquals(PlatformCode.Errno(JdkErrnoTable.ECONNREFUSED), assertIs<IoFault.CallRejected>(failure).code)
    }

    // ---- Descriptors by errno, in any language (L16, the io descriptorErrnoOf locale gap) ----

    @Test
    fun l16_aFullDescriptorTableIsReadByErrnoInAnyLanguage() {
        val process = viaTable(JdkErrnoTable.EMFILE, ::IOException, WhileDialing.Not(SocketOperation.Accept))
        assertEquals(DescriptorTable.Process, assertIs<TransportFailure.Resource.DescriptorsExhausted>(process).exhaustion.table)
        val system = viaTable(JdkErrnoTable.ENFILE, ::IOException, WhileDialing.Not(SocketOperation.Accept))
        assertEquals(DescriptorTable.System, assertIs<TransportFailure.Resource.DescriptorsExhausted>(system).exhaustion.table)
        val dialed = viaTable(JdkErrnoTable.EMFILE, ::IOException, dialing)
        assertIs<TransportFailure.Connect.DescriptorsExhausted>(dialed)
    }

    @Test
    fun theErrnoTableHasAnEntryForEveryErrnoARowReads() {
        for (errno in listOf(
            JdkErrnoTable.EADDRINUSE,
            JdkErrnoTable.EADDRNOTAVAIL,
            JdkErrnoTable.ENOTCONN,
            JdkErrnoTable.EMFILE,
            JdkErrnoTable.ENFILE,
        )) {
            assertEquals(errno, localized.errnoOf("L10N-$errno (x)"))
            assert(errno in JdkErrnoTable.LINUX_ERRNOS)
        }
    }
}
