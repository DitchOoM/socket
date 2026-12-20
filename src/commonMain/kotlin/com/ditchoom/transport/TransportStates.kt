package com.ditchoom.transport

import com.ditchoom.outcome.Delivery
import com.ditchoom.outcome.FailureFacts.State

/** The states the transport leaves share, built once so that a failure path allocates no state. */
internal object TransportStates {
    val neverOpened: State = State.NeverOpened
    val endedNotSent: State = State.Ended(Delivery.Undelivered.NotSent)
    val endedSentNoAck: State = State.Ended(Delivery.Undelivered.SentNoAck)
    val usableNotSent: State = State.StillUsable(Delivery.Undelivered.NotSent)
    val usableSentNoAck: State = State.StillUsable(Delivery.Undelivered.SentNoAck)
}
