@file:OptIn(
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
)
@file:Suppress("DEPRECATION") // TransportConfig.tls: SocketTransport's only way to dial TLS in this release

package com.ditchoom.socket.benchmark.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.http.HttpFailure
import com.ditchoom.http.Method
import com.ditchoom.http.client.Authority
import com.ditchoom.http.client.Http
import com.ditchoom.http.client.Route
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerCertificateRejectedException
import com.ditchoom.socket.ServerCertificateRejection
import com.ditchoom.socket.connect
import com.ditchoom.socket.sansio.transport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The platform's trust decides the chain (network security config included), and a chain it refuses is a
 * [ServerCertificateRejectedException], not Conscrypt's bare `CertificateException`.
 *
 * Needs two TLS servers for `bench.test` reached at `host`: `trustedPort` presents the certificate the APK's network
 * security config trusts, `untrustedPort` another self-signed one. `tcp` is `loop` or `nio2`, one per process.
 */
@RunWith(AndroidJUnit4::class)
class NscChainRejection {
    private val args = InstrumentationRegistry.getArguments()

    private fun target(portArg: String): CompareTarget? {
        val host = args.getString("host", "")
        val port = args.getString(portArg, "")
        if (host.isEmpty() || port.isEmpty()) return null
        args.getString("tcp")?.let { System.setProperty("socket.jvm.tcp", it) }
        return CompareTarget(host, port.toInt())
    }

    @Test
    fun aChainTheNetworkSecurityConfigTrustsConnects() {
        val target = target("trustedPort")
        assumeTrue("no host/trustedPort argument", target != null)
        runBlocking {
            ClientSocket.connect(target!!.port, hostname = CompareTarget.NAME, config = target.config(ApplicationProtocol.Http11)).close()
        }
    }

    @Test
    fun aChainNobodyTrustsIsAServerCertificateRejection() {
        val target = target("untrustedPort")
        assumeTrue("no host/untrustedPort argument", target != null)
        val refused =
            runBlocking {
                try {
                    ClientSocket
                        .connect(
                            target!!.port,
                            hostname = CompareTarget.NAME,
                            config = target.config(ApplicationProtocol.Http11),
                        ).close()
                    null
                } catch (e: ServerCertificateRejectedException) {
                    e
                }
            }
        assertTrue("connected to an untrusted server", refused != null)
        assertTrue("${refused!!.rejection}", refused.rejection is ServerCertificateRejection.ChainNotVerified)
    }

    @Test
    fun theHttpClientAnswersAChainNobodyTrustsAsUntrusted() {
        val target = target("untrustedPort")
        assumeTrue("no host/untrustedPort argument", target != null)
        val http =
            Http(
                ClientSocket.transport(target!!.port, CompareTarget.NAME, target.config(ApplicationProtocol.Http11)),
                Authority(target.authority),
                BufferFactory.Default,
            )
        try {
            val ex = http.begin(Route(Method.Get, ReplaySafety.Safe))
            ex.path("/1k")
            val result = runBlocking { ex.receiveEach { } }
            assertTrue("$result", result is CallResult.Failed<*> && result.failure is HttpFailure.Rejected.Untrusted)
        } finally {
            http.close()
        }
    }
}
