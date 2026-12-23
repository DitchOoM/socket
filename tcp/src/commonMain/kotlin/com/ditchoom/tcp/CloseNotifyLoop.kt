package com.ditchoom.tcp

/** What one turn of a TLS library's shutdown call came to. A failure is thrown by the caller of the loop, not one of these. */
internal enum class ShutdownStep {
    /** Our close_notify is out: the library has handed it to the socket. */
    Sent,

    /** The socket cannot take more now: wait until it can be written to, then call again. */
    WaitToWrite,

    /** The library wants the peer's bytes before it goes on: wait until the socket can be read from, then call again. */
    WaitToRead,
}

/** How sending our close_notify ended. */
internal sealed interface AlertOutcome {
    /** The library handed the whole alert to the socket. */
    data object Sent : AlertOutcome

    /** The limit ran out first: none, or part, of the alert is out, and none will be sent. */
    data object GaveUp : AlertOutcome
}

/**
 * Sends our close_notify through [step] (one call of the library's shutdown), waiting through [wait] whenever it says the socket
 * is not ready, until the one moment the caller fixed, which [passed] asks about and [wait] ends at. The one place the alert's loop lives, so the platform that has
 * it is a few lines of glue and the loop is held by tests of its own over scripted turns: every wait is taken (a wait the loop
 * skipped would send the alert in a busy loop or never), and a moment that has passed ends the loop, before another wait, and by
 * [wait] answering that it timed out.
 *
 * [wait] answers true when the moment came before the socket was ready. A cancellation propagates: it is the caller's.
 */
internal suspend fun sendCloseNotifyWithin(
    step: suspend () -> ShutdownStep,
    passed: () -> Boolean,
    wait: suspend (ShutdownStep) -> Boolean,
): AlertOutcome {
    while (true) {
        val next = step()
        if (next == ShutdownStep.Sent) return AlertOutcome.Sent
        if (passed() || wait(next)) return AlertOutcome.GaveUp
    }
}
