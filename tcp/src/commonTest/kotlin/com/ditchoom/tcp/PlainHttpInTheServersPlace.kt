@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The dial of a TLS client to a login page that answers in plain HTTP. */
internal suspend fun dialToAPlainLoginPage(tls: TlsConfig): Failure =
    dialToAPlainServer(tls) { writeText("HTTP/1.1 302 Found\r\nLocation: http://login.test/\r\nContent-Length: 0\r\n\r\n") }

/**
 * A login page that answers a TLS client in plain HTTP is somebody else in the server's place, as one with a certificate of its own is: the
 * same answer, which ends the dial and not a session, and which an observer hears as a problem.
 */
internal suspend fun assertPlainHttpIsNotTrusted() {
    for (tls in listOf(TlsConfig.Default, TlsConfig.Insecure)) {
        val untrusted = assertIs<Untrusted>(dialToAPlainLoginPage(tls))
        assertEquals<TrustFailure>(TrustFailure.Chain(PeerCertificateRejection.NoPeerCertificate), untrusted.why)
        assertEquals<Retry>(Retry.WhenNetworkChanges, untrusted.kind.retry)
        assertEquals<FailureKind>(FailureKind.notSecure, untrusted.kind)
    }
}
