package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress

/** A dial to exactly [endpoints], in the order they are tried, presenting [identity]: a test that scripts which addresses answer. */
internal fun candidatesDial(
    endpoints: List<SocketAddress>,
    identity: String,
): Dial.Endpoints = Dial.Endpoints(endpoints.first(), endpoints.drop(1), Host(identity))
