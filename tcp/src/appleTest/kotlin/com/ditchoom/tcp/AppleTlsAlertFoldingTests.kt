@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.Unreachable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Network.framework reports a peer's `bad_certificate` alert as the status of its own chain check, and a `certificate_required` as the
 * status that is named for `certificate_unknown`. Neither is a verdict of ours, and neither names the byte the peer sent.
 */
class AppleTlsAlertFoldingTests {
    /** No certificate came, so no check of ours ran: whatever status Network.framework gives the alert, the dial did not judge the server. */
    @Test
    fun aPeersBadCertificateAlertIsNoVerdictOnTheServer() =
        runTestNoTimeSkipping {
            for (tls in listOf(TlsConfig.Insecure, TlsConfig.Default)) {
                val refused = assertIs<Unreachable>(dialToAServerAnsweringWith(42, tls), "$tls")
                assertIs<TlsFault.HandshakeFailed>(refused.why, "$tls: ${refused.why}")
                assertEquals<Retry>(Retry.Soon, refused.kind.retry, "$tls")
            }
        }

    /** The status stands for two alerts, and which one it was is not told. */
    @Test
    fun aPeersCertificateRequiredAlertClaimsNoNumber() =
        runTestNoTimeSkipping {
            val refused = assertIs<Unreachable>(dialToAServerAnsweringWith(116))
            val fault = assertIs<TlsFault.RefusedByPeerAs>(refused.why, "${refused.why}")
            assertEquals(listOf(TlsAlert(46), TlsAlert(116)), fault.oneOf)
        }

    /** Every alert, sent for real: none is told as another, none is a verdict on the server, and none ends a session. */
    @Test
    fun noAlertIsToldAsAnother() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            // Reserved since TLS 1.1, or of an extension this client never offers: Security gives them their neighbours' statuses.
            val reserved = setOf(41, 114)
            for (number in 1..255) {
                val refused = assertIs<Unreachable>(dialToAServerAnsweringWith(number), "alert $number")
                val why = refused.why
                if (number in reserved) continue
                if (why is TlsFault.RefusedByPeer) assertEquals(TlsAlert(number), why.alert, "alert $number")
                if (why is TlsFault.RefusedByPeerAs) assertTrue(TlsAlert(number) in why.oneOf, "alert $number: $why")
            }
        }
}
