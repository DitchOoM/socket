package com.ditchoom.transport

import com.ditchoom.outcome.DeliveryAtFailure
import com.ditchoom.outcome.FailureFacts.State

/** The states the transport leaves share, built once so that a failure path allocates no state. */
internal object TransportStates {
    val neverOpened: State = State.NeverOpened
    val endedNotSent: State = State.Ended(DeliveryAtFailure.NotSent)
    val endedSentNoAck: State = State.Ended(DeliveryAtFailure.SentNoAck)
    val usableNotSent: State = State.StillUsable(DeliveryAtFailure.NotSent)
    val usableSentNoAck: State = State.StillUsable(DeliveryAtFailure.SentNoAck)
}
