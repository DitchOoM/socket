@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalDatagramApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFragmentation
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * The too-large refusal against a real, small MTU: inside `unshare --user --map-root-user --net` a process owns a network
 * namespace of its own and may set its loopback's MTU, with no sudo and nothing changed outside. The probe ([SmallMtuProbe]) runs in
 * a child JVM in that namespace; it fails with what differed. Hosts without unprivileged namespaces (a restricted container, macOS)
 * print `SKIPPED-VACUOUS`, unless the lane sets `UDP_NETNS_EXPECTED=1`, which turns that into a failure.
 */
internal class SmallMtuNetnsTests {
    /** A lane that expects namespaces sets UDP_NETNS_EXPECTED=1: there a refusal fails the test; elsewhere it is a reported skip. */
    private fun skipOrFail(why: String) {
        if (System.getenv("UDP_NETNS_EXPECTED") == "1") fail("UDP_NETNS_EXPECTED=1 but: $why")
        println("SKIPPED-VACUOUS: $why")
    }

    @Test
    fun aDontFragmentLinkIsRefusedWithTheRealLimitAndItsMaxPayloadStepsDown() {
        val os = System.getProperty("os.name").lowercase()
        if (!os.contains("linux")) {
            skipOrFail("$os has no unprivileged network namespaces")
            return
        }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command =
            listOf(
                "unshare",
                "--user",
                "--map-root-user",
                "--net",
                "sh",
                "-c",
                "ip link set lo up && exec \"$0\" -cp \"$1\" ${SmallMtuProbe::class.java.name}",
                java,
                System.getProperty("java.class.path"),
            )
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroy()
            fail("the probe did not end in 120 s:\n$output")
        }
        if (process.exitValue() != 0 && output.contains("unshare:")) {
            skipOrFail("this host refuses unprivileged network namespaces: ${output.take(300)}")
            return
        }
        assertEquals(0, process.exitValue(), "the probe failed:\n$output")
        println(output)
    }
}

/** Runs inside the namespace of [SmallMtuNetnsTests]; its loopback starts at 65536 and is set to [SMALL_MTU] after the links open. */
internal object SmallMtuProbe {
    private const val SMALL_MTU = 1280
    private const val HEADERS = 28

    @JvmStatic
    fun main(args: Array<String>) {
        val engine = JdkDatagramEngine()
        val receiver = LinkRig(openOn(engine, specOf(loopback4())), slots = 4, slotBytes = 2000)
        val dontFragment =
            LinkRig(openOn(engine, specOf(loopback4(), fragmentation = Fragmentation.Forbidden)), slots = 4, slotBytes = 2000)
        val allowed = LinkRig(openOn(engine, specOf(loopback4(), fragmentation = Fragmentation.Allowed)), slots = 4, slotBytes = 2000)
        val before = limitOf(dontFragment, receiver)
        check(before > SMALL_MTU) { "the namespace's loopback should start large, got $before" }

        val set = ProcessBuilder("ip", "link", "set", "lo", "mtu", "$SMALL_MTU").redirectErrorStream(true).start()
        val said = set.inputStream.bufferedReader().readText()
        check(set.waitFor() == 0) { "ip link set lo mtu failed: $said" }
        val real = SMALL_MTU - HEADERS

        dontFragment.queue(receiver.local, ByteArray(1400))
        dontFragment.queue(receiver.local, ByteArray(100) { 7 })
        val outcomes = dontFragment.flush()
        if (dontFragment.link.info[LinkFacts.Fragmentation] == LinkFragmentation.Unsaid) {
            // A runtime without the option (before JDK 19) leaves it to the system, which cuts, and the link says that it does not know.
            assertSame(RecordOutcome.Sent, outcomes[0])
            println("SMALL-MTU unsaid: the datagram was cut")
            return
        }
        val refused = assertIs<RecordOutcome.Refused>(outcomes[0], "the over-large datagram on a don't-fragment link")
        val over = assertIs<DatagramRefusal.PeerRefusal.TooLarge.Over>(refused.reason, "it names the limit")
        assertEquals(real.toLong(), over.limit.inWholeBytes, "the limit named is the real one, not the one read at open ($before)")
        assertSame(RecordOutcome.Sent, outcomes[1], "the small one after it still goes")
        assertEquals(100, receiver.receive(1)[0].second.size)
        assertEquals(real, limitOf(dontFragment, receiver), "maxPayload stepped down to the real limit")

        allowed.queue(receiver.local, ByteArray(1400))
        assertSame(RecordOutcome.Sent, allowed.flush()[0], "with fragmentation allowed the same datagram goes")
        assertEquals(1400, receiver.receive(1)[0].second.size)
        println("SMALL-MTU before=$before refusedLimit=${over.limit.inWholeBytes} after=${limitOf(dontFragment, receiver)}")
        for (rig in listOf(receiver, dontFragment, allowed)) rig.close()
    }

    private fun limitOf(
        rig: LinkRig,
        peer: LinkRig,
    ): Int = rig.link.maxPayload(peer.local).fold(known = { it.inWholeBytes.toInt() }, unknown = { -1 })
}
