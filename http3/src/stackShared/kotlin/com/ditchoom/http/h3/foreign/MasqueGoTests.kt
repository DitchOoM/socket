@file:OptIn(
    ExperimentalHttpApi::class,
    ExperimentalIoApi::class,
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
)

package com.ditchoom.http.h3.foreign

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.servingHttp3
import com.ditchoom.http.h3.tunnel.UdpProxyTemplate
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.tunnel.UdpTunnel
import com.ditchoom.http.h3.tunnel.UdpTunnelAdmit
import com.ditchoom.http.h3.tunnel.UdpTunnelNotOpened
import com.ditchoom.http.h3.tunnel.UdpTunnelRequest
import com.ditchoom.http.h3.tunnel.UdpTunnelTargets
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.nothingHoldsUdpPort
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.udp.bindUdp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * UDP tunnels (RFC 9298) against masque-go (`http3/docker-interop/masquego`, UDP 4438 on this host): it proxies for our client, and it is a
 * client of our proxy, so an error both of our ends make alike shows here. A server that is not running skips visibly, as
 * [ForeignHttp3ServerTests] says.
 */
class MasqueGoTests {
    private val config = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic()).withConnectTimeout(10.seconds)
    private val options =
        QuicClientOptions.Default
            .withCertificateCheck(
                CertificateCheck.Skipped,
            ).withDatagrams(DatagramSupport.Enabled())
    private val proxy = UdpProxyTemplate.wellKnown(Authority("localhost:$PORT"))

    /** Runs [body] on a connection to masque-go, beside a UDP echo whose port it is given. */
    private fun foreign(body: suspend Http3Connection.(Int) -> Unit) =
        recordedTest(timeout = 90.seconds) {
            withContext(Dispatchers.Default) {
                if (nothingHoldsUdpPort(PORT)) return@withContext notRunning("no socket holds UDP $PORT")
                connectionScope(config) {
                    val echo = bindUdp(BindTo.loopback(LocalPort.Ephemeral)).getOrElse { fail("no echo: $it") }
                    coroutineScope {
                        val echoing = launch { echo.receiveEach { echo.send(it.peer, it.payload.unguarded()).let { } }.let { } }
                        connectHttp3(Quiche, Origin.Https("127.0.0.1", PORT), options, config) { body(echo.localAddress.port.number) }
                            .fold({ }, { notRunning("$it") })
                        echoing.cancel()
                    }
                }
            }
        }

    private fun notRunning(why: String) =
        recordSkip(
            MasqueGoTests::class,
            SkipReason.ServerNotRunning("masque-go at 127.0.0.1:$PORT did not answer ($why); the lane starts it"),
        )

    @Test
    fun ourClientThroughItsProxy() =
        foreign { echo ->
            val tunnel = openUdpTunnel(UdpTunnelRequest(proxy, Dial("127.0.0.1", echo))).getOrElse { fail("no tunnel: $it") }
            for (size in listOf(1, 20, 500, 1_100)) withTimeout(20.seconds) { tunnel.echoes(size) }
            tunnel.awaitRoomFor(1_200.bytes)
            withTimeout(20.seconds) { tunnel.echoes(1_200) }
            tunnel.close()
        }

    @Test
    fun aNameItCannotResolveIsItsRefusal() =
        foreign {
            val why =
                openUdpTunnel(UdpTunnelRequest(proxy, Dial("nobody.invalid", 9)))
                    .fold({ fail("a tunnel to nobody") }, { it })
            assertEquals(502, assertIs<UdpTunnelNotOpened.NotGranted.Refused>(why, "$why").status.code)
        }

    @Test
    fun itsClientThroughOurProxy() =
        foreign { echo ->
            val asker = this
            val use = UdpProxyUse.On { UdpTunnelAdmit.Allow }.withTargets(UdpTunnelTargets.Checked(DialCheck.None))
            val certificate = assertIs<PeerCertificateSupport.Available>(Quiche.peerCertificates).mint()
            certificate
                .withIdentity { identity ->
                    servingHttp3(
                        Quiche,
                        QuicTlsConfig.of(identity),
                        quicOptions = QuicServerOptions.Default,
                        http3 = H3ServerSettings.Default.withUdpProxy(use),
                        config = config,
                        onRequest = { respond(h3Head(Status(404))) },
                    ) {
                        val answer =
                            asker.request(
                                Http3Request(
                                    Method.Get,
                                    Authority("localhost"),
                                    RequestTarget("/dial?proxy=${port.number}&target=$echo&count=50"),
                                ),
                            )
                        val said =
                            answer.body
                                .retainAll(1.MiB)
                                .orReturn { fail("no answer: $it") }
                                .use { it.contiguous() }
                        assertEquals("ok", said.readText(said.remaining()))
                        assertEquals(200, answer.status.code)
                        answer.close()
                    }
                }.getOrElse { fail("our proxy does not serve: $it") }
        }

    /** Sends [size] octets until they come back: UDP may lose any of them. */
    private suspend fun UdpTunnel.echoes(size: Int) =
        coroutineScope {
            val bytes = BufferFactory.deterministic().allocate(size.bytes)
            repeat(size) { bytes.writeByte((it + size).toByte()) }
            bytes.resetForRead()
            val sending =
                launch {
                    while (true) {
                        bytes.position(0)
                        assertEquals(DatagramSend.Sent, send(bytes))
                        delay(500.milliseconds)
                    }
                }
            while (true) {
                val got =
                    receive { datagram ->
                        val octets = datagram.payload
                        octets.remaining == size && (0 until size).all { octets.readByte() == (it + size).toByte() }
                    }
                when (got) {
                    is DatagramReceipt.Received -> if (got.value) break
                    is DatagramReceipt.Closed -> fail("closed: ${got.end}")
                }
            }
            sending.cancel()
            sending.join()
            bytes.freeIfNeeded()
        }

    private companion object {
        const val PORT = 4438
    }
}
