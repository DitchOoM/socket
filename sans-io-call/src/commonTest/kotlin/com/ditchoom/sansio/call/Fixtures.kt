package com.ditchoom.sansio.call

import com.ditchoom.sansio.End
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Gone
import com.ditchoom.sansio.NeverThis
import com.ditchoom.sansio.NotNow
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** A protocol's own failure type, as a binding declares it: sealed, each leaf in exactly one group. */
sealed interface EchoFailure {
    val kind: FailureKind

    class Busy :
        EchoFailure,
        NotNow {
        override val kind: FailureKind get() = FailureKind.Busy
    }

    class NotProcessed :
        EchoFailure,
        NotNow {
        override val kind: FailureKind get() = FailureKind.NotProcessed
    }

    class Closed(
        override val end: End<*>,
    ) : EchoFailure,
        Gone {
        override val kind: FailureKind get() = FailureKind.Ended
    }

    class TooLarge :
        EchoFailure,
        NeverThis {
        override val kind: FailureKind get() = FailureKind.LimitExceeded
    }

    /** What generic code decided (retry budget spent, a breaker open), in this protocol's type. */
    class Refused(
        override val kind: FailureKind,
    ) : EchoFailure,
        NotNow
}

/** A pooled exchange as a binding keeps one: the call's info and its terminal attempt. */
class EchoCall(
    override var id: CallId,
    override val replay: ReplaySafety,
) : CallInfo,
    Attempt<String, EchoFailure> {
    override val resume: Resume get() = Resume.FromStart
    var answers: ArrayDeque<CallResult<String, EchoFailure>> = ArrayDeque()
    var runs = 0

    override suspend fun run(): CallResult<String, EchoFailure> {
        runs++
        return answers.removeFirstOrNull() ?: CallResult.ok("echo")
    }

    override fun failure(kind: FailureKind): EchoFailure = EchoFailure.Refused(kind)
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
