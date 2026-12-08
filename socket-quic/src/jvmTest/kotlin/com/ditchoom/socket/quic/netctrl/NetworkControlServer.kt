package com.ditchoom.socket.quic.netctrl

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Host-side TCP server that executes network manipulation commands on the Android emulator
 * via `adb shell su 0 <command>`. The device test connects and sends [NetCtrlCommand]s;
 * this server responds with [NetCtrlResponse]s.
 *
 * Usage: `NetworkControlServerKt [port] [--serial=<adb serial>]` — port defaults to 0, meaning
 * OS-assigned. Prints "READY port=<port>" with the **bound** port when accepting connections;
 * callers parse it from there instead of hardcoding a constant on both sides.
 *
 * [adbSerial] pins every `adb` invocation to one device with `-s`. Bare `adb` fails outright when
 * more than one device is attached, which is not a hypothetical: a developer with an emulator *and*
 * a handset plugged in gets `error: more than one device/emulator` from a server whose entire job is
 * running adb commands, and every impairment silently becomes a no-op (this class logs adb failures
 * as "non-fatal").
 */
class NetworkControlServer(
    private val port: Int = 0,
    private val adbSerial: String? = null,
    /**
     * How a privileged device command is run. A seam, because every interesting state of this class
     * is one `adb` cannot be asked to produce on demand — an unrooted device, a wrong serial, adb
     * missing — and #389 is exactly what an untestable decision costs: five migration tests passed
     * against a healthy network for months.
     */
    private val shell: DeviceShell = DeviceShell.adb(adbSerial),
) {
    // Lazy: constructing a server must not bind a port. NetworkControlServerCapabilityTests builds
    // one purely to drive `dispatch`, and a socket opened in the constructor would be a real resource
    // held by a unit test that never calls run().
    private val serverSocket by lazy { ServerSocket(port) }
    private val appliedModifications = ConcurrentLinkedQueue<String>()
    private val scheduler =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "net-ctrl-scheduler").apply { isDaemon = true }
        }

    fun run() {
        Runtime.getRuntime().addShutdownHook(
            Thread {
                cleanup()
                // A scheduled airplane-mode recovery still pending runs now rather than never.
                scheduler.shutdownNow().forEach { it.run() }
            },
        )

        println("READY port=${serverSocket.localPort}")
        System.out.flush()

        while (!serverSocket.isClosed) {
            try {
                val client = serverSocket.accept()
                println("[net-ctrl] Client connected: ${client.remoteSocketAddress}")
                handleClient(client)
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 0 // no timeout on server side — wait for commands indefinitely
            val inp = client.getInputStream()
            val out = client.getOutputStream()

            while (!client.isClosed) {
                val command =
                    try {
                        NetCtrlFraming.recv(inp, NetCtrlCommandCodec)
                    } catch (_: IOException) {
                        break
                    }

                println("[net-ctrl] << $command")
                val response = dispatch(command)
                println("[net-ctrl] >> $response")

                try {
                    NetCtrlFraming.send(out, NetCtrlResponseCodec, response)
                } catch (_: IOException) {
                    break // client disconnected (e.g., airplane mode)
                }
            }
        } catch (e: Exception) {
            println("[net-ctrl] Client error: ${e.message}")
        } finally {
            client.close()
            println("[net-ctrl] Client disconnected, running cleanup")
            cleanup()
        }
    }

    /**
     * Run [shellCommand] and answer for it: [NetCtrlResponse.Ok] only when it actually ran.
     *
     * This is the heart of #389. Every impairment used to call `adb(...)`, ignore what came back, and
     * return `Ok` unconditionally — so on an unrooted device `su: inaccessible or not found` was
     * printed as "non-fatal" and the caller was told the network had been impaired. A response that
     * cannot say "no" is not a response.
     */
    private fun applying(vararg shellCommands: String): NetCtrlResponse {
        for (shellCommand in shellCommands) {
            when (val outcome = shell.run(shellCommand)) {
                is ShellOutcome.Ran -> Unit
                is ShellOutcome.Failed ->
                    return NetCtrlResponse.Error(
                        "`$shellCommand` failed (exit ${outcome.exitCode}): ${outcome.output.ifEmpty { "<no output>" }}",
                    )
            }
        }
        return NetCtrlResponse.Ok()
    }

    /**
     * Whether this host can run privileged commands on the device, decided once and remembered.
     *
     * `su 0 id` is the question the impairments are really asking, and it is asked directly rather
     * than inferred from an impairment's exit code — an `iptables` rule can fail for reasons that
     * have nothing to do with root, and conflating the two would make the capability answer wrong in
     * both directions.
     */
    private val impairmentCapability: NetCtrlResponse by lazy {
        when (val outcome = shell.run("id")) {
            is ShellOutcome.Ran -> NetCtrlResponse.ImpairmentAvailable()
            is ShellOutcome.Failed ->
                NetCtrlResponse.ImpairmentUnavailable(
                    "privileged device commands are unavailable: `su 0 id` exited ${outcome.exitCode}" +
                        " (${outcome.output.ifEmpty { "<no output>" }}). Impairment needs a rooted device;" +
                        " iptables/tc/airplane-mode cannot be applied on this one.",
                )
        }
    }

    /**
     * Drive one command without a socket — the seam [NetworkControlServerCapabilityTests] uses.
     *
     * Named for what it is rather than widening [dispatch]: the tests need to assert what the server
     * *answers*, and the answer is the whole of #389.
     */
    internal fun dispatchForTest(command: NetCtrlCommand): NetCtrlResponse = dispatch(command)

    /** The undo commands currently tracked for cleanup, oldest first. */
    internal fun trackedForTest(): List<String> = appliedModifications.toList()

    private fun dispatch(command: NetCtrlCommand): NetCtrlResponse =
        when (command) {
            is NetCtrlCommand.BlockUdp -> blockUdp(command.uid)
            is NetCtrlCommand.UnblockUdp -> unblockUdp()
            is NetCtrlCommand.QueryUdpDrops -> udpDrops()
            is NetCtrlCommand.AddLatency ->
                when (val support = netem) {
                    is NetemSupport.Absent -> NetCtrlResponse.Error(support.why)
                    NetemSupport.Present ->
                        onEgressInterface { dev ->
                            applying("tc qdisc add dev $dev root netem delay ${command.ms}ms")
                                .alsoTrackingOnSuccess("tc qdisc del dev $dev root")
                        }
                }
            is NetCtrlCommand.RemoveLatency ->
                onEgressInterface { dev ->
                    applying("tc qdisc del dev $dev root")
                        .alsoUntrackingOnSuccess("tc qdisc del dev $dev root")
                }
            // Not tracked for cleanup: the recovery the device scheduled first is its undo. The device
            // drops the control channel right after sending this, and the disconnect cleanup used to
            // write `airplane_mode_on 0` at once — without the broadcast — so the setting read Off while
            // the radios were still going down and stayed down until the scheduled broadcast.
            is NetCtrlCommand.AirplaneOn ->
                applying(
                    "settings put global airplane_mode_on 1",
                    "am broadcast -a android.intent.action.AIRPLANE_MODE",
                )
            is NetCtrlCommand.AirplaneOff -> {
                airplaneOff()
                NetCtrlResponse.Ok()
            }
            is NetCtrlCommand.ScheduleAirplaneOff -> {
                scheduler.schedule({
                    println("[net-ctrl] Scheduled AIRPLANE_OFF firing")
                    airplaneOff()
                }, command.delayMs, TimeUnit.MILLISECONDS)
                NetCtrlResponse.Scheduled(command.delayMs)
            }
            is NetCtrlCommand.Cleanup -> {
                cleanup()
                NetCtrlResponse.Ok()
            }
            is NetCtrlCommand.Ping -> {
                NetCtrlResponse.Ok()
            }
            is NetCtrlCommand.QueryImpairment -> impairmentCapability
            is NetCtrlCommand.QueryLatencyImpairment -> latencyCapability()
        }

    /** The device's `netem` qdisc, decided once: read from its kernel config and its `tc`, never by applying it. */
    private val netem: NetemSupport by lazy { netemSupportOf(shell.run(KERNEL_NETEM_QUERY), shell.run(TC_NETEM_QUERY)) }

    private fun latencyCapability(): NetCtrlResponse =
        when (val root = impairmentCapability) {
            is NetCtrlResponse.ImpairmentAvailable ->
                when (val support = netem) {
                    NetemSupport.Present -> root
                    is NetemSupport.Absent -> NetCtrlResponse.ImpairmentUnavailable(support.why)
                }
            else -> root
        }

    /**
     * Which device interface an impairment applies to, decided once and remembered.
     *
     * `eth0` was hardcoded, and no emulator image this suite runs on has one: the API-29 lane routes
     * through `radio0`, so `tc qdisc add dev eth0` fails with `Cannot find device "eth0"` (#554).
     * That was invisible until #389 made the server answer for what it did — before, the failure was
     * logged "non-fatal" and reported `Ok`, which is the same vacuous pass #389 exists to remove. The
     * red is the fix working; the interface name was the remaining half.
     *
     * Asked of the device rather than guessed, because the answer differs per image and per API level
     * and a wrong constant fails in exactly the way that is hardest to see. `ip route get` names the
     * interface the device would really use to reach the harness — which is the one that has to be
     * impaired for the test to mean anything. A router-less device answers [Undiscoverable] and every
     * latency impairment becomes an [NetCtrlResponse.Error] naming it, rather than a `tc` command
     * against a device that does not exist.
     */
    private sealed interface EgressInterface {
        data class Named(
            val name: String,
        ) : EgressInterface

        data class Undiscoverable(
            val detail: String,
        ) : EgressInterface
    }

    private val egressInterface: EgressInterface by lazy {
        when (val outcome = shell.run(EGRESS_ROUTE_QUERY)) {
            is ShellOutcome.Failed ->
                EgressInterface.Undiscoverable(
                    "`$EGRESS_ROUTE_QUERY` failed (exit ${outcome.exitCode}): " +
                        "${outcome.output.ifEmpty { "<no output>" }}. Without the egress interface a latency " +
                        "impairment cannot be applied to the interface the device actually uses.",
                )
            is ShellOutcome.Ran ->
                parseEgressInterface(outcome.output)?.let(EgressInterface::Named)
                    ?: EgressInterface.Undiscoverable(
                        "`$EGRESS_ROUTE_QUERY` named no interface (no `dev <name>` in " +
                            "${outcome.output.ifEmpty { "<no output>" }}), so there is nothing to apply `tc` to.",
                    )
        }
    }

    /** Run [block] against the discovered interface, or answer why there is none. */
    private fun onEgressInterface(block: (String) -> NetCtrlResponse): NetCtrlResponse =
        when (val iface = egressInterface) {
            is EgressInterface.Named -> block(iface.name)
            is EgressInterface.Undiscoverable -> NetCtrlResponse.Error(iface.detail)
        }

    /**
     * Drop [uid]'s UDP in both families, from a chain of our own hooked **first** in `OUTPUT`.
     *
     * The rule this replaces (`iptables -A OUTPUT -p udp -j DROP`) covered IPv4 only and had no counter
     * anyone read, so whether it dropped the app's datagrams was never observed (#702). Position 1
     * keeps the verdict independent of whatever the platform's `oem_out`/`fw_OUTPUT`/`bw_OUTPUT`
     * chains do, `ip6tables` covers a harness reached over IPv6, and the owner match scopes the counter
     * [udpDrops] reports to the app's own datagrams.
     */
    private fun blockUdp(uid: Int): NetCtrlResponse {
        for (family in UDP_BLOCK_FAMILIES) {
            val applied =
                applying(
                    "$family -w -N $UDP_BLOCK_CHAIN",
                    "$family -w -A $UDP_BLOCK_CHAIN -p udp -m owner --uid-owner $uid -j DROP",
                    "$family -w -I OUTPUT 1 -j $UDP_BLOCK_CHAIN",
                )
            if (applied !is NetCtrlResponse.Ok) return applied
            // Tracked reversed so cleanup, which runs newest first, unhooks, then flushes, then deletes.
            udpBlockUndo(family).reversed().forEach(::track)
        }
        return NetCtrlResponse.Ok()
    }

    private fun unblockUdp(): NetCtrlResponse {
        for (family in UDP_BLOCK_FAMILIES) {
            val undo = udpBlockUndo(family)
            val removed = applying(*undo.toTypedArray())
            if (removed !is NetCtrlResponse.Ok) return removed
            undo.forEach(::untrack)
        }
        return NetCtrlResponse.Ok()
    }

    private fun udpBlockUndo(family: String): List<String> =
        listOf(
            "$family -w -D OUTPUT -j $UDP_BLOCK_CHAIN",
            "$family -w -F $UDP_BLOCK_CHAIN",
            "$family -w -X $UDP_BLOCK_CHAIN",
        )

    /** The block's DROP counters per family, with both `OUTPUT` chains as the evidence behind them. */
    private fun udpDrops(): NetCtrlResponse {
        val packets = mutableListOf<Long>()
        val chains = StringBuilder()
        for (family in UDP_BLOCK_FAMILIES) {
            val counted =
                when (val outcome = shell.run("$family -w -L $UDP_BLOCK_CHAIN -v -n -x")) {
                    is ShellOutcome.Failed ->
                        return NetCtrlResponse.Error(
                            "`$family -L $UDP_BLOCK_CHAIN` failed (exit ${outcome.exitCode}): ${outcome.output}",
                        )
                    is ShellOutcome.Ran ->
                        parseDropPackets(outcome.output)
                            ?: return NetCtrlResponse.Error("no DROP rule in `$family -L $UDP_BLOCK_CHAIN`: ${outcome.output}")
                }
            packets += counted
            val output =
                when (val outcome = shell.run("$family -w -L OUTPUT -v -n -x --line-numbers")) {
                    is ShellOutcome.Ran -> outcome.output
                    is ShellOutcome.Failed -> "`$family -L OUTPUT` failed (exit ${outcome.exitCode}): ${outcome.output}"
                }
            chains.append("[$family OUTPUT]\n").append(output).append('\n')
        }
        return NetCtrlResponse.UdpDrops(packets[0], packets[1], chains.toString().take(MAX_CHAIN_LISTING))
    }

    /** Record the undo for a modification that actually applied — and only then. */
    private fun NetCtrlResponse.alsoTrackingOnSuccess(reverseCommand: String): NetCtrlResponse =
        also { if (it is NetCtrlResponse.Ok) track(reverseCommand) }

    /**
     * Forget an undo whose removal actually applied — and only then.
     *
     * Untracking on a failed removal would drop the cleanup for a rule still installed on the device,
     * leaving it behind for every later test on that emulator.
     */
    private fun NetCtrlResponse.alsoUntrackingOnSuccess(reverseCommand: String): NetCtrlResponse =
        also { if (it is NetCtrlResponse.Ok) untrack(reverseCommand) }

    private fun airplaneOff() {
        adb("settings put global airplane_mode_on 0")
        adb("am broadcast -a android.intent.action.AIRPLANE_MODE")
        // Re-establish adb reverse mappings — airplane mode clears them
        Thread.sleep(1000) // wait for network stack to settle
        reestablishAdbReverse()
    }

    /**
     * Restore the one mapping this server owns: its **own** bound port, and only if it is gone.
     *
     * It used to re-establish `tcp:4433` and `tcp:9998` — two constants, both wrong by the time this
     * ran. 9998 was the legacy control port from before the server started binding 0, so after
     * airplane mode the recovery restored a mapping to a port nothing was listening on while the
     * mapping the device actually needed stayed dropped. 4433 was the old QUIC port, which never
     * needed a mapping at all: `adb reverse` forwards **TCP** and QUIC is UDP. Neither number can be
     * known ahead of time or is needed, so neither is written down.
     *
     * ## Why it asks first
     * "Restore" is not "re-register". Re-registering a mapping that is still **live** corrupts it:
     * measured on an SM-F956U1, where airplane mode never actually fires (the device is not rooted,
     * so `su 0 settings put …` is a no-op) and the mapping was therefore still up. After the
     * unconditional re-add, every subsequent device connection arrived from the impossible peer
     * address `/1.0.0.0:55917` — the *same* source port four times running — and although this server
     * read the `Ping` and wrote `Ok`, the reply never reached the device, which timed out. Four
     * migration tests skipped with "net-ctrl did not answer", on a channel that had answered.
     *
     * `adb reverse --list` costs one process and turns the operation idempotent: the airplane-mode
     * case (mapping genuinely dropped) re-adds, and the case where nothing was dropped leaves a
     * working channel alone. Removing-then-adding would also be idempotent but would tear down the
     * live channel for no reason on exactly the hosts where nothing needed restoring.
     */
    private fun reestablishAdbReverse() {
        val boundPort = serverSocket.localPort
        val mapping = "tcp:$boundPort"
        if (adbReverseListContains(mapping)) {
            println("[net-ctrl] adb reverse $mapping still mapped — leaving it alone (re-adding a live mapping breaks it)")
            return
        }
        println("[net-ctrl] Re-establishing adb reverse $mapping (the control channel)")
        ProcessBuilder(adbCommand("reverse", mapping, mapping))
            .redirectErrorStream(true)
            .start()
            .waitFor()
    }

    /**
     * Whether adb still lists [mapping] as reversed for this device.
     *
     * A failed/empty `adb reverse --list` answers "no", which lands on the re-add path — the safe
     * direction, since that is the branch that was unconditional before.
     */
    private fun adbReverseListContains(mapping: String): Boolean =
        try {
            val process =
                ProcessBuilder(adbCommand("reverse", "--list"))
                    .redirectErrorStream(true)
                    .start()
            val listing =
                process.inputStream
                    .bufferedReader()
                    .readText()
            process.waitFor()
            // `adb reverse --list` prints `<transport> <remote> <local>`, e.g. `UsbFfs tcp:64779 tcp:64779`.
            listing.lineSequence().any { it.split(Regex("\\s+")).contains(mapping) }
        } catch (e: Exception) {
            println("[net-ctrl]   adb reverse --list failed (${e.message}) — assuming the mapping is gone")
            false
        }

    /** `adb`, pinned to [adbSerial] when one was supplied. */
    private fun adbCommand(vararg args: String): List<String> =
        buildList {
            add("adb")
            if (adbSerial != null) {
                add("-s")
                add(adbSerial)
            }
            addAll(args)
        }

    /**
     * Run [shellCommand] on the device, ignoring how it went.
     *
     * The remaining callers are the ones where there is genuinely nothing to report to: cleanup on a
     * shutdown hook, and the scheduled airplane-mode recovery, which fires long after the caller's
     * connection is gone. Anything a client is waiting on goes through [applying] instead.
     */
    private fun adb(shellCommand: String) {
        when (val outcome = shell.run(shellCommand)) {
            is ShellOutcome.Ran -> if (outcome.output.isNotEmpty()) println("[net-ctrl]   adb: ${outcome.output}")
            is ShellOutcome.Failed ->
                println("[net-ctrl]   adb exit=${outcome.exitCode} (nobody is waiting on this one): ${outcome.output}")
        }
    }

    private fun track(reverseCommand: String) {
        appliedModifications.add(reverseCommand)
    }

    private fun untrack(reverseCommand: String) {
        appliedModifications.remove(reverseCommand)
    }

    private fun cleanup() {
        val mods = appliedModifications.toList()
        appliedModifications.clear()
        if (mods.isEmpty()) return
        println("[net-ctrl] Cleaning up ${mods.size} modification(s)")
        for (reverseCmd in mods.reversed()) {
            try {
                adb(reverseCmd)
            } catch (e: Exception) {
                println("[net-ctrl]   cleanup failed: ${e.message}")
            }
        }
    }

    internal companion object {
        /**
         * Asks which interface the device would use to reach the outside world.
         *
         * `ip route get` and not `ip route show default`: the emulator can carry more than one
         * default route (`radio0` plus a VPN or a second radio), and `get` resolves the choice the
         * kernel would actually make instead of leaving the caller to pick a line. The destination is
         * only a routing probe — nothing is sent to it.
         */
        internal const val EGRESS_ROUTE_QUERY = "ip route get 8.8.8.8"

        /**
         * Pull the interface name out of `ip route` output: the token after `dev`.
         *
         * Tolerates the field ordering differing across images (`... dev radio0 src 10.0.2.16 uid 0`
         * vs `... dev wlan0 table 1021 src ...`) by keying on the `dev` marker rather than a column
         * index. Returns null when no line names one, which the caller turns into a typed
         * [EgressInterface.Undiscoverable] rather than a guess.
         */
        internal fun parseEgressInterface(routeOutput: String): String? =
            routeOutput
                .lineSequence()
                .mapNotNull { line ->
                    val tokens = line.trim().split(WHITESPACE)
                    val marker = tokens.indexOf("dev")
                    if (marker < 0) null else tokens.getOrNull(marker + 1)?.takeIf { it.isNotBlank() }
                }.firstOrNull()

        private val WHITESPACE = Regex("\\s+")

        private const val UDP_BLOCK_CHAIN = "netctrl_udp"
        private val UDP_BLOCK_FAMILIES = listOf("iptables", "ip6tables")

        /** Bounds the listing so a response stays small whatever the device prints. */
        private const val MAX_CHAIN_LISTING = 6000

        /**
         * The packet count of the DROP rule in `iptables -L <chain> -v -n -x` output: the first column
         * of the line whose target column is `DROP`. Null when there is no such line, which the caller
         * answers as an error naming the listing.
         */
        internal fun parseDropPackets(listing: String): Long? =
            listing
                .lineSequence()
                .map { it.trim().split(WHITESPACE) }
                .firstOrNull { it.size > 2 && it[2] == "DROP" }
                ?.first()
                ?.toLongOrNull()

        /** The kernel's own build switch for the `netem` qdisc; no line when the image has no `/proc/config.gz`. */
        internal const val KERNEL_NETEM_QUERY = "zcat /proc/config.gz | grep -E '^(# )?CONFIG_NET_SCH_NETEM[= ]'"

        /** `tc`'s netem usage, parsed and never sent to the kernel: an image whose `tc` lacks netem says so here. */
        internal const val TC_NETEM_QUERY = "tc qdisc add dev lo root netem help"

        private const val KERNEL_WITHOUT_NETEM = "# CONFIG_NET_SCH_NETEM is not set"
        private const val TC_WITHOUT_NETEM = "does not support qdisc 'netem'"

        /**
         * [NetemSupport.Absent] when the kernel config says it was built without netem or `tc` says it has none (the
         * API 28 image says both), else [NetemSupport.Present]: a config that cannot be read is no evidence either way.
         */
        internal fun netemSupportOf(
            kernelConfig: ShellOutcome,
            tcHelp: ShellOutcome,
        ): NetemSupport =
            when {
                KERNEL_WITHOUT_NETEM in kernelConfig.text ->
                    NetemSupport.Absent("the device kernel has no netem qdisc: /proc/config.gz says `$KERNEL_WITHOUT_NETEM`")
                TC_WITHOUT_NETEM in tcHelp.text ->
                    NetemSupport.Absent("the device's tc has no netem qdisc: `${tcHelp.text.lineSequence().first()}`")
                else -> NetemSupport.Present
            }

        private val ShellOutcome.text: String
            get() =
                when (this) {
                    is ShellOutcome.Ran -> output
                    is ShellOutcome.Failed -> output
                }
    }
}

/** Whether a device can delay its packets with the `netem` qdisc. */
internal sealed interface NetemSupport {
    data object Present : NetemSupport

    /** [why] names the device's own evidence. */
    data class Absent(
        val why: String,
    ) : NetemSupport
}

fun main(args: Array<String>) {
    // 0 = OS-assigned. [run] prints the bound port, which the caller parses; a pinned default made
    // "the port is taken" a failure mode that only existed because of the constant.
    val port = args.firstOrNull { it.toIntOrNull() != null }?.toIntOrNull() ?: 0
    // Falls back to ANDROID_SERIAL, which adb honours natively — so the two ways of pinning a device
    // agree instead of one silently overriding the other.
    val serial =
        args
            .firstOrNull { it.startsWith("--serial=") }
            ?.removePrefix("--serial=")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SERIAL")?.takeIf { it.isNotBlank() }
    NetworkControlServer(port, serial).run()
}
