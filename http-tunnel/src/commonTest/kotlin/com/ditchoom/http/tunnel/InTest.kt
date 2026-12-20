package com.ditchoom.http.tunnel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/** A test body on real time: the scripted peers and the sessions run on [Dispatchers.Default], as the stream contracts do. */
internal fun inTest(body: suspend CoroutineScope.() -> Unit): TestResult =
    runTest(timeout = 60.seconds) { withContext(Dispatchers.Default) { body() } }
