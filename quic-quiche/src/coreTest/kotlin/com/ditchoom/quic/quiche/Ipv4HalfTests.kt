@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.quiche.core.sched.HostKernel
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Only Apple's systems ask the IPv4 table before a dual-stack wildcard bind; the others' own bind refuses a held half. */
class Ipv4HalfTests {
    /** An engine that counts its opens and answers each with [answer]. */
    private class Counting(
        private val answer: DatagramRefusal.OpenRefusal,
    ) : DatagramEngine {
        var opens = 0

        override fun open(spec: LinkSpec): Opened {
            opens++
            return Opened.Refused(answer)
        }

        override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))
    }

    private fun linksOf(engine: DatagramEngine) = NativeLinks(engine, { error("not probed") }, { error("not watched") })

    @Test
    fun linuxWindowsAndTheOtherKernelsOpenNoProbeSocketAndBindThePortAsAsked() {
        for (kernel in listOf(HostKernel.Linux, HostKernel.Windows, HostKernel.Other)) {
            val engine = Counting(DatagramRefusal.Address.InUse)
            val half = assertIs<Ipv4Half.NotProbed>(ipv4HalfOf(linksOf(engine), 4433, kernel), "$kernel")
            assertEquals(4433, half.port, "$kernel")
            assertEquals(0, engine.opens, "$kernel opened a socket for nothing")
        }
    }

    @Test
    fun darwinAsksTheIpv4TableOnceAndAHeldHalfIsHeld() {
        val engine = Counting(DatagramRefusal.Address.InUse)
        assertIs<Ipv4Half.Held>(ipv4HalfOf(linksOf(engine), 4433, HostKernel.Darwin))
        assertEquals(1, engine.opens)
    }

    @Test
    fun darwinsRefusalThatIsNotAHeldPortIsNoAnswerAndTheBindDecidesAlone() {
        val engine = Counting(DatagramRefusal.Descriptors.Process)
        val half = assertIs<Ipv4Half.NotProbed>(ipv4HalfOf(linksOf(engine), 4433, HostKernel.Darwin))
        assertEquals(4433, half.port)
        assertEquals(1, engine.opens)
    }
}
