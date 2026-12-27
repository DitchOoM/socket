@file:OptIn(InternalOutcomeApi::class)

package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.passes
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** A protocol's own failures, as a binding declares them: one sealed family, each leaf with its kind. */
@OptIn(ProtocolAuthor::class)
sealed interface EchoFailure : Failure {
    /** Busy now; the peer may have acted on it. */
    object Busy : EchoFailure {
        override val kind: FailureKind get() = FailureKind.busy
    }

    /** The peer said it did not act on it. */
    object NotProcessed : EchoFailure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    object TooLarge : EchoFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall
    }
}

/** A pooled exchange as a binding keeps one: the call's info and its terminal attempt. */
class EchoCall(
    override var id: CallId,
    override val replay: ReplaySafety,
) : CallInfo,
    Attempt<String> {
    override val resume: Resume get() = Resume.FromStart
    var answers: ArrayDeque<CallResult<String>> = ArrayDeque()
    var runs = 0

    override suspend fun run(): CallResult<String> {
        runs++
        return answers.removeFirstOrNull() ?: CallResult.ok("echo")
    }

    override fun repeat(why: Failure): Repeat =
        when (why) {
            EchoFailure.NotProcessed -> Repeat.Always
            is End -> Repeat.Never
            else -> if (why.kind.passes) Repeat.WhenSafe else Repeat.Never
        }
}

/** Runs [block] on the test's thread until it first suspends; [result] is set once it returns. */
class Started<T>(
    block: suspend () -> T,
) {
    var result: Result<T>? = null

    init {
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
    }

    val value: T get() = result!!.getOrThrow()
}
