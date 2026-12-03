package com.ditchoom.socket.http3

import com.ditchoom.socket.quic.DatagramSupport
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicStreamLimit

/** Whether the QUIC connection under HTTP/3 carries what WebTransport needs of it. */
internal enum class WebTransportTransport {
    /** Plain HTTP/3: no datagrams, and a client accepts no bidirectional stream. */
    Off,

    /** WebTransport: datagrams on (RFC 9221), and a client accepts the bidirectional streams a server opens for a session. */
    On,
    ;

    /** How many bidirectional streams an HTTP/3 client accepts by default: a server opens none unless a session needs them. */
    fun clientBidirectionalLimit(): QuicStreamLimit =
        when (this) {
            Off -> QuicStreamLimit(0u)
            On -> QuicStreamLimit.Default
        }
}

/** These options with datagrams on when [transport] is WebTransport and the caller chose none; a caller's own bounds are kept. */
internal fun QuicOptions.withWebTransportDatagrams(transport: WebTransportTransport): QuicOptions =
    when (transport) {
        WebTransportTransport.Off -> this
        WebTransportTransport.On ->
            when (datagrams) {
                DatagramSupport.Disabled -> copy(datagrams = DatagramSupport.Enabled())
                is DatagramSupport.Enabled -> this
            }
    }
