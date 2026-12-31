@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A bounded read measures its deadline on the clock its socket was given, so under `runTest` the deadline passes exactly when the
 * test's virtual time does. A read that wants four bytes gets two at 6 s, waits again, and the rest of its budget is what the virtual
 * clock left: measured on real time it would be the whole budget again, and the rest at 12 s of a 10 s read would arrive.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReadDeadlineFollowsVirtualTimeTests {
    private suspend fun TestScope.readFourBytesWhenTheRestComesAt(second: Duration): Outcome<String, Failure> {
        val net = FakeNetwork(this)
        val config = TransportConfig.Default
        val bound = CompletableDeferred<Unit>()
        net.host("slow.test") {
            launch {
                net.bindTcp(BindTo.anyAddress(Port(9100)), ServerTls.Plaintext, config = config) {
                    bound.complete(Unit)
                    serve {
                        delay(6.seconds)
                        write(part("po"))
                        delay(second - 6.seconds)
                        write(part("ng"))
                    }
                }
            }
        }
        bound.await()
        return net
            .connectTcp(Dial("slow.test", 9100), ClientTls.Plaintext, config = config) {
                read(Deadline.Within(10.seconds), atLeast = 4) { readString(4) }
            }.fold({ it }, { error("not connected: $it") })
    }

    private fun part(text: String) =
        BufferFactory.Default.allocate(8.bytes).also {
            it.writeText(text)
            it.resetForRead()
        }

    @Test
    fun aReadWhoseRestComesInsideItsBudgetInVirtualTimeSucceeds() =
        runTest {
            val read = readFourBytesWhenTheRestComesAt(9.seconds)
            assertEquals("pong", read.fold({ it }, { error("failed: $it") }))
            assertEquals(9_000, testScheduler.currentTime)
        }

    @Test
    fun aReadWhoseRestComesAfterItsBudgetInVirtualTimePassesItsDeadlineAtTheBudget() =
        runTest {
            val read = readFourBytesWhenTheRestComesAt(12.seconds)
            assertIs<DeadlinePassed>(read.fold({ error("read $it at 12 s of a 10 s budget") }, { it }))
            assertEquals(
                10_000,
                testScheduler.currentTime,
                "the deadline passes at the budget, not at the budget again after the first bytes",
            )
        }
}
