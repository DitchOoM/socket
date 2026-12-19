package com.ditchoom.tcp

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [ClientsHold]: a handler goes on only after the client it serves holds its connection, one signal per connection. */
class ClientsHoldTests {
    @Test
    fun aHandlerDoesNotGoOnBeforeItsClientHoldsItsConnection() =
        runTest {
            val clients = ClientsHold()
            val handler = launch { clients.awaitAClient() }
            advanceUntilIdle()
            assertFalse(handler.isCompleted, "the handler went on with no client holding a connection")
            clients.holds()
            advanceUntilIdle()
            assertTrue(handler.isCompleted, "the handler did not go on once a client held its connection")
        }

    @Test
    fun aSignalReleasesOneHandlerNotTheNext() =
        runTest {
            val clients = ClientsHold()
            val first = launch { clients.awaitAClient() }
            val second = launch { clients.awaitAClient() }
            advanceUntilIdle()
            clients.holds()
            advanceUntilIdle()
            assertTrue(first.isCompleted)
            assertFalse(second.isCompleted, "one client's signal released the handler of a connection no client holds yet")
            clients.holds()
            advanceUntilIdle()
            assertTrue(second.isCompleted)
        }

    @Test
    fun aClientThatHeldBeforeItsHandlerAsksStillReleasesIt() =
        runTest {
            val clients = ClientsHold()
            clients.holds()
            val handler = launch { clients.awaitAClient() }
            advanceUntilIdle()
            assertTrue(handler.isCompleted)
        }
}
