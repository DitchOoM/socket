package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server's certificate that the system's check refuses (expired, self-signed, unknown issuer, wrong name) is a [TransportFailure.Tls.ServerCertificateRejected]
 * with the portable [ChainFault] on Node as on every platform, and a dial ends [Untrusted] holding it: never [PeerCertificateRejection.RejectedByVerifier], which
 * is the answer of the app's own verifier.
 */
class NodeServerCertificateFaultTests {
    private val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 443)))

    private fun nodeError(
        code: String,
        message: String = "Error: $code",
    ): dynamic {
        val err = js("({})")
        err.code = code
        err.message = message
        err.toString = js("(function() { return this.message; })")
        return err
    }

    private fun chainOf(code: String): PeerCertificateRejection.ChainNotVerified {
        val thrown = wrapNodeError(nodeError(code), dialing)
        val rejected = assertIs<TransportFailure.Tls.ServerCertificateRejected>(assertIs<TransportException>(thrown).failure)
        val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(rejected.rejection)
        assertEquals("example.com", chain.serverName)
        // What the dial answers keeps the typed rejection.
        val untrusted = assertIs<Untrusted>(dialEnd(thrown, dialing.dialed))
        assertEquals(rejected.rejection, assertIs<TrustFailure.Chain>(untrusted.why).rejection)
        return chain
    }

    @Test
    fun anExpiredCertificateIsExpired() {
        assertEquals(ChainFault.Expired, chainOf("CERT_HAS_EXPIRED").verdict.fault)
    }

    @Test
    fun aCertificateNotYetValidIsNotYetValid() {
        assertEquals(ChainFault.NotYetValid, chainOf("CERT_NOT_YET_VALID").verdict.fault)
    }

    @Test
    fun aSelfSignedLeafIsAnUntrustedIssuer() {
        assertEquals(ChainFault.UntrustedIssuer, chainOf("DEPTH_ZERO_SELF_SIGNED_CERT").verdict.fault)
    }

    @Test
    fun aSelfSignedRootInTheChainIsAnUntrustedIssuer() {
        assertEquals(ChainFault.UntrustedIssuer, chainOf("SELF_SIGNED_CERT_IN_CHAIN").verdict.fault)
    }

    @Test
    fun anUnknownIssuerIsAnUntrustedIssuer() {
        assertEquals(ChainFault.UntrustedIssuer, chainOf("UNABLE_TO_GET_ISSUER_CERT_LOCALLY").verdict.fault)
        assertEquals(ChainFault.UntrustedIssuer, chainOf("UNABLE_TO_VERIFY_LEAF_SIGNATURE").verdict.fault)
    }

    @Test
    fun aWrongNameIsANameMismatch() {
        assertEquals(ChainFault.NameMismatch, chainOf("ERR_TLS_CERT_ALTNAME_INVALID").verdict.fault)
    }

    @Test
    fun anyOtherRefusalOfTheChainIsOther() {
        assertEquals(ChainFault.Other, chainOf("INVALID_PURPOSE").verdict.fault)
    }

    /** The same through a real handshake: the server's self-signed certificate against a trust that holds an unrelated root. */
    @Test
    fun aRealSelfSignedServerIsAnUntrustedIssuer() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls13)
            try {
                val trust = NodeTrust { arrayOf(UNRELATED_ROOT_PEM) }
                val rejected =
                    assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> {
                        trust.handshakeAgainst(server.port)
                    }
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(rejected.rejection)
                assertEquals(ChainFault.UntrustedIssuer, chain.verdict.fault)
            } finally {
                server.close()
            }
        }

    private suspend fun NodeTrust.handshakeAgainst(port: Int): HandshakeSeen =
        NodeTcpConnection(anyNameIsLoopback(TlsConfig.Default), NetworkBinding.DefaultRoute, this).handshakeAs("localhost", port)
}
