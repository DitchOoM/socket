package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals

/** What trying again promises is a field of the end, never a bit of the kind's number: a module picks its numbers freely. */
@OptIn(InternalOutcomeApi::class)
class LossKindRetryTests {
    @Test
    fun aLossOfAnyKindIsTransient() {
        val kinds =
            listOf(
                LossKind.IdleTimeout,
                LossKind.KeepAliveUnanswered,
                LossKind.NetworkGone,
                LossKind.StatelessReset,
                LossKind.Other,
                LossKind.MessageBoundary,
                LossKind.EndUnconfirmed,
                LossKind.HandshakeUnanswered,
                LossKind.PeerUnanswered,
                LossKind.DestroyedByOs,
                LossKind.CallSilent,
            ) + List(32) { LossKind(1 shl it) } + LossKind(-1)
        for (kind in kinds) assertEquals<FailureFacts.Retry>(FailureFacts.Retry.Transient, End.Lost(kind).retry, "$kind")
    }

    @Test
    fun aRefusalForGoodSaysSoWhateverItsKind() {
        val end = End.Lost.refusedForGood(LossKind.Other)
        assertEquals<FailureFacts.Retry>(FailureFacts.Retry.NotAsIs, end.retry)
        assertEquals("Failure/End/Broke/Lost(why=Other, refusedForGood)", end.toString())
    }
}
