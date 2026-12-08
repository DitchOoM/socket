package com.ditchoom.socket.quic.core.testing

import com.ditchoom.socket.testkit.skip.SkipGate
import com.ditchoom.socket.testkit.skip.SkipReason
import com.ditchoom.socket.testkit.skip.recordSkip
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

/** The device a Linux kernel routes UDP for 127.0.0.1 through, as `ip route get` reports it. */
internal sealed interface Ipv4LoopbackRoute {
    /** The loopback device: each datagram, and each segmented send whole, comes back in the order it was sent. */
    data object LoopbackDevice : Ipv4LoopbackRoute

    /**
     * A network device. WSL2's mirrored networking routes 127.0.0.1 to the Windows host through `loopback0`, a
     * multi-queue Hyper-V NIC: a segmented send crosses it as separate datagrams, and they can come back out of order.
     */
    data class Device(
        val name: String,
    ) : Ipv4LoopbackRoute

    /** Not Linux, or `ip` gave no answer: nothing is known to reorder, so the assertions run. */
    data class Unread(
        val why: String,
    ) : Ipv4LoopbackRoute
}

internal val ipv4LoopbackRoute: Ipv4LoopbackRoute by lazy { readIpv4LoopbackRoute() }

private fun readIpv4LoopbackRoute(): Ipv4LoopbackRoute {
    if (!System.getProperty("os.name").startsWith("Linux")) return Ipv4LoopbackRoute.Unread("not Linux")
    val answer =
        runCatching {
            val process = ProcessBuilder("ip", "-o", "route", "get", "127.0.0.1", "ipproto", "udp").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
            text
        }.getOrElse { return Ipv4LoopbackRoute.Unread("ip route get failed: $it") }
    val words = answer.split(Regex("\\s+"))
    val at = words.indexOf("dev")
    if (at < 0 || at + 1 >= words.size) return Ipv4LoopbackRoute.Unread("no device in '${answer.trim()}'")
    return when (val device = words[at + 1]) {
        "lo" -> Ipv4LoopbackRoute.LoopbackDevice
        else -> Ipv4LoopbackRoute.Device(device)
    }
}

/**
 * Skips the calling test, with the skip marker the CI inventory counts, where 127.0.0.1 does not route through the
 * loopback device: an assertion on the order datagrams arrive in holds only there.
 */
internal fun assumeIpv4LoopbackKeepsOrder(site: KClass<*>) {
    when (val route = ipv4LoopbackRoute) {
        is Ipv4LoopbackRoute.LoopbackDevice -> Unit
        is Ipv4LoopbackRoute.Unread -> println("[ipv4-loopback] route unread (${route.why}): order assertions run")
        is Ipv4LoopbackRoute.Device -> {
            recordSkip(
                site,
                SkipReason.HostBehaviourDiffers(
                    "127.0.0.1 routes through ${route.name}, not lo (WSL2 mirrored networking sends it to the Windows " +
                        "host and back), and that NIC's queues can return datagrams out of send order",
                ),
                SkipGate.HostCannotProvideIt("an IPv4 loopback route through lo"),
            )
            assumeTrue("127.0.0.1 routes through ${route.name}, which may reorder datagrams", false)
        }
    }
}
