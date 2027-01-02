@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportCloseText
import com.ditchoom.webtransport.WebTransportProtocol
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportServerSession
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportSessionCut
import com.ditchoom.webtransport.WebTransportStream
import kotlin.time.Duration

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

    override suspend fun awaitDrain(): Outcome<Unit, End> = core.awaitDrain()

    override suspend fun open(wait: Deadline): Outcome<WebTransportStream, StreamNotOpened> = core.streams.openBidi(wait)

    override suspend fun openUni(wait: Deadline): Outcome<WebTransportSendStream, StreamNotOpened> = core.streams.openUni(wait)

    override suspend fun acceptEach(each: suspend (WebTransportStream) -> Unit): End = core.streams.acceptEach(each)

    override suspend fun acceptUniEach(each: suspend (WebTransportReceiveStream) -> Unit): End = core.streams.acceptUniEach(each)

    override suspend fun close(
        code: CloseCode,
        within: Duration,
    ): ShutdownReport = closeWith(WebTransportAppErrorCode.from(code), "", within)

    override suspend fun close(
        code: CloseCode,
        text: WebTransportCloseText,
        within: Duration,
    ): ShutdownReport = closeWith(WebTransportAppErrorCode.from(code), text.text(), within) // read now, before the caller may leave

    private suspend fun closeWith(
        code: WebTransportAppErrorCode,
        reason: String,
        within: Duration,
    ): ShutdownReport =
        when (val left = core.close(code.value, reason, within).leftAs) {
            // May it say Confirmed? No: the session's close is the CLOSE_WEBTRANSPORT_SESSION capsule, and nothing here sees the acknowledgement of the bytes
            // of its streams (the connection counts those): HandedOver.
            SessionLeftAs.InOrder -> handedOver()
            is SessionLeftAs.CutShort -> shutdownReportOf(listOf(WebTransportSessionCut(core.name(), left.why)))
        }

    override suspend fun abort(code: CloseCode) = core.abort(WebTransportAppErrorCode.from(code).value, "")

    override suspend fun abort(
        code: CloseCode,
        text: WebTransportCloseText,
    ) = core.abort(WebTransportAppErrorCode.from(code).value, text.text())

    override fun toString(): String = "WebTransportSession(${core.id}, $protocol, ${core.state()})"
}

/** The session of a server, which alone can ask for a drain. */
internal class Http3ServerSession(
    core: WebTransportSessionCore,
    protocol: WebTransportProtocol,
    datagrams: SessionDatagrams,
) : Http3WebTransportSession(core, protocol, datagrams),
    WebTransportServerSession {
    override fun drain(): Outcome<Unit, End> = core.askDrain()
}
