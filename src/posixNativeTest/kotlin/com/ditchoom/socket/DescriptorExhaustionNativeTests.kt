package com.ditchoom.socket

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import com.ditchoom.socket.testkit.atDescriptorLimit
import kotlin.test.assertIs

/**
 * A TCP connect refused for want of a descriptor names that, with the limit, instead of an opaque I/O error. The limit
 * is lowered in this process ([atDescriptorLimit]), so `EMFILE` is forced whatever the runner's `ulimit -n` is.
 */
class DescriptorExhaustionNativeTests {
    @Test
    fun aConnectWithNoDescriptorLeftNamesTheProcessLimit() =
        runTestNoTimeSkipping {
            val server = ServerSocket.allocate()
            val accepted = server.bind()
            val collector = launch(Dispatchers.Default) { accepted.collect { it.close() } }
            try {
                // Warm: a first connect sets up what the platform opens once per process.
                ClientSocket.connect(server.port(), "127.0.0.1").close()
                val (limit, refused) =
                    atDescriptorLimit(spare = 0) { limit ->
                        limit to assertFailsWith<SocketException> { ClientSocket.connect(server.port(), "127.0.0.1").close() }
                    }
                val reason = assertIs<ConnectionFailureReason.DescriptorsExhausted>((refused as? ConnectionFailure)?.reason, "$refused")
                assertEquals(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(limit)), reason.exhaustion)
            } finally {
                server.close()
                collector.cancelAndJoin()
            }
        }
}
