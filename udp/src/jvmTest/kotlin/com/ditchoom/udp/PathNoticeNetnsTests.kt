@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.udp.natives.InternalQnetApi::class,
    ExperimentalDatagramApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal.Unreachable
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a real router and a real peer say of a path, heard by a connected link: this host, a router whose far side takes 1280 bytes, and a
 * peer behind it, each a network namespace of its own under `unshare --user --map-root-user --net`, with no sudo and nothing changed
 * outside. The probe ([PathNoticeProbe]) runs in a child JVM in the first; it fails with what differed. As in [SmallMtuNetnsTests], a host
 * without such namespaces prints `SKIPPED-VACUOUS`, unless the lane sets `UDP_NETNS_EXPECTED=1`.
 */
internal class PathNoticeNetnsTests {
    private fun skipOrFail(why: String) {
        if (System.getenv("UDP_NETNS_EXPECTED") == "1") fail("UDP_NETNS_EXPECTED=1 but: $why")
        println("SKIPPED-VACUOUS: $why")
    }

    @Test
    fun aConnectedLinkOutlivesWhatARouterAndAPeerSayOfThePath() {
        val os = System.getProperty("os.name").lowercase()
        if (!os.contains("linux")) {
            skipOrFail("$os has no unprivileged network namespaces")
            return
        }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classPath = System.getProperty("java.class.path")
        val command =
            listOf("unshare", "--user", "--map-root-user", "--net", "sh", "-c", TOPOLOGY, java, classPath, PathNoticeProbe::class.java.name)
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

    private companion object {
        /**
         * Two more namespaces, each held by a process that waits for its input to end, which it does with this script: a router, whose far
         * side takes 1280 bytes and which is prohibited to forward to 10.3.0.0/24, and a peer behind it, with a second address that takes
         * no UDP where the host has iptables.
         */
        val TOPOLOGY =
            """
            set -e
            hold="${'$'}{TMPDIR:-/tmp}/path-notice-$$"
            mkfifo "${'$'}hold"
            exec 9<>"${'$'}hold" 8<"${'$'}hold"
            rm "${'$'}hold"
            unshare --net cat <&8 8<&- 9>&- & router=${'$'}!
            unshare --net cat <&8 8<&- 9>&- & peer=${'$'}!
            here=$(readlink /proc/$$/ns/net)
            for each in ${'$'}router ${'$'}peer; do
              until [ "$(readlink /proc/${'$'}each/ns/net)" != "${'$'}here" ]; do :; done
            done
            in_router() { nsenter -t ${'$'}router -n "${'$'}@"; }
            in_peer() { nsenter -t ${'$'}peer -n "${'$'}@"; }
            ip link add near0 type veth peer name near1
            ip link set near1 netns ${'$'}router
            in_router ip link add far0 type veth peer name far1
            in_router ip link set far1 netns ${'$'}peer
            ip link set lo up
            ip addr add 10.1.0.1/24 dev near0
            ip link set near0 up
            ip route add default via 10.1.0.2
            in_router ip addr add 10.1.0.2/24 dev near1
            in_router ip addr add 10.2.0.1/24 dev far0
            in_router ip link set near1 up
            in_router ip link set far0 mtu 1280 up
            in_router sh -c 'echo 1 > /proc/sys/net/ipv4/ip_forward'
            in_router ip route add prohibit 10.3.0.0/24
            in_peer ip addr add 10.2.0.2/24 dev far1
            in_peer ip addr add 10.2.0.3/24 dev far1
            in_peer ip link set far1 mtu 1280 up
            in_peer ip route add default via 10.2.0.1
            takes_no_udp=no
            if in_peer iptables -A INPUT -d 10.2.0.3 -p udp -j REJECT --reject-with icmp-proto-unreachable; then takes_no_udp=yes; fi
            "${'$'}0" --add-opens=java.base/java.nio=ALL-UNNAMED -cp "${'$'}1" "${'$'}2" ${'$'}takes_no_udp 8<&- 9>&-
            """.trimIndent()
    }
}

/** Runs inside the first namespace of [PathNoticeNetnsTests]. */
internal object PathNoticeProbe {
    private val peer = PeerKey.v4(9, 0x0A020002L)
    private val peerWithoutUdp = PeerKey.v4(9, 0x0A020003L)
    private val prohibited = PeerKey.v4(9, 0x0A030001L)

    @JvmStatic
    fun main(args: Array<String>) {
        val native =
            when (val load = QnetDatagramEngine.ofThisHost()) {
                is QnetEngineLoad.Ready -> load.engine
                is QnetEngineLoad.Absent -> fail("this lane has the native engine: ${load.why}")
            }
        for ((name, engine) in listOf("native" to native, "jdk" to JdkDatagramEngine(linkTestFactory))) {
            on(engine, peer) { link, awaitWord ->
                // It fits this host's interface and not the router's far side: the router says so, some time after the send.
                link.send(1400)
                awaitWord()
                link.turn()
                assertEquals<List<PeerRefusal>>(listOf(PeerRefusal.TooLarge.LimitUnknown), link.refused, "$name: too big on the way")
                assertStillOpen(name, link, awaitWord)
            }
            on(engine, prohibited) { link, awaitWord ->
                link.send()
                awaitWord()
                link.turn()
                assertEquals<List<PeerRefusal>>(listOf(Unreachable.Host), link.refused, "$name: a router that does not forward")
                assertTrue(link.carried, "$name: ${link.lost}")
            }
            if (args[0] == "yes") {
                on(engine, peerWithoutUdp) { link, awaitWord ->
                    link.send()
                    awaitWord()
                    link.turn()
                    assertEquals<List<PeerRefusal>>(listOf(Unreachable.Protocol), link.refused, "$name: a peer that takes no UDP")
                    assertTrue(link.carried, "$name: ${link.lost}")
                }
            } else {
                println("PATH-NOTICE no iptables here: no peer refused the protocol")
            }
            on(engine, peer) { link, awaitWord ->
                ip("addr", "del", "10.1.0.1/24", "dev", "near0")
                link.send()
                assertEquals(1, link.refused.size, "$name: the local address is gone: ${link.refused} ${link.lost}")
                assertTrue(link.carried, "$name: ${link.lost}")
                println("PATH-NOTICE $name: a send whose local address is gone says ${link.refused}")
                ip("addr", "add", "10.1.0.1/24", "dev", "near0")
                ip("route", "add", "default", "via", "10.1.0.2")
                link.refused.clear()
                assertStillOpen("$name, its address back", link, awaitWord)
            }
            println("PATH-NOTICE $name: done")
        }
    }

    /** A small datagram still reaches the peer's host, which answers that nobody has the port. */
    private fun assertStillOpen(
        name: String,
        link: LinkUnderHost,
        awaitWord: () -> Unit,
    ) {
        assertEquals(emptyList<DatagramRefusal.LinkRefusal>(), link.lost, name)
        link.refused.clear()
        link.send()
        awaitWord()
        link.turn()
        assertEquals<List<PeerRefusal>>(listOf(Unreachable.Port), link.refused, "$name: the next datagram reached the peer")
        assertTrue(link.carried, "$name: ${link.lost}")
    }

    private fun on(
        engine: DatagramEngine,
        to: PeerKey,
        body: (LinkUnderHost, awaitWord: () -> Unit) -> Unit,
    ) {
        val spec = specOf(PeerKey.v4(0, 0x0A010001L), Peering.OnePeer(to), fragmentation = Fragmentation.Forbidden)
        val opened = openOn(engine, spec)
        val waiter = waiterFor(opened.link)
        val link = LinkUnderHost(opened)
        try {
            body(link, waiter::awaitReadable)
        } finally {
            waiter.close()
            link.close()
        }
    }

    private fun ip(vararg arguments: String) {
        val process = ProcessBuilder("ip", *arguments).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "ip ${arguments.joinToString(" ")}: $said" }
    }
}
