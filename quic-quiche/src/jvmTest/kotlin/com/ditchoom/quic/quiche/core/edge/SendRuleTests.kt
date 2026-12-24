package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.HostKernel
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.callerLanesOf
import com.ditchoom.quic.quiche.core.sched.kernelOfOsName
import com.ditchoom.quic.quiche.core.sched.laneCount
import com.ditchoom.quic.quiche.core.sched.sendRuleOf
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.sched.size
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Which threads send: under [SendRule.ByLoop] no caller enters a connection or sends, however its work reaches the
 * connection, and every datagram leaves from a loop thread; under [SendRule.InPlace] a caller whose work sends does it itself.
 */
class SendRuleTests {
    @Test
    fun darwinHandsEverySendToTheLoopAndEveryOtherKernelSendsInPlace() {
        assertIs<SendRule.ByLoop>(sendRuleOf(HostKernel.Darwin))
        assertIs<SendRule.InPlace>(sendRuleOf(HostKernel.Linux))
        assertIs<SendRule.InPlace>(sendRuleOf(HostKernel.Windows))
        assertIs<SendRule.InPlace>(sendRuleOf(HostKernel.Other))
        assertEquals(HostKernel.Darwin, kernelOfOsName("Mac OS X"))
        assertEquals(HostKernel.Darwin, kernelOfOsName("Darwin"))
        assertEquals(HostKernel.Linux, kernelOfOsName("Linux"))
        assertEquals(HostKernel.Windows, kernelOfOsName("Windows 11"))
        assertEquals(HostKernel.Other, kernelOfOsName("FreeBSD"))
        assertEquals(sendRuleOf(kernelOfOsName(System.getProperty("os.name"))), sendRuleOfThisRuntime)
    }

    @Test
    fun aSocketUnderByLoopLendsNoLane() {
        val make = { i: Int -> CallerSend(i, SendBatch(nativeBytes(1_500), BatchLimits(1, 1_500), lane = i + 1)) }
        assertIs<CallerLanes.None>(callerLanesOf(SendRule.ByLoop.laneCount(8), make))
        assertEquals(8, callerLanesOf(SendRule.InPlace.laneCount(8), make).size)
    }

    @Test
    fun underByLoopNoCallerSendsEvenAWriterThatBlocksAndRetries() =
        recordedBlocking {
            skipOnMissingNativeLib(SendRuleTests::class) {
                val run = bulk(SendRule.ByLoop, STREAMS_SMALL, BYTES_SMALL)
                assertEquals(0L, run.clientEntered, "callers entered the client connection: $run")
                assertEquals(0L, run.clientInPlace, "callers sent in place on the client: $run")
                assertEquals(0L, run.serverInPlace, "callers sent in place on the server: $run")
                assertEquals(emptyMap(), run.offLoop(), "datagrams sent off a loop thread: $run")
            }
        }

    @Test
    fun underInPlaceACallersWorkLeavesFromItsOwnThread() =
        recordedBlocking {
            skipOnMissingNativeLib(SendRuleTests::class) {
                val sent = sentWithTheLoopHeld(SendRule.InPlace)
                assertEquals(OpPlace.InPlace, sent.place, "$sent")
                assertEquals(1L, sent.entered, "the caller entered the connection: $sent")
                assertTrue(sent.sendsInPlace > 0, "the caller sent: $sent")
                assertEquals(sent.sendsInPlace, sent.sendsByThread.values.sum(), "nothing else sent: $sent")
                assertTrue(sent.sendsByThread.keys.none { it.startsWith(LOOP_THREAD) }, "no loop sent: $sent")
            }
        }

    @Test
    fun underByLoopTheSameWorkWaitsForTheLoop() =
        recordedBlocking {
            skipOnMissingNativeLib(SendRuleTests::class) {
                val sent = sentWithTheLoopHeld(SendRule.ByLoop)
                assertEquals(OpPlace.HandedToLoop, sent.place, "$sent")
                assertEquals(0L, sent.entered, "$sent")
                assertEquals(emptyMap(), sent.sendsByThread, "nobody sent while the loop was held: $sent")
            }
        }

    /** A stream's writes are the loop's to hand over under either rule: how often a caller finds something to send is this host's timing. */
    @Test
    fun underInPlaceTheSameBulkStreamsAllFinish() =
        recordedBlocking {
            skipOnMissingNativeLib(SendRuleTests::class) {
                val run = bulk(SendRule.InPlace, STREAMS_SMALL, BYTES_SMALL)
                assertEquals(STREAMS_SMALL, run.finishedMillis.size, "a stream did not finish: $run")
            }
        }

    @Test
    fun underByLoopEightBulkStreamsAllFinishWithNoCallerSending() =
        recordedBlocking {
            skipOnMissingNativeLib(SendRuleTests::class) {
                val run = bulk(SendRule.ByLoop, STREAMS_BULK, BYTES_BULK)
                assertEquals(STREAMS_BULK, run.finishedMillis.size, "a stream did not finish: $run")
                assertEquals(0L, run.clientEntered, "callers entered the client connection: $run")
                assertEquals(0L, run.clientInPlace, "callers sent in place on the client: $run")
                assertEquals(0L, run.serverInPlace, "callers sent in place on the server: $run")
                assertEquals(emptyMap(), run.offLoop(), "datagrams sent off a loop thread: $run")
            }
        }

    private suspend fun sentWithTheLoopHeld(rule: SendRule): SentWithTheLoopHeld {
        val loops = LoopSet(1, clock = realClock, sends = rule, stack = testNetStack)
        try {
            var sent: SentWithTheLoopHeld? = null
            withCoreEchoServer(realClock, sends = rule) { server ->
                val io = arrayOfNulls<RecordingIo>(1)
                val client = connectCore(realClock, server.port, loops = loops) { RecordingIo(it).also { made -> io[0] = made } }
                sent = sendWithTheLoopHeld(client, checkNotNull(io[0]), Random(1).nextBytes(SENT_BYTES))
                client.connection.close(QuicError.NoError)
            }
            return checkNotNull(sent)
        } finally {
            loops.close()
        }
    }

    /** What one run of [bulk] saw. */
    private class Run(
        val clientEntered: Long,
        val clientInPlace: Long,
        val serverInPlace: Long,
        val sendsByThread: Map<String, Long>,
        val finishedMillis: List<Long>,
    ) {
        fun offLoop(): Map<String, Long> = sendsByThread.filterKeys { !it.startsWith(LOOP_THREAD) && !it.startsWith(SERVER_THREAD) }

        override fun toString() =
            "client entries=$clientEntered client in-place sends=$clientInPlace server in-place sends=$serverInPlace " +
                "sends by thread=$sendsByThread finished after=$finishedMillis ms"
    }

    /**
     * Echoes [bytes] on each of [streams] streams at once, client and core server both under [rule], with every writer
     * and reader on [Dispatchers.Default]. A write larger than the stream's window blocks and is retried.
     */
    private suspend fun bulk(
        rule: SendRule,
        streams: Int,
        bytes: Int,
    ): Run {
        val loops = LoopSet(1, clock = realClock, sends = rule, stack = testNetStack)
        val serverIo = arrayOfNulls<RecordingIo>(1)
        try {
            var run: Run? = null
            withCoreEchoServer(realClock, sends = rule, wrapIo = { RecordingIo(it).also { io -> serverIo[0] = io } }) { server ->
                val clientIo = arrayOfNulls<RecordingIo>(1)
                val client = connectCore(realClock, server.port, loops = loops) { RecordingIo(it).also { io -> clientIo[0] = io } }
                val started = System.nanoTime()
                val finished =
                    withContext(Dispatchers.Default) {
                        (0 until streams)
                            .map { n ->
                                async {
                                    val payload = Random(n).nextBytes(bytes)
                                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "stream $n")
                                    (System.nanoTime() - started) / 1_000_000
                                }
                            }.awaitAll()
                    }
                run =
                    Run(
                        clientEntered = client.conn.counts.enteredInPlace,
                        clientInPlace = client.loop.callerCounts.sendsInPlace,
                        serverInPlace = server.loop.callerCounts.sendsInPlace,
                        sendsByThread =
                            (clientIo[0]!!.sendsByThread().entries + serverIo[0]!!.sendsByThread().entries)
                                .groupBy({ it.key }, { it.value })
                                .mapValues { it.value.sum() },
                        finishedMillis = finished,
                    )
                client.connection.close(QuicError.NoError)
            }
            return run!!.also { println("[core send rule] $rule: $it") }
        } finally {
            loops.close()
        }
    }

    private companion object {
        const val SENT_BYTES = 1_000
        const val STREAMS_SMALL = 2
        const val BYTES_SMALL = 2 shl 20
        const val STREAMS_BULK = 8
        const val BYTES_BULK = 4 shl 20
    }
}
