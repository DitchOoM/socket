@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.receive
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * A socket of no family draws its port from the IPv6 table, and on Darwin an IPv4 wildcard holder of that port keeps every IPv4
 * datagram while the dual-stack bind succeeds: the socket is open and deaf over IPv4. The draw is handed the held port first, so the
 * collision happens on every run and not once in some thousands of binds; the socket must take another port, and hear over IPv4.
 */
internal class DarwinDualStackPortTests {
    private val factory = BufferFactory.deterministic()

    @Test
    fun aDualStackSocketNeverTakesAPortWhoseIpv4HalfAnotherSocketHolds() {
        val rigs = ArrayList<LinkRig>()
        try {
            val holder = LinkRig(openOn(DarwinDatagramEngine(factory), specOf(PeerKey.v4(0, 0L)))).also { rigs += it }
            val held = holder.local.port
            // The first draw asks the IPv4 table for the held port; the real probe refuses it, and the draw asks again for any.
            var first = true
            val engine =
                DarwinDatagramEngine(factory) { requested ->
                    val ask = if (first) held else requested
                    first = false
                    UdpSocket.wildcardPortOwnedForIpv4(ask)
                }
            val any = LinkRig(openOn(engine, specOf(PeerKey.Unknown))).also { rigs += it }
            assertNotEquals(held, any.local.port, "the dual-stack socket took port $held, whose IPv4 half is held by another socket")
            val sender = LinkRig(openOn(engine, specOf(loopback4()))).also { rigs += it }
            sender.queue(PeerKey.v4(any.local.port, 0x7F000001L), bytesOf(4))
            sender.flush()
            assertEquals(listOf<Byte>(4), any.receive(1)[0].second)
        } finally {
            rigs.forEach { it.close() }
        }
    }
}
