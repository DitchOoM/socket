package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** A protocol's own failures, as a binding declares them: one sealed family per group it has leaves in. */
sealed interface EchoUnavailable : Unavailable {
    /** Busy now; the peer may have acted on it. */
    object Busy : EchoUnavailable

    /** The peer said it did not act on it. */
    object NotProcessed : EchoUnavailable
}

sealed interface EchoRejected : Rejected {
    object TooLarge : EchoRejected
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
            EchoUnavailable.NotProcessed -> Repeat.Always
            is Unavailable -> Repeat.WhenSafe
            is End, is Rejected -> Repeat.Never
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
