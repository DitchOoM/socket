package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** [TlsReconnectTests] under a trust the test chooses. */
class NodeTlsReconnectTests {
    private val trust = NodeTrust { arrayOf(AlpnTestCertificate.CERT_PEM) }

    private suspend fun NodeTrust.handshakeWith(
        port: Int,
        host: String = "localhost",
    ): HandshakeSeen = NodeTcpConnection(anyNameIsLoopback(TlsConfig.Default), NetworkBinding.DefaultRoute, this).handshakeAs(host, port)

    @Test
    fun aCheckedConnectionResumesOnTls13() = aCheckedConnectionResumes(TlsVersion.Tls13)

    @Test
    fun aCheckedConnectionResumesOnTls12() = aCheckedConnectionResumes(TlsVersion.Tls12)

    private fun aCheckedConnectionResumes(version: TlsVersion) =
        serving(version) { server ->
            val seen = List(3) { trust.handshakeWith(server.port) }
            assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Resumed), seen)
        }

    @Test
    fun aSessionIsNotOfferedToAnotherName() =
        serving(TlsVersion.Tls13) { server ->
            trust.handshakeWith(server.port)
            assertFailsWithFailure<TransportFailure.Tls> { trust.handshakeWith(server.port, "other.test") }
        }

    /** Where no system CA file is found, the trust is Node's own, which an app can change. */
    @Test
    fun aSessionIsNotResumedOnceNodesOwnTrustChanged() =
        serving(TlsVersion.Tls13) { server ->
            val tls: dynamic = js("require('tls')")
            if (tls.setDefaultCACertificates == null) {
                println("SKIPPED: this Node has no tls.setDefaultCACertificates")
                return@serving
            }
            val nodes = NodeTrust { null }
            val before = tls.getCACertificates("default")
            tls.setDefaultCACertificates(arrayOf(AlpnTestCertificate.CERT_PEM))
            try {
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { nodes.handshakeWith(server.port) })
            } finally {
                tls.setDefaultCACertificates(before)
            }
            assertFailsWithFailure<TransportFailure.Tls> { nodes.handshakeWith(server.port) }
        }

    private fun serving(
        version: TlsVersion,
        block: suspend (SessionTlsServer) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 30.seconds) {
        val server = startSessionTlsServer(version)
        try {
            block(server)
        } finally {
            server.close()
        }
    }
}
