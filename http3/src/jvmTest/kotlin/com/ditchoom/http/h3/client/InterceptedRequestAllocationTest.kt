@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.onlyC1
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicStream
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What one HTTP/3 request through one interceptor that only passes it on allocates more than the same request with none: the call and its
 * name, the attempt, one chain layer, and the frames and boxes of their answers.
 */
class InterceptedRequestAllocationTest {
    private object Tail : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = attempt.run()
    }

    private suspend fun CoroutineScope.connectionOver(config: TransportConfig): Http3Connection {
        val bidi =
            ArrayDeque<QuicStream>(
                List(REQUESTS) {
                    val wire = PushedStream()
                    wire.push(H3Wire.headers(":status" to "200"))
                    wire.finish()
                    FakeStream(4L * it, wire)
                },
            )
        val connection = FakeQuicConnection(ArrayDeque(uniSinks(*clientUniIds)), incoming = listOf(H3Wire.control(3)), bidi = bidi)
        return bootstrapClient(this, connection, config)
    }

    @Test
    fun aRequestThroughAnInterceptorThatPassesItOn() {
        val (plain, through) =
            recordedBlocking {
                coroutineScope {
                    val config = TransportConfig.Default.leaked()
                    val direct = connectionOver(config)
                    val intercepted = connectionOver(config.withInterceptor(Tail))
                    val request = Http3Request(Method.Get, Authority("h.test"), RequestTarget("/a"))
                    repeat(WARM_UP) {
                        direct.request(request).close()
                        intercepted.request(request).close()
                    }
                    val rounds =
                        AllocationWindows.phasesOn(Thread.currentThread().id, WINDOWS, 2) { round ->
                            round.measure(0) { direct.request(request).close() }
                            round.measure(1) { intercepted.request(request).close() }
                        }
                    coroutineContext.job.cancelChildren()
                    rounds.smallest(0) to rounds.smallest(1)
                }
            }
        println("ALLOC an HTTP/3 request: $plain B, through one pass-through interceptor $through B")
        assertEquals(INTERCEPTED, through - plain)
    }

    private companion object {
        const val WARM_UP = 5_000
        const val WINDOWS = 200
        const val REQUESTS = WARM_UP + WINDOWS

        // C1 removes no object, so its figure is one for every JDK. C2 removes some, and each JDK's more.
        val INTERCEPTED =
            when {
                onlyC1 -> 424L
                // JDK 17's C2 removes the StringBuilder that makes the call's name (24 B) and the answer's RequestAnswer.Sent (16 B).
                Runtime.version().feature() == 17 -> 384L
                // JDK 21's C2 keeps the 24 B StringBuilder that makes the call's name; JDK 25's folds it into the string.
                Runtime.version().feature() < 25 -> 272L
                else -> 248L
            }
    }
}
