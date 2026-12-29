@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.testkit.flight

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
     * `netstat -s`, once a protocol, run by one [shell] started once: a read starts no process of the JVM's own. A process the JVM
     * starts can hold a JDK socket, which then keeps its port after the JVM closed it, for as long as each host's source below says.
     */
    sealed interface ByShell : CounterSource {
        /** The command that starts the shell: it reads a protocol name a line and prints its counters, then a line of [END] and netstat's exit status. */
        val shell: List<String>
        val protocols: List<String>

        fun parse(printed: String): Map<String, Long>
    }

    /**
     * macOS: `-p udp` and `-p ip`. A new process holds a copy of every JDK socket descriptor until it runs its program: with a
     * netstat started per read, 307 of 3000 rebinds of a just-closed port were refused; with none, 0.
     */
    data object PosixNetstat : ByShell {
        override val shell = listOf("/bin/sh", "-c", "while read p; do $NETSTAT -s -p \"\$p\" 2>&1; echo \"$END \$?\"; done")
        override val protocols = listOf("udp", "ip")

        override fun parse(printed: String) = netstatCounters(printed)
    }

    /**
     * Windows: `-p UDP` and `-p UDPv6`. The JDK makes a socket and only then marks it uninheritable, in two calls: a process that another
     * thread starts between them holds that socket until it ends. Beside a loop that opens and closes sockets about 1 netstat in 50 took one,
     * and its port was refused for the 15 to 25 ms that netstat ran; with none started, 0 of 3 million rebinds were refused. The loop ends with its input (`set /p` fails).
     */
    data object WindowsNetstat : ByShell {
        override val shell =
            listOf(
                "cmd.exe",
                "/d",
                "/q",
                "/v:on",
                "/c",
                "for /l %i in (1,0,2) do ((set /p p=|| exit)& $WINDOWS_NETSTAT -s -p !p! 2>&1& echo $END !errorlevel!)",
            )
        override val protocols = listOf("UDP", "UDPv6")

        override fun parse(printed: String) = windowsNetstatCounters(printed)
    }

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
        is CounterSource.ByShell ->
            when (val running = shell.load()) {
                is Shell.Running -> netstatRead(source, running)
                is Shell.Refused -> KernelCounters.Unread(running.why)
                is Shell.NotStarted -> KernelCounters.Unread(Unreadable.ToolFailed.ShellEnded(NETSTAT))
            }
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

/** Each of [from]'s protocols printed by [shell], each printout read as [from] prints it. */
private fun netstatRead(
    from: CounterSource.ByShell,
    shell: Shell.Running,
): KernelCounters {
    val values = LinkedHashMap<String, Long>()
    for (protocol in from.protocols) {
        when (val printed = shell.run(protocol)) {
            is Netstat.Printed -> values += from.parse(printed.text)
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

/** The shell that runs every netstat ([CounterSource.ByShell.shell]): started once, on the thread of the first test to ask. */
private sealed interface Shell {
    data object NotStarted : Shell

    class Refused(
        val why: Unreadable.ToolFailed,
    ) : Shell

    class Running(
        val process: Process,
    ) : Shell {
        private val input = process.outputStream.bufferedWriter()
        private val output = process.inputStream.bufferedReader()

        /** Reader thread only. */
        fun run(protocol: String): Netstat {
            val command = "netstat -s -p $protocol"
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

/** Starts the shell here, once: the asking thread is between tests, closing no socket while the shell starts. */
private fun startShell() {
    if (source !is CounterSource.ByShell || shell.load() !is Shell.NotStarted) return
    val started =
        try {
            Shell.Running(ProcessBuilder(source.shell).redirectErrorStream(true).start())
        } catch (failed: java.io.IOException) {
            Shell.Refused(Unreadable.ToolFailed.Threw(source.shell.joinToString(" "), failed))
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

/** Windows' own, in System32, which every Windows `PATH` holds. */
private const val WINDOWS_NETSTAT = "netstat"
private const val END = "core-flight-counters-end"
private const val READ_BOUND_SECONDS = 5L
