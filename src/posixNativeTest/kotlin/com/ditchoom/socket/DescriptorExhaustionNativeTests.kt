package com.ditchoom.socket

import com.ditchoom.socket.testkit.atDescriptorLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import platform.posix.close
import platform.posix.dup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * A TCP connect refused for want of a descriptor names that, with the limit, instead of an opaque I/O error. The limit
 * is lowered in this process ([atDescriptorLimit]), so `EMFILE` is forced whatever the runner's `ulimit -n` is.
 *
 * In a test binary that runs every suite in one process, an earlier test's connection can still be torn down
 * (Network.framework closes its descriptor on its own queue), freeing a number under the limit that the connect then
 * takes. So every free number is filled right before each connect, and a connect that found one freed meanwhile is held
 * open, never closed into a new hole: the earlier tests' pending closes are finite, and the table ends full.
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
                        val fillers = mutableListOf<Int>()
                        val held = mutableListOf<ClientSocket>()
                        try {
                            repeat(MAX_LATE_HOLES) {
                                fillFreeDescriptors(fillers)
                                try {
                                    held += ClientSocket.connect(server.port(), "127.0.0.1")
                                } catch (refused: SocketException) {
                                    // Evidence for the log: how many descriptors earlier tests freed under the limit.
                                    if (held.isNotEmpty()) {
                                        println(
                                            "DescriptorExhaustionNativeTests: ${held.size} connects took a descriptor freed late",
                                        )
                                    }
                                    return@atDescriptorLimit limit to refused
                                }
                            }
                            fail("$MAX_LATE_HOLES connects at the limit each found a descriptor freed after the table was filled")
                        } finally {
                            fillers.forEach { close(it) }
                            held.forEach { it.close() }
                        }
                    }
                val reason = assertIs<ConnectionFailureReason.DescriptorsExhausted>((refused as? ConnectionFailure)?.reason, "$refused")
                assertEquals(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(limit)), reason.exhaustion)
            } finally {
                server.close()
                collector.cancelAndJoin()
            }
        }

    /** Takes every free descriptor number under the limit, so the next one any code opens fails with `EMFILE`. */
    private fun fillFreeDescriptors(into: MutableList<Int>) {
        while (true) {
            val fd = dup(0)
            if (fd < 0) return
            into += fd
        }
    }

    private companion object {
        const val MAX_LATE_HOLES = 64
    }
}
