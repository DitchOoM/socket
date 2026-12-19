@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.DatagramEchoes
import com.ditchoom.quic.quiche.core.testing.PerfGates
import com.ditchoom.quic.quiche.core.testing.cleanWindow
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.ConnectedDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.Job
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the core client allocates per 64-byte datagram echo against a core server, split into the loop thread and the
 * caller's thread with the JVM's per-thread allocation counter after warm-up; the server's threads are not counted.
 * Receiving a datagram into a caller-parked receive, queueing none, and sending one allocate nothing on the loop: what
 * is left there is the connection's timer re-arms, 0 to 7 bytes per echo. The caller's thread pays for what its API
 * forces: the operation objects, the continuations and the buffer the receive hands back.
 */
class CoreDatagramAllocationTests {
    @Test
    fun aDatagramEchoAllocatesNothingOnTheLoop() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(CoreDatagramAllocationTests::class) {
                    val on = coreTestOptions.copy(datagrams = DatagramSupport.Enabled())
                    withCoreServer(options = on, onConnection = { echoDatagrams(it.datagramChannel()) }) { server ->
                        val client = connectCore(server.port, factory = BufferPool.io, options = on)
                        val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
                        val done = CompletableFuture<kotlin.Result<Pair<Double, Double>>>()
                        suspend { measure(client, client.connection.datagramChannel()) }
                            .startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
                        val (loop, caller) = done.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getOrThrow()
                        println("[core datagram allocation] loop %.1f B/echo, caller %.1f B/echo".format(loop, caller))
                        client.connection.close(QuicError.NoError)
                        dispatcher.close()
                        val loopGate =
                            when (testNetStack) {
                                is NetStack.Native -> LOOP_GATE
                                is NetStack.Jdk -> JDK_LOOP_GATE
                            }
                        val owner = CoreDatagramAllocationTests::class.java
                        PerfGates.record(owner, "datagram-echo", "loop-bytes", loop, loopGate.toDouble(), "B-per-echo")
                        PerfGates.record(owner, "datagram-echo", "caller-bytes", caller, CALLER_GATE.toDouble(), "B-per-echo")
                        assertTrue(loop <= loopGate, "loop thread: %.1f B/datagram echo (gate %d)".format(loop, loopGate))
                        assertTrue(caller <= CALLER_GATE, "caller thread: %.1f B/datagram echo (gate %d)".format(caller, CALLER_GATE))
                    }
                }
            }
        }

    /** Runs on the caller's thread: warms up, then counts the bytes the client's loop and this thread allocate per echo. */
    private suspend fun measure(
        client: CoreClient,
        channel: ConnectedDatagramChannel,
    ): Pair<Double, Double> {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        DatagramEchoes(channel, PAYLOAD).use { echoes ->
            repeat(WARM_UP) { echoes.echo() }
            val loopId = threadId(client.loop.name)
            val callerId = Thread.currentThread().id
            val measured =
                cleanWindow(listOf(echoes)) {
                    val loopBefore = threads.getThreadAllocatedBytes(loopId)
                    val callerBefore = threads.getThreadAllocatedBytes(callerId)
                    repeat(MEASURED) { echoes.echo() }
                    val caller = (threads.getThreadAllocatedBytes(callerId) - callerBefore).toDouble() / MEASURED
                    val loop = (threads.getThreadAllocatedBytes(loopId) - loopBefore).toDouble() / MEASURED
                    loop to caller
                }
            println("[core datagram allocation] $echoes; ${measured.discarded} measured windows discarded")
            return measured.value
        }
    }

    private suspend fun echoDatagrams(channel: ConnectedDatagramChannel) {
        while (true) {
            when (val result = channel.receiveCopied()) {
                is CopiedReceive.Received -> {
                    val payload = result.datagram.payload
                    channel.send(payload)
                    payload.freeIfNeeded()
                }
                is CopiedReceive.Closed -> return
            }
        }
    }

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    private companion object {
        const val CALLER_THREAD = "core-datagram-alloc-caller"
        const val LOOP_GATE = 8
        const val JDK_LOOP_GATE = 130
        const val CALLER_GATE = 1_500
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
        const val TIMEOUT_SECONDS = 120L
    }
}
