package com.ditchoom.io

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Whether the block that had a stream asked for the end of its sending direction ([SendStream.closeWrite]), also when that call never returned. */
@InternalIoApi
enum class FinishAsked { No, Yes }

/** What becomes of the sending direction of a stream the peer opened, once the block that had it is over ([sendAfter]). */
@InternalIoApi
enum class SendAfterBlock {
    /** It is finished: what the block wrote leaves first, then the end that tells the peer it has everything. */
    Finish,

    /** It is reset. What was written may still arrive, where the engine can tell; no end says that it is everything. */
    Reset,

    /** It is reset at once: what was written and did not leave yet does not. */
    Cut,
}

/**
 * The one rule for how a block's end ends its stream, as [BidiStreams.acceptEach] promises it. Only a block that returned, or that asked for the end
 * itself, gets a finish: the peer takes one as the word that it has the whole answer.
 */
@InternalIoApi
fun WorkEnd.sendAfter(finish: FinishAsked): SendAfterBlock =
    when (finish) {
        FinishAsked.Yes -> SendAfterBlock.Finish
        FinishAsked.No ->
            when (this) {
                WorkEnd.Returned -> SendAfterBlock.Finish
                is WorkEnd.Cancelled, WorkEnd.NeverRan -> SendAfterBlock.Reset
                is WorkEnd.Threw -> SendAfterBlock.Cut
            }
    }

/**
 * Runs [work] and tells [after] how it ended, also in a coroutine that is cancelled, then throws what [work] threw. For an engine whose end of a
 * stream may have to wait, which the `onEnd` of a [startOwed] cannot.
 */
@InternalIoApi
suspend inline fun toldItsEnd(
    crossinline after: suspend (WorkEnd) -> Unit,
    work: suspend () -> Unit,
) {
    val how =
        try {
            work()
            WorkEnd.Returned
        } catch (thrown: Throwable) {
            endOf(thrown)
        }
    withContext(NonCancellable) { after(how) }
    how.raise()
}
