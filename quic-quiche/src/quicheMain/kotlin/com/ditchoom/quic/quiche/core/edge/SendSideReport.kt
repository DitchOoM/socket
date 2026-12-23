package com.ditchoom.quic.quiche.core.edge

/** [state] as a failure's report reads it. */
internal fun reportOf(state: OutboxState): String =
    when (state) {
        is OutboxState.Open -> "open"
        is OutboxState.FinishAsked -> "FIN asked at byte ${state.at}"
        is OutboxState.Closing -> "closing, was ${reportOf(state.was)}"
        is OutboxState.FinTaken -> "FIN taken by quiche"
        is OutboxState.ResetHere -> "reset here"
        is OutboxState.Over -> "over: ${state.why}"
    }

/** [sender] as a failure's report reads it: the waiting caller's continuation names its coroutine. */
internal fun reportOf(sender: OutboxSender.Alone): String =
    when (sender) {
        is OutboxSender.Free -> "free"
        is OutboxSender.Sending -> "held by a sending call"
        is OutboxSender.Waiting -> "held by a call waiting for ${sender.wants}: ${sender.caller}"
    }
