@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A client that ends before a connection's pump had its first turn: the call on that connection is answered, and nothing is held. */
class PumpNeverRanTest {
    /** Runs what was dispatched when told to. */
    private class Stepped : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = tasks.addLast(block)

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private suspend fun TestScope.endsBeforeThePump(url: String) {
        val memory = CountedMemory()
        val pumps = Stepped()
        val rig = ClientRig(memory = memory, settings = { it.withDispatcher(pumps) })
        val call = async { rig.http.get(url, Bodies.Text) }
        runCurrent()
        val ending = async { rig.http.shutdown(Shutdown.Immediate) }
        runCurrent()
        repeat(TURNS) {
            pumps.runAll()
            runCurrent()
        }
        val answered = call.isCompleted
        val ended = ending.isCompleted
        if (!answered) call.cancel()
        if (!ended) ending.cancel()
        assertTrue(ended, "the client's end waits for a pump that never runs")
        assertTrue(answered, "nobody is left to answer the call")
        assertIs<HttpResult.NotSent>(call.await())
        assertEquals(0, memory.held)
    }

    @Test
    fun anHttp11Call() = runTest { endsBeforeThePump("$PLAIN/x") }

    @Test
    fun anHttp2Call() = runTest { endsBeforeThePump("$A/x") }

    private companion object {
        const val TURNS = 4
    }
}
