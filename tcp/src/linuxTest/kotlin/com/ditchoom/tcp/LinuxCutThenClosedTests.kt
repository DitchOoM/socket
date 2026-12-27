@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.InternalIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import platform.posix.usleep
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A connection whose message was cut is closed before its loop came to the reset: the peer must not be told that the part was all. */
class LinuxCutThenClosedTests {
    @Test
    fun aCloseThatPassesTheResetOfACutMessageSendsNoEnd() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            // The peer waits on the ring: the loop that is held below is not its own.
            val server = LinuxEngine.Ring.listener()
            val flow = server.bindLoopback()
            val accepted = CoroutineScope(Dispatchers.Default).async { flow.first() }
            val client = LinuxEngine.Epoll.connected(Dial("127.0.0.1", server.port())) as EpollTcpConnection
            val peer = accepted.await()
            val held = CompletableDeferred<Unit>()
            val letGo = AtomicInt(0)
            try {
                client.linkSeat.runOnLoop(
                    Runnable {
                        held.complete(Unit)
                        while (letGo.value == 0) usleep(1_000u)
                    },
                )
                held.await()
                // What the seat does when a write's caller gives up with a part of its message out.
                client.linkSeat.abort()
                client.close()
                letGo.value = 1
                val told = assertFailsWith<TransportException> { peer.readBuffer(10.seconds) }
                assertIs<TransportFailure.Closed.ConnectionReset>(told.failure, "what the peer of a cut message is told")
            } finally {
                letGo.value = 1
                client.abort()
                peer.abort()
                server.close()
            }
        }
}
