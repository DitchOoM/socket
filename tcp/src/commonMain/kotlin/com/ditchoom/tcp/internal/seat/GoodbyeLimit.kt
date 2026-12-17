package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.Deadline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How long the goodbye of a graceful close may take once everything written is on its way: the connection's write policy, at
 * most [GOODBYE_LIMIT], so a peer that stopped reading never keeps a closed connection's memory or descriptor. It bounds the
 * goodbye (the TLS close_notify and the drain of what the peer still sends) only, never the writes still owed.
 */
internal fun goodbyeLimit(policy: Deadline): Duration = minOf(policy.toDuration(), GOODBYE_LIMIT)

internal val GOODBYE_LIMIT = 5.seconds
