package com.ditchoom.quic.quiche.core.udp

/** What becomes of a client's connection when its carrying socket fails for good. */
internal enum class OnSocketLoss {
    /** It ends: it does not move on its own, or the socket is the caller's. */
    Ends,

    /** It lives on without a path and asks for another socket, until one carries or its idle timeout ends it. */
    Replaced,
}
