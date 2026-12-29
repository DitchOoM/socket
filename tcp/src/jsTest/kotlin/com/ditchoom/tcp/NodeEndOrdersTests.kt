@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.testkit.calls
import com.ditchoom.io.testkit.turns
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.orders.Ends
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.isNodeJs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What Node tells of one connection, in every order it can: the peer's end, a reset that a read met, the socket's close, and the write that was
 * out, which is told that it went, or that it was cancelled once the socket is closed. The socket is a list of listeners, with no network.
 */
class NodeEndOrdersTests {
    /** A socket that hears nothing and sends nothing by itself. */
    private class Scripted {
        private val listeners = HashMap<String, ArrayList<dynamic>>()
        val told = ArrayList<dynamic>()
        val raw: dynamic = js("({ destroyed: false })")

        init {
            raw.on = { name: String, hear: dynamic ->
                listeners.getOrPut(name) { ArrayList() }.add(hear)
                raw
            }
            raw.once = raw.on
            raw.removeAllListeners = { _: dynamic ->
                listeners.clear()
                raw
            }
            raw.removeListener = { _: dynamic, _: dynamic -> raw }
            raw.off = raw.removeListener
            for (name in listOf(
                "pause",
                "resume",
                "unref",
                "ref",
                "end",
                "destroy",
                "resetAndDestroy",
                "setNoDelay",
                "setKeepAlive",
                "cork",
                "uncork",
            )) {
                raw[name] = { raw }
            }
            raw.write = { _: dynamic, callback: dynamic ->
                told.add(callback)
                false
            }
        }

        fun tells(
            name: String,
            what: dynamic = undefined,
        ) = listeners[name]?.toList().orEmpty().forEach { it(what) }

        fun error(
            code: String,
            call: String,
        ): dynamic {
            val error: dynamic = js("new Error()")
            error.message = "$call $code"
            error.code = code
            error.syscall = call
            return error
        }
    }

    private val world: World.() -> Unit = {
        val on = turns()
        val socket = Scripted()
        val ours = NodeTcpConnection(TcpConfig.client(TransportConfig.Default), NetworkBinding.DefaultRoute)
        ours.netSocket = socket.raw.unsafeCast<Socket>()
        ours.isClosed = false
        ours.hearDialled(ours.netSocket!!)
        var reset = false
        var closed = false
        var answered = false
        val write = calls("a write", on) { ours.write(bytesOf("waits")).also { result -> result.fold({ }, { why = it }) } }
        may("the peer finishes", whenever = { !reset && !closed }, ends = Ends.OnThePeersSide) { socket.tells("end") }
        may("a read meets the peer's reset", whenever = { !closed }, ends = Ends.OnThePeersSide) {
            reset = true
            socket.tells("error", socket.error("ECONNRESET", "read"))
        }
        comes("the socket is closed", whenever = { reset }) {
            closed = true
            socket.tells("close", true)
        }
        comes("the write is told that it was cancelled", whenever = { reset && socket.told.isNotEmpty() && !answered }) {
            answered = true
            socket.told.first()(socket.error("ECANCELED", "write"))
        }
        comes("the write is told that it went", whenever = { !reset && socket.told.isNotEmpty() && !answered }) {
            answered = true
            socket.told.first()()
        }
        always("a write that ended with the reset says that the peer reset it") {
            !write.isAnswered ||
                !reset ||
                why == Unit ||
                why is End.PeerReset
        }
    }

    private var why: Any = Unit

    @Test
    fun aWriteUnderAnEndSaysWhatEndedTheConnectionInEveryOrder() {
        if (!isNodeJs) return
        val run =
            everyOrder(world = {
                why = Unit
                world()
            })
        println(run)
        assertTrue(run.isComplete, "$run")
    }
}
