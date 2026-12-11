package com.ditchoom.tcp

import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ConnectionFailure
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.DescriptorExhaustion
import com.ditchoom.transport.DescriptorLimit
import com.ditchoom.transport.DescriptorTable
import com.ditchoom.transport.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * An accept refused for want of a descriptor ends the server's flow with that named, instead of answering "no
 * connection ready" and asking again at once, a loop that spun for as long as the table stayed full.
 */
class LinuxAcceptDescriptorExhaustionTests {
    @Test
    fun anAcceptWithNoDescriptorLeftEndsTheFlowWithTheProcessLimit() =
        runTestNoTimeSkipping {
            val server = ServerSocket.allocate()
            val accepted = server.bindLoopback()
            val ended = CompletableDeferred<Throwable>()
            val firstAccepted = CompletableDeferred<Unit>()
            val collector =
                launch(Dispatchers.Default) {
                    try {
                        accepted.collect {
                            it.close()
                            firstAccepted.complete(Unit)
                        }
                    } catch (thrown: Throwable) {
                        ended.complete(thrown)
                    }
                }
            val client = ClientSocket.connect("127.0.0.1", server.port()).orReturn { error("no connection: $it") }
            try {
                // Warm: one accept sets up what the platform opens once per process.
                firstAccepted.await()
                client.close()
                val (limit, thrown) =
                    atDescriptorLimit(spare = 1) { limit ->
                        // The client takes the one spare descriptor; the accept that follows has none.
                        val second = ClientSocket.connect("127.0.0.1", server.port()).orReturn { error("no connection: $it") }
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
