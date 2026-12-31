@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamOpen
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportProtocol
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportServerSession
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.closeReasonOf

/** A WebTransport session on an HTTP/3 connection: the calls any thread may make on [core]. A client's; a server's is [Http3ServerSession]. */
internal open class Http3WebTransportSession(
    internal val core: WebTransportSessionCore,
    override val protocol: WebTransportProtocol,
    /** Always the endpoint: a connection whose peer lacks datagrams refuses the CONNECT, so no session lacks them. */
    override val datagrams: SessionDatagrams,
) : WebTransportSession {
    override val bufferFactory: BufferFactory get() = core.table.link.bufferFactory

    override val clock: Clock get() = core.table.link.clock

    override suspend fun awaitEnd(): End = core.awaitEnd()

    override suspend fun awaitDrain(): Outcome<Unit, Failure> = core.awaitDrain()

    override suspend fun open(wait: Deadline): StreamOpen<WebTransportStream> = core.streams.openBidi(wait)

    override suspend fun openUni(wait: Deadline): StreamOpen<WebTransportSendStream> = core.streams.openUni(wait)

    override suspend fun acceptEach(each: suspend (Arrival<WebTransportStream>) -> Unit): End = core.streams.acceptEach(each)

    override suspend fun acceptUniEach(each: suspend (Arrival<WebTransportReceiveStream>) -> Unit): End = core.streams.acceptUniEach(each)

    override suspend fun close(
        code: WebTransportAppErrorCode,
        reason: String,
    ): End = core.close(code.value, closeReasonOf(reason))

    override fun toString(): String = "WebTransportSession(${core.id}, $protocol, ${core.state()})"
}

/** The session of a server, which alone can ask for a drain. */
internal class Http3ServerSession(
    core: WebTransportSessionCore,
    protocol: WebTransportProtocol,
    datagrams: SessionDatagrams,
) : Http3WebTransportSession(core, protocol, datagrams),
    WebTransportServerSession {
    override fun drain(): Outcome<Unit, Failure> = core.askDrain()
}
