package com.ditchoom.http.h3

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The longest HTTP/3 waits, by itself, for what its peer already owes it as part of the protocol: the peer's SETTINGS, the first bytes of a stream the peer opened, a WebTransport stream's session. A plain connection waits without a limit
 * (`TransportConfig.readPolicy` defaults to none), but this connection would otherwise park a handler for as long as the peer likes
 * on a peer that opened a stream and said nothing. Not the app's to set: what an app reads is its own call's policy. It is also what a CONNECT's
 * answer has when the request names no other (`WebTransportRequest.answerWait`).
 */
internal val PROTOCOL_WAIT: Duration = 15.seconds
