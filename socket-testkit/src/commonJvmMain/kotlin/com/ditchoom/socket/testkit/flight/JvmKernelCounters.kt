package com.ditchoom.socket.testkit.flight

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource

/** Linux reads `/proc`; macOS runs `netstat`, which keeps the same counters behind `sysctl net.inet.udp.stats`. */
internal actual fun readKernelCounters(): KernelCounters =
    when {
        File(SNMP).canRead() -> linuxCounters()
        File(NETSTAT).canExecute() -> macCounters()
        else -> KernelCounters.Unread("neither $SNMP nor $NETSTAT is here")
    }

private fun linuxCounters(): KernelCounters =
    try {
        val values = LinkedHashMap<String, Long>()
        values += snmpCounters(File(SNMP).readText())
        File(SNMP6).takeIf { it.canRead() }?.let { values += snmp6Counters(it.readText()) }
        File(SOFTNET).takeIf { it.canRead() }?.let { values += softnetCounters(it.readText()) }
        KernelCounters.Read(TimeSource.Monotonic.markNow(), values)
    } catch (failed: java.io.IOException) {
        KernelCounters.Unread("reading /proc/net threw $failed")
    }

private fun macCounters(): KernelCounters {
    val values = LinkedHashMap<String, Long>()
    for (protocol in listOf("udp", "ip")) {
        when (val run = netstat(protocol)) {
            is Netstat.Printed -> values += netstatCounters(run.text)
            is Netstat.Failed -> return KernelCounters.Unread(run.reason)
        }
    }
    return KernelCounters.Read(TimeSource.Monotonic.markNow(), values)
}

private sealed interface Netstat {
    class Printed(
        val text: String,
    ) : Netstat

    class Failed(
        val reason: String,
    ) : Netstat
}

private fun netstat(protocol: String): Netstat =
    try {
        val process = ProcessBuilder(NETSTAT, "-s", "-p", protocol).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        when {
            !process.waitFor(NETSTAT_BOUND_SECONDS, TimeUnit.SECONDS) -> {
                process.destroyForcibly()
                Netstat.Failed("$NETSTAT -s -p $protocol ran past ${NETSTAT_BOUND_SECONDS}s")
            }
            process.exitValue() != 0 -> Netstat.Failed("$NETSTAT -s -p $protocol exited ${process.exitValue()}: $text")
            else -> Netstat.Printed(text)
        }
    } catch (failed: java.io.IOException) {
        Netstat.Failed("$NETSTAT -s -p $protocol threw $failed")
    }

/** One daemon thread reads every test's start counters; a read that waits holds no test. */
private val reader =
    Executors.newSingleThreadExecutor { task -> Thread(task, "core-flight-counters").apply { isDaemon = true } }

internal actual fun offTestThread(task: () -> Unit) {
    reader.execute(task)
}

private const val SNMP = "/proc/net/snmp"
private const val SNMP6 = "/proc/net/snmp6"
private const val SOFTNET = "/proc/net/softnet_stat"
private const val NETSTAT = "/usr/sbin/netstat"
private const val NETSTAT_BOUND_SECONDS = 5L
