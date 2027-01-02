package com.ditchoom.io

import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.MessageNotSent
import com.ditchoom.outcome.ReadAtLeastFailed
import com.ditchoom.outcome.ReadFailed
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.outcome.WriteFailed

// A link answers a verb with a plain Any: the bytes, Unit, or a Failure, so that a call that is answered at once allocates nothing. The verb
// names the failures it can have; these hand the Failure of the link over as that name. A link that answers any other failure breaks the
// contract of its verb. That is a defect of the engine, and an app is never given an exception for it: the verb answers the end the link
// came to, [End.Lost], with the failure the engine answered as its cause, so that nothing is lost, and the defect is told to [UnnamedFailures].

/** A link answered [failure] to [call], which is none of the failures [call] names. */
class UnnamedFailure
    @InternalIoApi
    constructor(
        val call: String,
        val failure: Failure,
    ) : IllegalStateException("$call answered $failure, which is none of the failures it names")

/**
 * Where the defects of engines are told: an engine answered a verb a failure that the verb does not name. Nothing is set in production, so
 * the verb answers [End.Lost] and goes on. The test kits set [failTests], so that such an answer is an exception in the test that caused it.
 */
@InternalIoApi
object UnnamedFailures {
    @kotlin.concurrent.Volatile
    var sink: (UnnamedFailure) -> Unit = {}

    /** Makes every unnamed failure of an engine throw where it is answered: for the test kits only. */
    fun failTests() {
        sink = { throw it }
    }

    /** An engine answered [call] a [failure] that [call] does not name, and the caller names another case for it: the defect is told, nothing more. */
    fun told(
        call: String,
        failure: Failure,
    ) {
        sink(UnnamedFailure(call, failure))
    }

    internal fun lost(
        call: String,
        failure: Failure,
    ): End.Lost {
        sink(UnnamedFailure(call, failure))
        return End.Lost(LossKind.Other, LossCause.Failed(failure))
    }
}

@InternalIoApi
fun readFailed(failure: Failure): ReadAtLeastFailed = if (failure is ReadAtLeastFailed) failure else UnnamedFailures.lost("read", failure)

@PublishedApi
internal fun readFramedFailed(failure: Failure): ReadFailed =
    if (failure is ReadFailed) failure else UnnamedFailures.lost("read with a decoder", failure)

@InternalIoApi
fun transferFailed(failure: Failure): TransferFailed = if (failure is TransferFailed) failure else UnnamedFailures.lost("transfer", failure)

@PublishedApi
internal fun sendFailed(failure: Failure): SendFailed = if (failure is SendFailed) failure else UnnamedFailures.lost("write", failure)

@InternalIoApi
fun writeFailed(failure: Failure): WriteFailed = if (failure is WriteFailed) failure else UnnamedFailures.lost("write", failure)

@InternalIoApi
fun closeWriteFailed(failure: Failure): CloseWriteFailed =
    if (failure is CloseWriteFailed) failure else UnnamedFailures.lost("closeWrite", failure)

internal fun trySendFailed(failure: Failure): TrySendFailed =
    if (failure is TrySendFailed) failure else UnnamedFailures.lost("trySend", failure)

@PublishedApi
internal fun messageNotSent(failure: Failure): MessageNotSent =
    if (failure is MessageNotSent) failure else UnnamedFailures.lost("send", failure)

/**
 * [this] as a failure of a transfer: itself when it is one, and otherwise the link it ended, [End.Lost], with it as its cause. A failure of the
 * layer above the bytes (an HTTP rule, a file's error) that ends a stream is not lost on the way: it is the [cause][End.Lost.cause] and
 * gives the end its [kind][Failure.kind].
 */
@InternalIoApi
fun Failure.asTransferFailed(): TransferFailed = if (this is TransferFailed) this else End.Lost(LossKind.Other, LossCause.Failed(this))
