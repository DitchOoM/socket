@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.testkit.flight

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource

/** The counters from this host's [counterSource], read on the counters' own thread and waited for up to a bound. */
internal actual fun readKernelCounters(): KernelCounters {
    if (Thread.currentThread() is CountersThread) return readHere()
    startShell()
    val read = reader.submit(Callable { readHere() })
    return try {
        read.get(READ_BOUND_SECONDS, TimeUnit.SECONDS)
    } catch (late: TimeoutException) {
        read.cancel(false)
        KernelCounters.Unread(Unreadable.ToolFailed.RanPast("the counters' read", READ_BOUND_SECONDS))
    } catch (failed: ExecutionException) {
        KernelCounters.Unread(Unreadable.ToolFailed.Threw("the counters' read", failed))
    }
}

/** Where a host's UDP counters are read. */
internal sealed interface CounterSource {
    /** Linux: `/proc/net/snmp`, `snmp6` and `softnet_stat`, read as files. */
    data object Proc : CounterSource

    /**
     * macOS: `netstat -s -p udp` and `-p ip`, run by one shell started once. A process the JVM starts holds a copy of
     * every JDK socket descriptor until it runs its program, so a JDK socket closed meanwhile keeps its port: with a
     * netstat started per read, 307 of 3000 rebinds of a just-closed port were refused; with none, 0.
     */
    data object PosixNetstat : CounterSource

    /** Windows: `netstat -s -p UDP` and `-p UDPv6`, run per read; the JDK makes every Windows socket uninheritable. */
    data object WindowsNetstat : CounterSource

    class None(
        val looked: List<String>,
    ) : CounterSource
}

/**
 * Linux reads `/proc`; macOS runs `netstat`, which keeps the same counters behind `sysctl net.inet.udp.stats`; Windows
 * runs its own `netstat`, whose UDP table counts a buffer-full drop as a receive error.
 */
internal fun counterSource(
    osName: String,
    readable: (String) -> Boolean,
    executable: (String) -> Boolean,
): CounterSource =
    when {
        readable(SNMP) -> CounterSource.Proc
        executable(NETSTAT) -> CounterSource.PosixNetstat
        osName.startsWith("Windows") -> CounterSource.WindowsNetstat
        else -> CounterSource.None(listOf(SNMP, NETSTAT, "$WINDOWS_NETSTAT on Windows"))
    }

private val source = counterSource(System.getProperty("os.name"), { File(it).canRead() }, { File(it).canExecute() })

/** Reader thread only. */
private fun readHere(): KernelCounters =
    when (source) {
        is CounterSource.Proc -> linuxCounters()
        is CounterSource.PosixNetstat ->
            when (val running = shell.load()) {
                is Shell.Running -> netstatRead(POSIX_PROTOCOLS, ::netstatCounters, running::run)
                is Shell.Refused -> KernelCounters.Unread(running.why)
                is Shell.NotStarted -> KernelCounters.Unread(Unreadable.ToolFailed.ShellEnded(NETSTAT))
            }
        is CounterSource.WindowsNetstat -> netstatRead(WINDOWS_PROTOCOLS, ::windowsNetstatCounters) { spawned(WINDOWS_NETSTAT, it) }
        is CounterSource.None -> KernelCounters.Unread(Unreadable.NoSource(source.looked))
    }

private fun linuxCounters(): KernelCounters =
    try {
        val values = LinkedHashMap<String, Long>()
        values += snmpCounters(File(SNMP).readText())
        File(SNMP6).takeIf { it.canRead() }?.let { values += snmp6Counters(it.readText()) }
        File(SOFTNET).takeIf { it.canRead() }?.let { values += softnetCounters(it.readText()) }
        KernelCounters.Read(TimeSource.Monotonic.markNow(), values)
    } catch (failed: java.io.IOException) {
        KernelCounters.Unread(Unreadable.FileFailed("/proc/net", failed))
    }

/** Each of [protocols] printed by [run], each printout read by [parse]. */
private fun netstatRead(
    protocols: List<String>,
    parse: (String) -> Map<String, Long>,
    run: (String) -> Netstat,
): KernelCounters {
    val values = LinkedHashMap<String, Long>()
    for (protocol in protocols) {
        when (val printed = run(protocol)) {
            is Netstat.Printed -> values += parse(printed.text)
            is Netstat.Failed -> return KernelCounters.Unread(printed.why)
        }
    }
    return KernelCounters.Read(TimeSource.Monotonic.markNow(), values)
}

private sealed interface Netstat {
    class Printed(
        val text: String,
    ) : Netstat

    class Failed(
        val why: Unreadable.ToolFailed,
    ) : Netstat
}

/** [tool] `-s -p` [protocol] in a process of its own. */
private fun spawned(
    tool: String,
    protocol: String,
): Netstat {
    val command = "$tool -s -p $protocol"
    return try {
        val process = ProcessBuilder(tool, "-s", "-p", protocol).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        when {
            !process.waitFor(READ_BOUND_SECONDS, TimeUnit.SECONDS) -> {
                process.destroyForcibly()
                Netstat.Failed(Unreadable.ToolFailed.RanPast(command, READ_BOUND_SECONDS))
            }
            process.exitValue() != 0 -> Netstat.Failed(Unreadable.ToolFailed.Exited(command, process.exitValue(), text))
            else -> Netstat.Printed(text)
        }
    } catch (failed: java.io.IOException) {
        Netstat.Failed(Unreadable.ToolFailed.Threw(command, failed))
    }
}

/** The shell that runs every macOS read: started once, on the thread of the first test to ask. */
private sealed interface Shell {
    data object NotStarted : Shell

    class Refused(
        val why: Unreadable.ToolFailed,
    ) : Shell

    /** Reads a protocol name a line and prints its counters, then a line of [END] and netstat's exit status. */
    class Running(
        val process: Process,
    ) : Shell {
        private val input = process.outputStream.bufferedWriter()
        private val output = process.inputStream.bufferedReader()

        /** Reader thread only. */
        fun run(protocol: String): Netstat {
            val command = "$NETSTAT -s -p $protocol"
            return try {
                input.write(protocol)
                input.newLine()
                input.flush()
                val text = StringBuilder()
                var line = output.readLine()
                while (line != null && !line.startsWith(END)) {
                    text.append(line).append('\n')
                    line = output.readLine()
                }
                when (val status = line?.removePrefix(END)?.trim()) {
                    null -> Netstat.Failed(Unreadable.ToolFailed.ShellEnded(command))
                    "0" -> Netstat.Printed(text.toString())
                    else -> Netstat.Failed(Unreadable.ToolFailed.Exited(command, status.toInt(), text.toString()))
                }
            } catch (failed: java.io.IOException) {
                Netstat.Failed(Unreadable.ToolFailed.Threw(command, failed))
            }
        }
    }
}

private val shell = AtomicReference<Shell>(Shell.NotStarted)

/** Starts the macOS shell here, once: the asking thread is between tests, closing no socket while the shell starts. */
private fun startShell() {
    if (source !is CounterSource.PosixNetstat || shell.load() !is Shell.NotStarted) return
    val started =
        try {
            val script = "while read p; do $NETSTAT -s -p \"\$p\" 2>&1; echo \"$END \$?\"; done"
            Shell.Running(ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start())
        } catch (failed: java.io.IOException) {
            Shell.Refused(Unreadable.ToolFailed.Threw("/bin/sh running $NETSTAT", failed))
        }
    if (!shell.compareAndSet(Shell.NotStarted, started) && started is Shell.Running) started.process.destroy()
}

/** The one thread that makes every read. */
private class CountersThread(
    task: Runnable,
) : Thread(task, "core-flight-counters") {
    init {
        isDaemon = true
    }
}

/** A read that waits holds no test. */
private val reader = Executors.newSingleThreadExecutor(::CountersThread)

internal actual fun offTestThread(task: () -> Unit) {
    startShell()
    reader.execute(task)
}

private const val SNMP = "/proc/net/snmp"
private const val SNMP6 = "/proc/net/snmp6"
private const val SOFTNET = "/proc/net/softnet_stat"
private const val NETSTAT = "/usr/sbin/netstat"
private val POSIX_PROTOCOLS = listOf("udp", "ip")

/** Windows' own, in System32, which every Windows `PATH` holds. */
private const val WINDOWS_NETSTAT = "netstat"
private val WINDOWS_PROTOCOLS = listOf("UDP", "UDPv6")
private const val END = "core-flight-counters-end"
private const val READ_BOUND_SECONDS = 5L
