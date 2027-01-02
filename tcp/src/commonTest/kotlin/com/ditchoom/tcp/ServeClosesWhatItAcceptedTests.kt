@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A connection `serve` accepted is the handler's to close from the moment the accept delivered it, so it closes on every path
 * where the handler never runs. The accept hands a socket over and the handler's coroutine starts a step later; a server
 * stopped in that step must still close it. Common code on a stepped scheduler, so it holds on every target, and the
 * Linux native lane (whose open sockets are counted per process) is where the omission showed: one socket counted open.
 */
class ServeClosesWhatItAcceptedTests {
    @Test
    fun aServerStoppedBetweenTheAcceptAndTheHandlersStartStillClosesTheSocket() =
        runTest {
            val socket = FakeTcpConnection()
            val handlerRan = CompletableDeferred<Unit>()
            lateinit var serving: kotlinx.coroutines.Job
            // The accept delivers the socket, then the server is stopped before the handler's coroutine has had a turn.
            val accepted: Flow<TcpConnection> =
                flow {
                    emit(socket.connection)
                    serving.cancel()
                    awaitCancellation()
                }
            val server = SocketServer(NoListener, accepted, workers = StandardTestDispatcher(testScheduler))
            serving = launch { server.serve { handlerRan.complete(Unit) } }
            advanceUntilIdle()
            assertTrue(serving.isCancelled, "the server was stopped")
            assertFalse(socket.isOpen, "an accepted socket is closed even when its handler never ran")
        }

    private object NoListener : PlatformTcpListener {
        override suspend fun bind(
            at: BindTo,
            backlog: Backlog,
        ): Flow<TcpEngine> = error("not bound here")

        override fun isListening(): Boolean = true

        override fun port(): Port = Port(1)

        override suspend fun close() = Unit
    }
}
