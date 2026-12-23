@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * What an interceptor adds to a dial, measured where it happens: on the calling thread, around a dial that answers at once
 * (so no thread change is in the window), and that a config with none has no chain at all.
 *
 * With no interceptor a connect, a stream open, a request and a session open run themselves: the config's chain is
 * `Interceptors.None` and nothing is built (the A/B of the whole connect is in docs/perf-log.md). With one that only passes the
 * call on, a dial costs the call ([OpenCall]), the attempt, one chain layer and the answer's box, and a read, a write or a
 * packet costs nothing, because the interceptor is not on those paths.
 */
class DialInterceptorAllocationTest {
    /** An interceptor whose last act is the rest of the chain: a tail call, no frame of its own. */
    private object Tail : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = attempt.run()
    }

    @Test
    fun aConfigWithNoInterceptorHasNoChain() {
        assertSame(Interceptors.None, TransportConfig.Default.interceptorChain)
        assertEquals(emptyList(), TransportConfig.Default.interceptors)
        assertEquals(
            1,
            TransportConfig.Default
                .withInterceptor(Tail)
                .interceptorChain.size,
        )
    }

    @Test
    fun aPassThroughInterceptorCostsTheCallAndItsAttemptOnTheDialOnly() =
        runBlocking {
            val chain = TransportConfig.Default.withInterceptor(Tail).interceptorChain

            suspend fun dial() =
                object : DialOpen<Unit>(TransportConfig.Default.releases) {
                    override suspend fun open() = Outcome.ok(Unit)

                    override suspend fun release(value: Unit) = Unit
                }.through(chain, OpenCall(OpenKind.Dial, OpenTarget.Named("tcp h:1"), ReplaySafety.Safe))
            repeat(WARM_UP) { dial() }
            val bytes = AllocationWindows.smallestOf { runBlocking { dial() } }
            println("a dial through one pass-through interceptor allocates $bytes B on the calling thread")
            PerfEvidence.record(
                DialInterceptorAllocationTest::class.java,
                "dial",
                "bytes per intercepted dial (call, attempt, layer, box)",
                bytes,
                "bytes",
            )
            assertEquals(INTERCEPTOR_BYTES_PER_DIAL, bytes)
        }

    private companion object {
        const val WARM_UP = 5_000

        /** Of which 168 B are this test's `runBlocking`, 48 B the call and 32 B the chain layer; the rest is the attempt, its frames and its boxes. */
        const val INTERCEPTOR_BYTES_PER_DIAL = 464L
    }
}
