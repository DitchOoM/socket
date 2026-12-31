package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Scheme
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.session.QuicEarlyDataScope
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A consumer: it names, holds and calls every interface that only this library implements, and compiles with no opt-in (this source set
 * opts in to neither `InternalSocketApi` nor `InternalIoApi`). Implementing one outside is what needs it; this file is the guard that the
 * closing never leaks into use. If it stops compiling, the closing was done with the wrong marker. The two interfaces an app does implement
 * ([QuicStreamReceiver], [QuicSessionCache]) are implemented here with no opt-in too: closing them would break that.
 */
class QuicInterfacesNeedNoOptInTest {
    private fun useQuic(
        connection: QuicConnection,
        listener: QuicListener<QuicConnection>,
    ): Int {
        connection.handshake
        connection.identity
        return listener.port.number
    }

    /** Holds the engine, as an app does to connect with it, and hands it back. */
    private fun useEngine(engine: QuicEngine): QuicEngine = engine

    private suspend fun useSession(session: WebTransportSession): ShutdownReport = session.close()

    private fun useQuicStream(stream: QuicStream): Pair<QuicSendStream, QuicReceiveStream> = stream.send to stream.receive

    private fun useEarlyData(scope: QuicEarlyDataScope): BufferFactory = scope.bufferFactory

    private fun useWebTransportStreams(
        stream: WebTransportStream,
        send: WebTransportSendStream,
        receive: WebTransportReceiveStream,
    ): Deadline = stream.readPolicy

    @OptIn(ExperimentalHttpApi::class, ExperimentalIoApi::class)
    private fun useExchange(exchange: Http3ServerExchange): Scheme = exchange.scheme

    private object Receiver : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) = Unit

        override fun onEnd(end: End) = Unit
    }

    private object Cache : QuicSessionCache {
        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    @Test
    fun theInterfacesAreUsableWithoutOptIn() {
        // Compiling this file is the proof; the references keep every helper used.
        val used =
            listOf<Any>(::useQuic, ::useEngine, ::useSession, ::useQuicStream, ::useEarlyData, ::useWebTransportStreams, ::useExchange)
        assertEquals(7, used.size)
    }

    @Test
    fun theOpenInterfacesAreImplementedWithoutOptIn() {
        // Compiling the two objects above, with no opt-in, is the proof.
        assertEquals(2, listOf<Any>(Receiver, Cache).size)
    }
}
