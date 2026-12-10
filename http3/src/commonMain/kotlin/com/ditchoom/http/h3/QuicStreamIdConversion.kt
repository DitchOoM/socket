package com.ditchoom.http.h3

import com.ditchoom.quic.QuicStreamId

/** The HTTP/3 name of a QUIC stream id: the same 62-bit value, no allocation. */
internal fun QuicStreamId.toHttp3StreamId(): Http3StreamId = Http3StreamId(id)
