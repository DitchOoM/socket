package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.Fields
import kotlin.jvm.JvmInline

/** A client's ask for one WebTransport session: the Extended CONNECT's target and what it offers. */
internal class WebTransportRequest(
    /** The host the session is asked of, sent as `:authority`. */
    val authority: Authority,
    val path: String = "/",
    /** Offered in `WT-Available-Protocols`, in preference order; empty offers none. */
    val protocols: List<String> = emptyList(),
    /** Extra request fields, sent after the pseudo-headers. A Host among them is not sent: [authority] is the host. */
    val headers: Fields = Fields.Empty,
    /**
     * How long the server's answer to the CONNECT may take once it was sent, in all, whatever interim heads or parts of a head come meanwhile: past
     * it the stream is reset and the connect is [com.ditchoom.webtransport.SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed]. Fifteen seconds by default, as the openers of HTTP
     * tunnels have. A wait of its own: it follows neither the connect limit nor the read policy of the `TransportConfig`.
     * [Deadline.UntilClosed] waits for as long as the connection is open.
     */
    val answerWait: Deadline = Deadline.Within(PROTOCOL_WAIT),
)

/** A session's id: the id of the stream its CONNECT went on. */
@ExperimentalHttpApi
@JvmInline
public value class WebTransportSessionId(
    public val connectStream: QuicStreamId,
)
