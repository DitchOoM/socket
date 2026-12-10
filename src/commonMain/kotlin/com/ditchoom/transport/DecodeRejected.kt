package com.ditchoom.transport

import com.ditchoom.outcome.Rejected

/**
 * [receive]'s decoder would not have a message, and threw [thrown]. The message was skipped, the link is open, and the next
 * [receive] goes on after it. (A message whose end cannot be found answers an [com.ditchoom.outcome.End] instead.)
 */
class DecodeRejected internal constructor(
    val thrown: Exception,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/DecodeRejected(thrown=$thrown)"
}
