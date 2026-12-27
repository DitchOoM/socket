package com.ditchoom.http.h3.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicConnectionEnd

/** How an [Http3Connection] ended: by a protocol error this endpoint detected, or by the transport's own end. */
@ExperimentalHttpApi
public sealed interface Http3ConnectionEnd {
    /** A fatal connection-level protocol error (RFC 9114 §8) ended it; [error] carries the code sent in CONNECTION_CLOSE. */
    @Value
    public class ProtocolError(
        public val error: Http3StreamException,
    ) : Http3ConnectionEnd

    /** The connection ended without an HTTP/3 protocol error; [end] says who or what closed it. */
    @Value
    public class Ended(
        public val end: QuicConnectionEnd,
    ) : Http3ConnectionEnd
}
