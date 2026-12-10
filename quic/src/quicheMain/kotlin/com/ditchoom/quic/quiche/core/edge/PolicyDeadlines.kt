package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.transport.Deadline
import kotlin.time.Duration

/** How long each read or write under [policy] may wait. */
internal fun deadlineOf(policy: Deadline): Duration = policy.toDuration()
