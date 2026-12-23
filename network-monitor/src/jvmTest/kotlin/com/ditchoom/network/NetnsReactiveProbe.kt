package com.ditchoom.network

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.NetworkInterface
import kotlin.system.exitProcess

/**
 * Reactive JVM counterpart to the native [NetnsReactiveChangeTest]: proves the **live** jvm21 FFM
 * [NetlinkNetworkMonitor]'s `AF_NETLINK` event loop re-emits the new primary link when the namespace's
 * routing state changes — not just the construction-time seed (which [NetnsJvmProbe] already covers).
 *
 * Constructs the monitor, awaits the initial primary (`eth-a`), then makes the change of the [Leg] its argument names from
 * inside the namespace, which leaves `eth-b` as the sole default. The `networkId` flow must flip to `eth-b`.
 *
 * A plain `main()` (not a JUnit test) so the harness can exec it under a JDK 21+ `java` inside
 * `unshare -rnm`, exit code = pass/fail. Self-skips unless `NETMON_REACT_PRIMARY` is set.
 */
private fun rEnv(name: String): String? = System.getenv(name)?.takeIf { it.isNotEmpty() }

private suspend fun await(
    monitor: NetworkMonitor,
    handle: Long,
    label: String,
) {
    try {
        withTimeout(REACT_TIMEOUT_MS) {
            monitor.state.first { it.networkId.let { id -> id is NetworkId.Link && id.handle == handle } }
        }
    } catch (e: Throwable) {
        throw IllegalStateException("timed out awaiting networkId=Link($label); had ${monitor.state.value}", e)
    }
}

private fun ifIndexOrDie(name: String): Long =
    NetworkInterface.getByName(name)?.index?.toLong()
        ?: run {
            System.err.println("FAIL: interface '$name' not visible to the JVM in this namespace")
            exitProcess(1)
        }

private fun ip(vararg args: String) {
    // inheritIO so any ip error surfaces in the log.
    val rc = ProcessBuilder("ip", *args).inheritIO().start().waitFor()
    if (rc != 0) {
        System.err.println("FAIL: 'ip ${args.joinToString(" ")}' exited $rc")
        exitProcess(1)
    }
}

/**
 * Runs [command] with every thread of this process stopped (`SIGSTOP`), so nothing reads the monitor's socket meanwhile: a reader that runs
 * takes what waits at once and, on a fast host, is never behind. The shell continues the process however [command] ended.
 */
private fun whileThisProcessIsStopped(command: String) {
    val pid = ProcessHandle.current().pid()
    val shell = "trap 'kill -CONT $pid' EXIT; kill -STOP $pid && $command"
    val rc = ProcessBuilder("sh", "-c", shell).inheritIO().start().waitFor()
    check(rc == 0) { "'$command' exited $rc" }
}

/** What the reader is put through before the change it must see. */
private enum class Leg(
    val argument: String,
) {
    /** The primary link goes down: a link event, which also removes its default route. */
    LinkDown("link-down"),

    /** Only the primary's default route goes: no link or address event tells of it. */
    RoutesOnly("routes-only"),

    /** So many changes at once that the kernel drops messages and says so once (`ENOBUFS`); then the link goes down. */
    Overrun("overrun"),
}

/** Messages the kernel dropped on this process's netlink sockets: `Drops`, the ninth column of `/proc/net/netlink`. */
private fun droppedMessages(): Long {
    val pid = ProcessHandle.current().pid().toString()
    return File("/proc/net/netlink")
        .readLines()
        .map { it.trim().split(Regex("\\s+")) }
        .filter { it.size >= 9 && it[2] == pid }
        .sumOf { it[8].toLong() }
}

fun main(args: Array<String>) {
    val primary = rEnv("NETMON_REACT_PRIMARY") ?: return // not under the reactive netns harness — no-op
    val after = rEnv("NETMON_REACT_AFTER") ?: return
    val leg = Leg.entries.single { it.argument == args.single() }
    val primaryIdx = ifIndexOrDie(primary)
    val afterIdx = ifIndexOrDie(after)

    val monitor = NetlinkNetworkMonitor()
    try {
        runBlocking {
            await(monitor, primaryIdx, "$primary($primaryIdx)")
            when (leg) {
                Leg.LinkDown -> ip("link", "set", primary, "down")
                Leg.RoutesOnly -> ip("route", "del", "default", "dev", primary)
                Leg.Overrun -> {
                    val changes = File.createTempFile("netns-overrun", ".batch")
                    changes.writeText((0 until OVERRUN_CHANGES).joinToString("\n") { "link set $after mtu ${1400 + it % 2}" })
                    whileThisProcessIsStopped("ip -batch '${changes.path}'")
                    changes.delete()
                    check(droppedMessages() > 0) { "the kernel dropped nothing, so nothing was tested" }
                    ip("link", "set", primary, "down")
                }
            }
            // The recv loop must react and re-emit the new primary.
            await(monitor, afterIdx, "$after($afterIdx) after ${leg.argument}")
        }
        println("JVM reactive probe OK — networkId flipped $primary($primaryIdx) → $after($afterIdx) on ${leg.argument}")
    } catch (e: Throwable) {
        System.err.println("JVM reactive probe FAILED (last state=${monitor.state.value}): ${e.message}")
        exitProcess(1)
    } finally {
        monitor.close()
    }
}

/** One change is a message of about 2 KB charged to a queue of 208 KB by default (`net.core.rmem_default`) that nobody reads: room for 40 MB. */
private const val OVERRUN_CHANGES = 20_000

private const val REACT_TIMEOUT_MS = 30_000L
