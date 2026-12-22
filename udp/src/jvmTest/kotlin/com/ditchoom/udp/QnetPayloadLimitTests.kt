@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    InternalQnetApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** The payload limit is asked of the system once, by whoever wants it: an open that nobody asks pays nothing for it. */
class QnetPayloadLimitTests {
    private class CountingCalls(
        real: QnetCalls,
    ) : QnetCalls by real {
        private val system = real
        var asked = 0

        override fun interfaceMtu(address: Long): Int {
            asked++
            return system.interfaceMtu(address)
        }
    }

    @Test
    fun anOpenAsksNothingAndTheFirstWhoWantsTheLimitAsksOnce() {
        val calls = CountingCalls(qnetCallsOfThisRuntime())
        val rig = LinkRig(openOn(QnetDatagramEngine(calls, BufferFactory.deterministic()), specOf(loopback4())), slots = 1)
        val link = rig.link
        try {
            assertEquals(0, calls.asked, "asked while opening")
            val limit = link.maxPayload(PeerKey.Unknown)
            assertEquals(limit, link.maxPayload(PeerKey.Unknown))
            assertEquals(1, calls.asked, "asked for two readers of one path")
            assertEquals(limitTheJdkNames(), limit)
            assertSame(Reopened.SameEndpoint, rig.reopen())
            assertEquals(1, calls.asked, "asked while opening again")
            link.maxPayload(PeerKey.Unknown)
            assertEquals(2, calls.asked, "asked on the new socket's path")
        } finally {
            rig.close()
        }
    }

    private fun limitTheJdkNames(): PayloadLimit {
        val mtu = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1")).mtu
        return PayloadLimit.of(minOf(mtu - 28, 65_507))
    }
}
