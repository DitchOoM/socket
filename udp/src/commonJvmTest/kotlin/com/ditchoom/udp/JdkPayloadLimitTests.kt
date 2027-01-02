@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/** The JDK's interface enumeration is slow (a hundred milliseconds on a busy host with many interfaces): how often a JDK engine makes one. */
class JdkPayloadLimitTests {
    private val enumerations = AtomicInteger()
    private val limits =
        InterfaceLimits {
            enumerations.incrementAndGet()
            readJdkInterfaceMtus()
        }
    private val engine = JdkDatagramEngine(linkTestFactory, 256, limits)

    private fun loopbackLimit(): PayloadLimit {
        val mtu = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1")).mtu
        return if (mtu > 28) PayloadLimit.of(minOf(mtu - 28, 65_507)) else PayloadLimit.Unknown
    }

    @Test
    fun aHundredLinksThatAskAtOnceEnumerateOnce() {
        val links = List(100) { openOn(engine, specOf(loopback4())).link }
        assertEquals(0, enumerations.get(), "made by opening")
        val go = CountDownLatch(1)
        val seen = arrayOfNulls<PayloadLimit>(links.size)
        val askers =
            links.mapIndexed { i, link ->
                thread {
                    go.await()
                    seen[i] = link.maxPayload(PeerKey.Unknown)
                }
            }
        go.countDown()
        askers.forEach { it.join() }
        assertEquals(setOf<PayloadLimit?>(loopbackLimit()), seen.toSet())
        assertEquals(1, enumerations.get())
        engine.networkChanged()
        assertEquals(1, enumerations.get(), "nobody asked yet")
        val later = openOn(engine, specOf(loopback4())).link
        later.maxPayload(PeerKey.Unknown)
        assertEquals(2, enumerations.get())
        (links + later).forEach { it.close() }
    }

    /** Every system refuses the broadcast address to a socket that did not ask for broadcast, before anything leaves the host. */
    @Test
    fun aSendRefusedForAnotherReasonThanItsSizeEnumeratesNothing() {
        val rig = LinkRig(openOn(engine, specOf(loopback4())), slots = 1)
        try {
            rig.queue(PeerKey.v4(9, 0xFFFFFFFFL), bytesOf(1))
            val sent = rig.link.send(rig.outbox)
            check(
                sent is SendResult.Refused || rig.outbox.outcome(0) is RecordOutcome.Refused,
            ) { "the system let a socket broadcast that had not asked to" }
            assertEquals(0, enumerations.get())
        } finally {
            rig.close()
        }
    }
}
