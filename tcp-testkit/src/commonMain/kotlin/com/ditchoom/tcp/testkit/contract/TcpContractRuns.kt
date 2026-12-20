package com.ditchoom.tcp.testkit.contract

import com.ditchoom.io.ByteIn
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.TestStartMarker
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * Runs a TCP contract body on real time, on one thread of [Dispatchers.Default]: `runTest` alone skips virtual time whenever the body
 * waits, and an engine that bounds a wait with a coroutine timeout (Network.framework, Node, io_uring) would see it fire while the
 * platform's own event is still on its way. `runTest` still gives the body its overall limit and failure reporting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun runTcpContract(
    factory: ContractFactory<*>,
    body: suspend CoroutineScope.() -> Unit,
): TestResult = runTcpContract(factory::dispose, body)

/** As above, ending with [teardown]: awaited, and not cancellable, however the test ended, so the next one starts from nothing left open. */
internal fun runTcpContract(
    teardown: suspend () -> Unit,
    body: suspend CoroutineScope.() -> Unit,
): TestResult {
    // Made before the coroutine starts: inside it, the frames name the machinery and not the test that called.
    TestStartMarker.record(Throwable())
    return runTest {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            try {
                body()
            } finally {
                withContext(NonCancellable) { teardown() }
            }
        }
    }
}

/** Everything a read loop took as UTF-8 text, and the [End] it came to. */
internal class ReadToEnd(
    val text: String,
    val end: End,
)

internal suspend fun ByteIn.readToEnd(): ReadToEnd {
    val all = StringBuilder()
    val end = readEach { all.append(readString()) }
    return ReadToEnd(all.toString(), end)
}

/** Fails the test with the failure a verb answered. */
internal fun Outcome<*>.mustSucceed() {
    fold({ }, { throw AssertionError("expected the verb to succeed, it failed with $it") })
}

/** The failure a verb answered; fails the test when it succeeded. */
internal fun Outcome<*>.failureOrFail(): Failure = fold({ throw AssertionError("expected a failure, the verb succeeded") }, { it })
