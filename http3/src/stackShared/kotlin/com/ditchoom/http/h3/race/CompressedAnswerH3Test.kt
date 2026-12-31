@file:OptIn(
    ExperimentalHttpApi::class,
    InternalHttpApi::class,
    InternalSocketApi::class,
    InternalQuicApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.h3.race

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.client.whole.AnswerRig
import com.ditchoom.http.client.whole.CompressedAnswerSuite
import com.ditchoom.http.client.whole.CountedAnswers
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.http.h3.client.PushedStream
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.WireCode
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration

/** Compressed answers over HTTP/3, on the test's virtual clock. */
class CompressedAnswerH3Test : CompressedAnswerSuite() {
    override fun served(
        memory: CountedAnswers,
        settings: (HttpSettings) -> HttpSettings,
        script: suspend Served.() -> Unit,
    ): TestResult =
        recordedTest {
            val server = Streams(this)
            connectionScope(FakeNetwork(this).config().withBufferFactory(memory).leaked()) {
                val http =
                    httpClientOn(
                        settings(
                            HttpSettings.Default
                                .withConnector(Http3Connector(this, server, QuicClientOptions.Default))
                                .withVersions(Versions.Only(HttpVersion.Http3))
                                .withDispatcher(StandardTestDispatcher(testScheduler)),
                        ),
                        Reach.Through(FakeNetwork(this@recordedTest)),
                    )
                try {
                    Served(this@recordedTest, Http3(http, server), memory).script()
                } finally {
                    http.shutdown(Shutdown.Immediate).let { }
                }
            }
            server.ends()
            runCurrent()
            memory.assertAllBack("HTTP/3")
        }

    /** One connection whose streams the test answers. */
    @OptIn(InternalSocketApi::class)
    private class Streams(
        private val test: TestScope,
    ) : QuicEngine {
        private val over = CompletableDeferred<Unit>()
        private val control = PushedStream().also { it.push(CONTROL + H3Wire.frame(Http3Frame.Settings(emptyList()))) }

        /** The connection is over: its streams end, and the peer opens no more. */
        fun ends() {
            control.lose()
            over.complete(Unit)
        }

        val wires = List(1_000) { PushedStream() }

        /** The stream of the newest request: they are opened in order. */
        fun newest(): PushedStream = wires.last { it.written.isNotEmpty() }

        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> =
            QuicConnect.Connected(
                FakeQuicConnection(
                    ArrayDeque(uniSinks(*clientUniIds)),
                    incoming =
                        flow {
                            emit(peerStream(3, control))
                            over.await()
                        },
                    bidi = ArrayDeque(wires.mapIndexed<PushedStream, QuicStream> { i, wire -> FakeStream(4L * i, wire) }),
                    bufferFactory = transport.bufferFactory,
                    dispatcher = StandardTestDispatcher(test.testScheduler),
                ),
                QuicCandidateRace.Unopposed(SocketAddress(IpAddress("192.0.2.1"), Port(443))),
            )

        override suspend fun serve(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<QuicConnection>> = error("not a server")

        override suspend fun serveEarly(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<EarlyQuicConnection>> = error("not a server")
    }

    private class Http3(
        override val http: HttpClient,
        private val streams: Streams,
    ) : AnswerRig {
        override val url: String = "https://origin.example/x"

        override fun asked(): List<Pair<String, String>> {
            val written = streams.newest().written
            val bytes = BufferFactory.managed().allocate(written.size.bytes)
            for (byte in written) bytes.writeByte(byte.toByte())
            bytes.resetForRead()
            check(bytes.varint() == HEADERS) { "a request begins with its head" }
            val length = bytes.varint().toInt()
            bytes.setLimit(bytes.position() + length)
            return QpackFieldSectionCodec
                .decode(bytes, DecodeContext.Empty)
                .map { it.name to it.value }
                .filterNot { it.first.startsWith(":") }
        }

        private fun ReadBuffer.varint(): Long {
            val first = readByte().toInt() and 0xFF
            var value = (first and 0x3F).toLong()
            repeat((1 shl (first ushr 6)) - 1) { value = (value shl 8) or (readByte().toLong() and 0xFF) }
            return value
        }

        override fun head(
            status: Int,
            fields: List<Pair<String, String>>,
            length: Int,
            isLast: Boolean,
        ) {
            val said = if (length == AnswerRig.UNSAID) fields else fields + ("content-length" to "$length")
            streams.newest().push(H3Wire.headers(":status" to "$status", *said.toTypedArray()))
            if (isLast) streams.newest().finish()
        }

        override fun piece(bytes: ByteArray) = streams.newest().push(H3Wire.data(bytes))

        override fun end(trailers: List<Pair<String, String>>) {
            if (trailers.isNotEmpty()) streams.newest().push(H3Wire.headers(*trailers.toTypedArray()))
            streams.newest().finish()
        }

        override fun cut() = streams.newest().resetByPeer(INTERNAL_ERROR)

        override fun assertCut(end: End) = assertEquals(INTERNAL_ERROR, assertIs<WireCode>(assertIs<End.PeerReset>(end).code).wire)
    }

    private companion object {
        /** RFC 9114 sections 6.2.1, 7.2.2 and 8.1. */
        const val HEADERS = 1L
        val CONTROL = listOf(0)
        const val INTERNAL_ERROR = 0x102L
    }
}
