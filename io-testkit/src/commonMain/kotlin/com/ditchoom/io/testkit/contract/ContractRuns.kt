package com.ditchoom.io.testkit.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * Runs a stream contract on real time. `runTest` alone skips virtual time whenever the test body waits, and an engine that bounds
 * a wait with a coroutine timeout (Network.framework, Node, io_uring read and write deadlines, even an infinite one) would see it
 * fire while the platform's own event is still on its way. The body runs on [Dispatchers.Default], where a delay is a real one,
 * and `runTest` still gives the test its overall time limit and failure reporting.
 */
internal fun runContractTest(body: suspend CoroutineScope.() -> Unit): TestResult = runTest { withContext(Dispatchers.Default) { body() } }
