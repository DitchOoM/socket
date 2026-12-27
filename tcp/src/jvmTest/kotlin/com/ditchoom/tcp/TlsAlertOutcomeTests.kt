@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import org.conscrypt.Conscrypt
import javax.net.ssl.SSLEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a peer's fatal alert comes to, by its number: the same type and the same promise about trying again whichever engine read
 * it (the JDK's, Conscrypt), in the handshake and on an open connection (TLS 1.3 tells a refused client certificate only then).
 * The rows are the test's own copy of the rule, so a row moved in the code is a row to defend here.
 */
class TlsAlertOutcomeTests {
    private enum class Says { TheSameCallFailsAgain, AnotherTryMayWork }

    private class Row(
        val alert: Int,
        val name: String,
        val says: Says,
    )

    private val rows =
        listOf(
            Row(10, "unexpected_message", Says.TheSameCallFailsAgain),
            Row(20, "bad_record_mac", Says.AnotherTryMayWork),
            Row(22, "record_overflow", Says.TheSameCallFailsAgain),
            Row(40, "handshake_failure", Says.TheSameCallFailsAgain),
            Row(42, "bad_certificate", Says.TheSameCallFailsAgain),
            Row(43, "unsupported_certificate", Says.TheSameCallFailsAgain),
            Row(44, "certificate_revoked", Says.TheSameCallFailsAgain),
            Row(45, "certificate_expired", Says.TheSameCallFailsAgain),
            Row(46, "certificate_unknown", Says.TheSameCallFailsAgain),
            Row(47, "illegal_parameter", Says.TheSameCallFailsAgain),
            Row(48, "unknown_ca", Says.TheSameCallFailsAgain),
            Row(49, "access_denied", Says.TheSameCallFailsAgain),
            Row(50, "decode_error", Says.TheSameCallFailsAgain),
            Row(51, "decrypt_error", Says.TheSameCallFailsAgain),
            Row(70, "protocol_version", Says.TheSameCallFailsAgain),
            Row(71, "insufficient_security", Says.TheSameCallFailsAgain),
            Row(80, "internal_error", Says.AnotherTryMayWork),
            Row(86, "inappropriate_fallback", Says.TheSameCallFailsAgain),
            Row(109, "missing_extension", Says.TheSameCallFailsAgain),
            Row(110, "unsupported_extension", Says.TheSameCallFailsAgain),
            Row(112, "unrecognized_name", Says.TheSameCallFailsAgain),
            Row(113, "bad_certificate_status_response", Says.TheSameCallFailsAgain),
            Row(115, "unknown_psk_identity", Says.AnotherTryMayWork),
            Row(116, "certificate_required", Says.TheSameCallFailsAgain),
        )

    private val engines = listOf("JDK" to null, "Conscrypt" to Conscrypt.newProvider())

    /** Once a connection was open, only an alert about our certificate says anything about the next one. */
    private val aboutOurCertificate = setOf(42, 43, 44, 45, 46, 48, 49, 116)

    private fun judge(
        row: Row,
        phase: TlsIoPhase,
        failure: TransportFailure,
        where: String,
    ) {
        val failsAgain =
            if (phase == TlsIoPhase.Handshake) row.says == Says.TheSameCallFailsAgain else row.alert in aboutOurCertificate
        val retry = if (failsAgain) Retry.NotAsIs else Retry.Soon
        // One type for every alert, whichever engine read it and whenever; the advice is the table's.
        val refused = assertIs<TlsFault.RefusedByPeer>(failure, "$where: ${failure.description}")
        assertEquals(TlsAlert(row.alert), refused.alert, where)
        assertEquals(phase, refused.phase, where)
        assertEquals<Retry>(retry, failure.kind.retry, where)
        assertTrue("${row.name} (${row.alert})" in failure.description, "$where: ${failure.description}")
        namesNoPlace(failure, where)
    }

    /** Neither a pointer nor a path of the machine that built the TLS library. */
    private fun namesNoPlace(
        failure: TransportFailure,
        where: String,
    ) = assertFalse("0x" in failure.description || "/" in failure.description, "$where: ${failure.description}")

    @Test
    fun anAlertInTheHandshakeSaysTheSameWithEitherEngine() {
        for ((name, provider) in engines) {
            for (row in rows) {
                val where = "$name, ${row.name} in the handshake"
                val thrown = handshakeAnsweredWith(alertRecord(2, row.alert)) { NoRepeatEngine(clientEngineOf(provider)) }
                judge(row, TlsIoPhase.Handshake, assertIs<TransportException>(thrown, where).failure, where)
            }
        }
    }

    @Test
    fun anAlertOnAnOpenConnectionSaysTheSameWithEitherEngine() {
        for ((name, provider) in engines) {
            for (row in rows) {
                val where = "$name, ${row.name} on an open connection"
                val open = open(Side.Client, "TLSv1.3", provider)
                open.arrive(seal(open.peer, "before") + open.peer.fatalAlert(row.alert), Int.MAX_VALUE)
                val (text, failure) = open.readToTheEnd()
                assertEquals("before", text, where)
                judge(row, TlsIoPhase.Read, failure, where)
            }
        }
    }

    /**
     * Every byte is an alert, and each engine says the same of every one: the refusal of the peer with that number (the JDK prints the
     * bytes from 128 up as negative ones, and BoringSSL has a reason for any), with what the one table says about trying again. Only the
     * close_notify (the peer going away) and, in the handshake, the no_application_protocol the dial types apart, are not that.
     */
    @Test
    fun everyAlertByteComesOutAsTheSameRefusalWithEitherEngine() {
        val advice = rows.associate { it.alert to it.says } + (90 to Says.AnotherTryMayWork) + (21 to Says.AnotherTryMayWork)
        val noPromise = setOf(30, 41, 60, 100, 111, 114)
        for ((name, provider) in engines) {
            for (number in 1..255) {
                val retry =
                    when {
                        number in noPromise || advice[number] == Says.TheSameCallFailsAgain -> Retry.NotAsIs
                        number == 120 -> Retry.NotAsIs
                        else -> Retry.Soon
                    }
                val open = open(Side.Client, "TLSv1.3", provider)
                open.arrive(open.peer.fatalAlert(number), Int.MAX_VALUE)
                val (_, failure) = open.readToTheEnd()
                val where = "$name, alert $number on an open connection"
                assertEquals(TlsAlert(number), assertIs<TlsFault.RefusedByPeer>(failure, "$where: ${failure.description}").alert, where)
                assertEquals<Retry>(if (number in aboutOurCertificate) Retry.NotAsIs else Retry.Soon, failure.kind.retry, where)
                if (number == 120) continue
                val thrown = handshakeAnsweredWith(alertRecord(2, number)) { NoRepeatEngine(clientEngineOf(provider)) }
                val inHandshake = assertIs<TransportException>(thrown, "$name, alert $number in the handshake").failure
                val refused =
                    assertIs<TlsFault.RefusedByPeer>(inHandshake, "$name, alert $number in the handshake: ${inHandshake.description}")
                assertEquals(TlsAlert(number), refused.alert, "$name, alert $number in the handshake")
                assertEquals<Retry>(retry, inHandshake.kind.retry, "$name, alert $number in the handshake")
            }
        }
    }

    /** close_notify in the middle of the handshake: the peer went, and both engines come to the same. */
    @Test
    fun aCloseNotifyInTheHandshakeIsThePeersCloseWithEitherEngine() {
        val said =
            engines.map { (name, provider) ->
                val thrown = handshakeAnsweredWith(alertRecord(1, 0)) { NoRepeatEngine(clientEngineOf(provider)) }
                val failure = assertIs<TransportException>(thrown, name).failure
                assertIs<TlsFault.HandshakeFailed>(failure, "$name: ${failure.description}")
                failure.description
            }
        assertEquals(said[0], said[1])
    }

    /** A record that fails its check is no alert of the peer's: the description still names no pointer and no path. */
    @Test
    fun aFailureThatIsNoAlertNamesNoPlaceEither() {
        for ((name, provider) in engines) {
            val open = open(Side.Client, "TLSv1.3", provider)
            val record = seal(open.peer, "spoiled")
            record[record.size - 1] = (record[record.size - 1] + 1).toByte()
            open.arrive(record, Int.MAX_VALUE)
            val (_, failure) = open.readToTheEnd()
            assertIs<TransportFailure.Tls>(failure, name)
            namesNoPlace(failure, name)
        }
    }

    private companion object {
        /** A fatal alert sealed by this engine's own record layer (tcp/build.gradle.kts opens the package). */
        fun SSLEngine.fatalAlert(alert: Int): ByteArray {
            val context = javaClass.getDeclaredField("conContext").apply { isAccessible = true }.get(this)
            val output =
                context.javaClass
                    .getDeclaredField("outputRecord")
                    .apply { isAccessible = true }
                    .get(context)
            val encode = output.javaClass.getDeclaredMethod("encodeAlert", Byte::class.java, Byte::class.java)
            encode.isAccessible = true
            encode.invoke(output, 2.toByte(), alert.toByte())
            return seal(this, "")
        }
    }
}
