@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.ConnectionFailure
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * An accept refused for want of a descriptor ends the server's flow with that named, instead of answering "no
 * connection ready" and asking again at once, a loop that spun for as long as the table stayed full.
 *
 * The order is forced, not hoped for. io_uring's accept reads `RLIMIT_NOFILE` when the kernel prepares the request
 * (`io_accept_prep` keeps it in the request), so an accept armed before the limit is lowered carries the old limit and
 * takes a descriptor the lowered limit would refuse: the flow never ends, and the test once timed out so on a loaded
 * box, when the collector re-armed before the test lowered the limit. The server re-arms only after its collector
 * returns, so the collector holds there until the limit is lowered, and the accept the test means to refuse is
 * armed under the lowered limit on every run.
 */
class LinuxAcceptDescriptorExhaustionTests {
    @Test
    fun anAcceptWithNoDescriptorLeftEndsTheFlowWithTheProcessLimit() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val bound = IoUringManager.activeSockets
            val ended = CompletableDeferred<Throwable>()
            val firstAccepted = CompletableDeferred<Unit>()
            // The server arms its next accept when the collector returns: not before the limit is lowered.
            val limitLowered = CompletableDeferred<Unit>()
            val collector =
                launch(Dispatchers.Default) {
                    try {
                        accepted.collect {
                            it.close()
                            firstAccepted.complete(Unit)
                            limitLowered.await()
                        }
                    } catch (thrown: Throwable) {
                        ended.complete(thrown)
                    }
                }
            val client = TcpConnection.connect(Dial("127.0.0.1", server.port())).orReturn { error("no connection: $it") }
            try {
                // Warm: one accept sets up what the platform opens once per process.
                firstAccepted.await()
                client.close()
                // The accepted socket's close is a goodbye on the ring: its descriptor is free once the client's FIN came, not before.
                assertSocketCountReturnsTo(bound)
                val (limit, thrown) =
                    atDescriptorLimit(spare = 1) { limit ->
                        limitLowered.complete(Unit)
                        // The client takes the one spare descriptor; the accept that follows has none.
                        val second = TcpConnection.connect(Dial("127.0.0.1", server.port())).orReturn { error("no connection: $it") }
                        try {
                            limit to ended.await()
                        } finally {
                            second.close()
                        }
                    }
                val reason = assertIs<ConnectionFailureReason.DescriptorsExhausted>((thrown as? ConnectionFailure)?.reason, "$thrown")
                assertEquals(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(limit)), reason.exhaustion)
            } finally {
                server.close()
                collector.cancel()
            }
        }
}
