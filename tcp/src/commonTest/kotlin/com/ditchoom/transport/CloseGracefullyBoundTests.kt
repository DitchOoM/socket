@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.MemoryLink
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * What a connection's graceful close waits for the writes still owed is exactly the connection's write policy: no cap of the
 * close's own, for a policy without an end and for one with an end.
 */
class CloseGracefullyBoundTests {
    /** Records the bound the close asked the flush to keep, and answers that writes are owed, so the caller returns at once. */
    private class Recording : ScopedSends() {
        var bound: Deadline? = null

        override fun turnDue(): Boolean = false

        override suspend fun giveTurn() = Unit

        override fun closeAfterFlush(
            policy: Deadline,
            owed: () -> Unit,
            then: suspend () -> Unit,
        ): Boolean {
            bound = policy
            owed()
            return true
        }

        override val memory: BufferFactory get() = error("unused")

        override fun chain(): ChainedWriteBuffer = error("unused")

        override fun sendNow(
            bytes: ReadBuffer,
            policy: Deadline,
        ): Any = error("unused")

        override suspend fun sendWaiting(
            now: Any,
            bytes: ReadBuffer,
            policy: Deadline,
        ): Any = error("unused")

        override suspend fun sendRunsWaiting(
            now: Any,
            segments: ByteSegments,
            policy: Deadline,
        ): Any = error("unused")

        override fun <T> valueNow(
            value: T,
            encoder: Encoder<T>,
        ): Any = error("unused")

        override suspend fun <T> valueWaiting(
            value: T,
            encoder: Encoder<T>,
            policy: Deadline,
        ): Any = error("unused")

        override fun sendDone(bytes: PlatformBuffer) = error("unused")
    }

    private suspend fun boundOf(policy: Deadline): Deadline? {
        val sends = Recording()
        sends.closeGracefully(MemoryLink().linkReads, policy) { error("the background close is the flush's to start") }
        return sends.bound
    }

    @Test
    fun aPolicyWithoutAnEndIsNotCapped() = runTest { assertSame(Deadline.UntilClosed, boundOf(Deadline.UntilClosed)) }

    @Test
    fun aPolicyWithAnEndIsPassedAsItIs() =
        runTest {
            val policy = Deadline.Within(90.seconds)
            assertEquals<Deadline?>(policy, boundOf(policy))
        }
}
