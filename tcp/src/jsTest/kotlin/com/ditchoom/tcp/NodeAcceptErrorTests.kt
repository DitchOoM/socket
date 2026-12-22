@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** An accept error that Node reports on a bound server is told to the observer, and the listener goes on listening. */
class NodeAcceptErrorTests {
    @Test
    fun anAcceptErrorNodeReportsIsToldAndTheListenerGoesOn() =
        runTest {
            if (!isNodeJs) return@runTest
            val told = Channel<Any>(Channel.UNLIMITED)
            val config = TcpConfig.server(TransportConfig.Default.leaked().observe(AllLayers.Warning, Observer { told.trySend(it) }))
            val listener = NodeTcpListener(config)
            listener.bindLoopback()
            try {
                val error: dynamic = js("new Error('accept ENOMEM')")
                error.code = "ENOMEM"
                listener.server!!.asDynamic().emit("error", error)
                // The server's `error` listener ran inside `emit`: the fact is already told.
                val fact = told.receive()
                assertIs<AcceptFailed>(fact)
                assertEquals(0, fact.remotePort)
                assertTrue(listener.isListening(), "the listener stopped for an accept error")
            } finally {
                listener.close()
            }
        }
}
