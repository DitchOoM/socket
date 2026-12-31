@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.quic.QuicStreamUnfinished
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group

/**
 * One WebTransport session that had not ended when its connection did, or whose own end came to its limit before the peer had acknowledged what
 * was finished: its [id], and the [streams] it still had a direction open on, or that were cut at that limit, that owed the peer bytes, in the stream's own delivery words (as `QuicUnfinished.streams` lists them). A stream the session had
 * already left on both sides is not listed here, though the connection's own `QuicUnfinished` still lists it if bytes were owed.
 */
@ExperimentalHttpApi
public class WebTransportSessionUnfinished internal constructor(
    public val id: WebTransportSessionId,
    public val streams: List<QuicStreamUnfinished>,
) {
    override fun toString(): String = "WebTransportSessionUnfinished(${id.connectStream}, streams=${streams.size})"
}

/**
 * One HTTP/3 connection that ended with WebTransport sessions unfinished (the [Unfinished] of `Http3Connection.close(how)` and of an
 * owner's `shutdown`, beside the connection's own `QuicUnfinished`): the [sessions] that were open or ended with something undelivered, oldest first, and the
 * [datagramsNotSent] that never left the connection (a datagram that left has no ack and is never listed). [why] says what cut them
 * short. A connection whose sessions all ended with everything delivered is not listed.
 *
 * An owner of a session on a connection that is somebody else's ([webTransportEngine]) answers a [com.ditchoom.webtransport.WebTransportSessionCut] for it instead.
 */
@ExperimentalHttpApi
public class WebTransportUnfinished internal constructor(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    public val sessions: List<WebTransportSessionUnfinished>,
    public val datagramsNotSent: Int,
) : Unfinished {
    override fun describe(out: FactWriter) {
        for (session in sessions) {
            out.group("session${session.id.connectStream.id}", Shown("WebTransportSession")) {
                session.streams.forEach { it.describe(this) }
            }
        }
        out.put("datagramsNotSent", datagramsNotSent)
    }

    override fun toString(): String = "WebTransportUnfinished($at, $why, sessions=${sessions.size}, datagramsNotSent=$datagramsNotSent)"
}
