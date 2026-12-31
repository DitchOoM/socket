package com.ditchoom.io.testkit.contract

import com.ditchoom.io.testkit.TestStartMarker
import com.ditchoom.io.testkit.awaitTeardown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * Runs a stream contract on real time. `runTest` alone skips virtual time whenever the test body waits, and an engine that bounds
 * a wait with a coroutine timeout (Network.framework, Node, io_uring read and write deadlines, even an infinite one) would see it
 * fire while the platform's own event is still on its way. The body runs on one thread of [Dispatchers.Default] (so what a contract starts in order stays in order), where a delay is a real one,
 * and `runTest` still gives the test its overall time limit and failure reporting. The test ends by awaiting the [factory]'s dispose, and
 * records where it started in [TestStartMarker].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun runContractTest(
    factory: ContractFactory<*>,
    body: suspend CoroutineScope.() -> Unit,
): TestResult {
    // Made before the coroutine starts: inside it, the frames name the machinery and not the test that called.
    TestStartMarker.record(Throwable())
    // A contract fails on an engine that answers a failure its verb does not name (the one place: io's UnnamedFailures).
    @OptIn(com.ditchoom.io.InternalIoApi::class)
    com.ditchoom.io.UnnamedFailures
        .failTests()
    return runTest {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            try {
                body()
            } finally {
                // Awaited: the test is over however it ended, and the next one starts from nothing left open.
                awaitTeardown { factory.dispose() }
            }
        }
    }
}
