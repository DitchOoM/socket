package com.ditchoom.io.loop.testkit

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * Blocks the calling thread (never the loop's) until the loop ran the marker, for a caller that is not a coroutine (a hook a
 * test hands the code under test). Answers null if [hangGuard] passed first: a guard that turns a lost loop into a failed
 * test, not a bound the test depends on.
 */
fun TurnMark.awaitBlocking(hangGuard: Duration): Turn? = runBlocking { withTimeoutOrNull(hangGuard) { await() } }
