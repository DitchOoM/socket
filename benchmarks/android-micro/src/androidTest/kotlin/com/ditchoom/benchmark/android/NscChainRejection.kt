@file:OptIn(
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
    InternalSocketApi::class,
)
@file:Suppress("DEPRECATION") // TransportConfig.tls: SocketTransport's only way to dial TLS in this release

package com.ditchoom.benchmark.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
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
 * security config trusts, `untrustedPort` another self-signed one.
 */
@RunWith(AndroidJUnit4::class)
class NscChainRejection {
    private val args = InstrumentationRegistry.getArguments()

    private fun target(portArg: String): CompareTarget? {
        val host = args.getString("host", "")
        val port = args.getString(portArg, "")
        if (host.isEmpty() || port.isEmpty()) return null
        return CompareTarget(host, port.toInt())
    }

    @Test
    fun aChainTheNetworkSecurityConfigTrustsConnects() {
        val target = target("trustedPort")
        assumeTrue("no host/trustedPort argument", target != null)
        runBlocking {
            connectTcp(
                Dial(CompareTarget.NAME, target!!.port),
                target.tlsFor(ApplicationProtocol("http/1.1")),
                options = target.options,
                config = target.config(),
            ) {
            }.orReturn {
                error("no connection: $it")
            }
        }
    }

    @Test
    fun aChainNobodyTrustsIsAServerCertificateRejection() {
        val target = target("untrustedPort")
        assumeTrue("no host/untrustedPort argument", target != null)
        val refused =
            runBlocking {
                connectTcp(
                    Dial(CompareTarget.NAME, target!!.port),
                    target.tlsFor(ApplicationProtocol("http/1.1")),
                    options = target.options,
                    config = target.config(),
                ) {
                }.fold({ null }, { it })
            }
        assertTrue("connected to an untrusted server", refused is Untrusted)
        assertTrue(
            "$refused",
            ((refused as Untrusted).why as? TrustFailure.Chain)?.rejection is PeerCertificateRejection.ChainNotVerified,
        )
    }

    @Test
    fun theHttpClientAnswersAChainNobodyTrustsAsUntrusted() {
        val target = target("untrustedPort")
        assumeTrue("no host/untrustedPort argument", target != null)
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
        val http =
            owner.http(
                TcpConnection.transport(
                    Dial(CompareTarget.NAME, target!!.port),
                    target.tlsFor(ApplicationProtocol("http/1.1")),
                    options = target.options,
                    config = target.config(),
                ),
                Origin.Http(CompareTarget.NAME, target.port),
                BufferFactory.Default,
            )
        try {
            val answer = runBlocking { http.call(Route(Method.Get, ReplaySafety.Safe)) { path("/1k") }.readLent { } }
            assertTrue("$answer", ((answer as? HttpResult.NotSent)?.why as? RequestNotSent.NoConnection)?.why is Untrusted)
        } finally {
            runBlocking { owner.shutdown(Shutdown.Immediate) }
        }
    }
}
