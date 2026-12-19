@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class AcceptedSocketScopeTests {
    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    /**
     * A server cancelled while its handler waits on I/O still closes the accepted socket: the client sees its
     * stream end, where a socket left open would leave the client's read waiting out its deadline.
     */
    @Test
    fun aHandlerCancelledMidReadStillClosesItsAcceptedSocket() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val handling = CompletableDeferred<Unit>()
            val serverJob =
                launch(Dispatchers.Default) {
                    accepted.serveEach { client ->
                        handling.complete(Unit)
                        client.readString()
                    }
                }
            try {
                connectTcp(Dial("127.0.0.1", server.port())) {
                    handling.await()
                    serverJob.cancelAndJoin()
                    assertFailsWithFailure<TransportFailure.Closed>("the server's close must reach the client as its stream's end") {
                        readBuffer(5.seconds)
                    }
                }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
        }

    /**
     * A handler whose read this side's own close ended is over, not failed. Run 49453471848: a test closed its server before the
     * handler had read, the handler threw, and on Node that uncaught exception failed the next two tests.
     */
    @Test
    fun aHandlerWhoseReadOurOwnCloseEndedLeavesNoUncaughtException() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val handling = CompletableDeferred<Unit>()
            val uncaught = CompletableDeferred<Throwable>()
            val serverJob =
                CoroutineScope(Dispatchers.Default + CoroutineExceptionHandler { _, t -> uncaught.complete(t) }).launch {
                    accepted.serveEach { client ->
                        handling.complete(Unit)
                        client.close()
                        client.readString()
                    }
                }
            try {
                connectTcp(Dial("127.0.0.1", server.port())) {
                    handling.await()
                }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
            kotlinx.coroutines.withTimeout(10.seconds) { serverJob.join() }
            assertNull(if (uncaught.isCompleted) uncaught.await() else null, "no uncaught exception from the handler")
        }
}
