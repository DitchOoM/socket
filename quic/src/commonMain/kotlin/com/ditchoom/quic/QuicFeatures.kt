package com.ditchoom.quic

import com.ditchoom.outcome.Feature

/** The features QUIC and its extensions negotiate, named in `NotNegotiated`. Ids carry QUIC's prefix (0x5155, "QU"). */
object QuicFeatures {
    /** RFC 9221 unreliable datagrams: this side or the peer did not advertise them. */
    val Datagrams: Feature = Feature(0x5155_0001)
}
