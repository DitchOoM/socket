package com.ditchoom.udp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * The #277 regression on the real sockets of every platform: staging a send used to go through
 * `ReadBuffer.slice()`, whose pooled form holds a reference the send path never released — so every
 * send leaked one chunk out of the caller's [com.ditchoom.buffer.pool.BufferPool]. The assertion is
 * in [assertSendReturnsPooledChunkToPool]; the runner is common.
 */
class PooledSendLifetimeTests {
    @Test
    fun sendReturnsPooledChunkToPool() =
        runTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withTimeout(20_000) { assertSendReturnsPooledChunkToPool() }
            }
        }
}
