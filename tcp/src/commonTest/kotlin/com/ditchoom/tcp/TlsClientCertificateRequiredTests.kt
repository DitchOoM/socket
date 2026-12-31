@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsLoss
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS 1.3 server that requires a client certificate refuses a client that has none only after the client's dial returned: the
 * alert reaches the client at its first read, on an open connection. On every engine the first read ends as a lost link whose kind
 * names the alert the peer sent. A client that checked the server's certificate and its name is told that dialing again ends the same way;
 * one that asked for no check, or for none of the name, does not know who said it, and is not. A platform's test calls this against its own
 * peer, whose certificate [checking] trusts and which names 127.0.0.1.
 */
internal suspend fun assertTheFirstReadSaysTheCertificateWasRefused(
    port: Int,
    checking: TestClients,
) {
    val chainOnly = TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped))
    if (!cannotCheckTlsChainHere(TestClients::class)) {
        firstReadIsRefused(port, checking, TlsConfig.Default, Retry.NotAsIs)
        firstReadIsRefused(port, checking, chainOnly, Retry.Soon)
    }
    firstReadIsRefused(port, checking, TlsConfig.Insecure, Retry.Soon)
}

private suspend fun firstReadIsRefused(
    port: Int,
    clients: TestClients,
    tls: TlsConfig,
    advice: Retry,
) {
    val client = clients.client(TcpConfig.client(TransportConfig.Default.leaked().withConnectTimeout(10.seconds), tls = tls))
    client.open(Dial(LOOPBACK_V4, port))
    // No write first: the server's close after its alert would reset a connection that still has unread data to send.
    val end =
        client.read(Deadline.Within(10.seconds)) { copy() }.fold({ error("the server's refusal did not reach the read") }, { it })
    client.close()
    val lost = assertIs<End.Lost>(end, "the end of the first read: $end")
    val named = TlsLoss.alertOf(lost.why) is HeardAlert.Told
    assertTrue(named || lost.why == TlsLoss.Unnamed, "the loss names an alert, or that the platform told several as one: ${lost.why}")
    assertEquals<Retry>(advice, lost.kind.retry, "${tls.certificateCheck}: $lost")
}

/** This library's own server requiring a client certificate that its anchor, the test certificate, would trust. */
internal fun serverRequiringAClientCertificate(identity: TlsIdentity = testServerIdentity()): TlsServerConfig {
    val anchor = BufferFactory.Default.wrap(AlpnTestCertificate.CERT_PEM.encodeToByteArray())
    return TlsServerConfig.of(identity).withClientAuth(ClientAuth.Required(TrustedRoots.only(anchor).getOrElse { fail("$it") }))
}
