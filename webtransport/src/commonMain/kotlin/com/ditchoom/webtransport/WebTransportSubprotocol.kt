package com.ditchoom.webtransport

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/** The application protocol a session agreed: the server's choice from what the client offered (draft-ietf-webtrans-http3-17 section 3.3). */
@ExperimentalIoApi
sealed interface WebTransportSubprotocol {
    /** Nothing was negotiated. */
    data object None : WebTransportSubprotocol

    /** The server chose [name] from the client's offer. */
    @Value
    class Chosen(
        val name: String,
    ) : WebTransportSubprotocol
}
