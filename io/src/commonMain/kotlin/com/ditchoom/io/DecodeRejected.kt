package com.ditchoom.io

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor

/**
 * The decoder of a [read] would not have a message, and threw [thrown]. The message was skipped, the link is open, and the next
 * [read] goes on after it. (A message whose end cannot be found answers an [com.ditchoom.outcome.End] instead.)
 */
@OptIn(ProtocolAuthor::class)
class DecodeRejected
    @InternalIoApi
    constructor(
        val thrown: Exception,
    ) : Failure {
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/DecodeRejected(thrown=$thrown)"
    }
