@file:OptIn(EngineApi::class, InternalSocketApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.StreamsTransport
import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.InternalSocketApi

/**
 * A sans-io [Transport] over this session's streams, the same on every engine: every [Transport.run] opens a bidirectional stream and pumps
 * a protocol's session over it until the stream ends. A reconnect opens the next stream in the same WebTransport session; once that has
 * ended, every run answers how it ended.
 *
 * ```kotlin skip="the session is the protocol's own"
 * connectWebTransport(Http3WebTransport(Quiche), url) {   // in a page: BrowserWebTransport()
 *     val closed = session.runOn(streamTransport())
 * }.orReturn { return Outcome.failed(it) }
 * ```
 *
 * The machine's `Mark.Finished` is our FIN, `Want.stop(code)` is STOP_SENDING and `Next.abort(code)` resets both directions with `code`; a
 * peer's reset ends the link `End.PeerReset(code)`. The codes are WebTransport's 32 bits ([WebTransportAppErrorCode]), which the engine maps
 * into HTTP/3's range and back, so a machine names the application's own number. One that needs more than 32 bits is the machine's mistake:
 * the run ends with [CodeOutOfRange] thrown, its stream reset with code 0.
 *
 * What a page cannot know, it is not told:
 * - **How many streams the server allows.** A run at the limit waits until the browser makes the stream, as on every engine, but a page has
 *   no number to ask for beforehand. A run given up meanwhile resets the stream should the browser still make it.
 * - **The code of some resets.** Where the browser reports a reset without its code, the link ends `End.PeerReset(EndCode.None)`: no code is
 *   made up, and `EndCode.None` is not a peer's code 0.
 * - **Why a session was lost.** It ends `End.Lost(LossKind.Other)`; only a close carries the peer's code and reason.
 *
 * A write that lends the machine its caller's buffer (an HTTP/2 answer over this transport) and then gives up comes back once the peer took
 * what was on its way, or the session ended: the stream reads that buffer until then.
 */
@ExperimentalSansIoApi
@ExperimentalIoApi
fun WebTransportSession.streamTransport(
    /** The clock the protocol's deadlines run on: the session's own, which a simulation gave its engine. */
    clock: Clock = this.clock,
): Transport = WebTransportStreamTransport(this, clock)

@ExperimentalSansIoApi
private class WebTransportStreamTransport(
    private val session: WebTransportSession,
    clock: Clock,
) : StreamsTransport<WebTransportAppErrorCode, WebTransportStream>(session, clock) {
    override val memory: BufferFactory get() = session.bufferFactory

    override fun codeOf(code: EndCode): WebTransportAppErrorCode =
        when (code) {
            EndCode.None -> WebTransportAppErrorCode.None
            is WireCode -> {
                val wire = code.wire
                if (wire !in 0..UInt.MAX_VALUE.toLong()) throw CodeOutOfRange(wire)
                WebTransportAppErrorCode(wire.toUInt())
            }
        }

    override fun toString(): String = "WebTransportStreamTransport($session)"
}
