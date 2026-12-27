package com.ditchoom.io

import com.ditchoom.outcome.Failure

/**
 * Writes all of [portion] as one message, waiting while the peer takes none, and runs one of the two: [written] when all of it went,
 * [failed] with how the link ended under it. For bytes the caller only lends, in as many buffers as there are.
 *
 * No answer can be dropped: a [ByteLink] that took a portion for written without asking would lose the bytes and tell
 * nobody, so a caller cannot write one without saying what a failure does.
 */
@InternalIoApi
suspend inline fun <R> ChunkedSends.write(
    portion: Portion,
    written: () -> R,
    failed: (Failure) -> R,
): R {
    var sent = sendPortionNow(portion)
    if (sent !== Unit && sent !is Failure) sent = sendPortionWaiting(sent, portion)
    if (turnDue()) giveTurn()
    return if (sent is Failure) failed(sent) else written()
}
