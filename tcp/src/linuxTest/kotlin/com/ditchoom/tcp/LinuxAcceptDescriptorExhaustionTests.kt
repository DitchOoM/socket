@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotAccepted
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An accept refused for want of a descriptor is a shortage that passes: the observer is told it with the process's limit, the
 * listener waits (a growing pause on its configuration's clock) and goes on, and the connection that waited is accepted once a
 * descriptor is free. Before, the flow ended with the failure, which turned a passing shortage into a dead server.
 *
 * The order is forced, not hoped for. io_uring's accept reads `RLIMIT_NOFILE` when the kernel prepares the request
 * (`io_accept_prep` keeps it in the request), so an accept armed before the limit is lowered carries the old limit and
 * takes a descriptor the lowered limit would refuse. The server re-arms only after its collector
 * returns, so the collector holds there until the limit is lowered, and the accept the test means to refuse is
 * armed under the lowered limit on every run.
 */
class LinuxAcceptDescriptorExhaustionTests {
    @Test
    fun anAcceptWithNoDescriptorLeftIsToldAndTheListenerGoesOnAcceptingOnceOneIsFree() =
        runTestNoTimeSkipping {
            val events = Channel<Observed>(Channel.UNLIMITED)
            val config = TcpConfig.client(TransportConfig.Default.observe(Tcp.Info, Observer { events.trySend(it) }))
            val server = PlatformTcpListener.allocate(config)
            val accepted = server.bindLoopback()
            val bound = OpenSockets.now
            val ended = CompletableDeferred<Throwable>()
            val firstAccepted = CompletableDeferred<Unit>()
            val taken = Channel<Unit>(Channel.UNLIMITED)
            // The server arms its next accept when the collector returns: not before the limit is lowered.
            val limitLowered = CompletableDeferred<Unit>()
            val collector =
                launch(Dispatchers.Default) {
                    try {
                        accepted.collect {
                            it.close()
                            if (firstAccepted.isCompleted) taken.trySend(Unit) else firstAccepted.complete(Unit)
                            limitLowered.await()
                        }
                    } catch (thrown: Throwable) {
                        ended.complete(thrown)
                    }
                }
            val client =
                TcpConnection
                    .connect(
                        Dial("127.0.0.1", server.port()),
                        ClientTls.Plaintext,
                    ).orReturn { error("no connection: $it") }
            try {
                // Warm: one accept sets up what the platform opens once per process.
                firstAccepted.await()
                client.closeInBackground()
                // The accepted socket's close is a goodbye on the ring: its descriptor is free once the client's FIN came, not before.
                assertSocketCountReturnsTo(bound)
                val (limit, told) =
                    atDescriptorLimit(spare = 1) { limit ->
                        // The client takes the one spare descriptor while no accept is armed: an armed one reserves a number each time it
                        // looks for a connection, and could hold the spare for that moment. The accept that follows has none.
                        val second =
                            TcpConnection
                                .connect(
                                    Dial("127.0.0.1", server.port()),
                                    ClientTls.Plaintext,
                                ).orReturn { error("no connection: $it") }
                        limitLowered.complete(Unit)
                        try {
                            limit to withTimeout(30.seconds) { events.receiveAcceptFailed() }
                        } finally {
                            second.closeInBackground()
                        }
                    }
                val reason = assertIs<TransportFailure.Resource.DescriptorsExhausted>(assertIs<NotAccepted>(told.failure).why, "$told")
                assertEquals(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(limit)), reason.exhaustion)
                assertTrue(!ended.isCompleted, "the flow went on: ${ended.takeIf { it.isCompleted }}")
                // A descriptor is free again: the connection that waited in the queue is accepted.
                withTimeout(30.seconds) { taken.receive() }
            } finally {
                server.close()
                collector.cancel()
            }
        }

    private suspend fun Channel<Observed>.receiveAcceptFailed(): AcceptFailed {
        while (true) {
            val fact = receive()
            if (fact is AcceptFailed) return fact
        }
    }
}
