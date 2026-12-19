@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.bench

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.connect
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.consume
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.RUSAGE_SELF
import platform.posix.getenv
import platform.posix.getrusage
import platform.posix.rusage
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The Apple leg of `TcpPackingBench` (jvmTest): many small writes in flight on one Network.framework connection.
 * Not a test: it runs only when `PACKING_BENCH=<seconds>,<rounds>` is set, from the test binary
 * (`test.kexe --ktest_filter=*ApplePackingBench*`). One tab-separated line per cell on stdout:
 * `round mode size writers nodelay msgs/s socket-sends/msg cpu-ms/MiB`, sends from `getrusage`'s `ru_msgsnd`
 * (the process's socket sends: the server only reads in `oneway`). Network.framework's own send path may batch below
 * that count; the count is what this process asked of the kernel.
 */
@OptIn(ExperimentalForeignApi::class)
class ApplePackingBench {
    @Test
    fun run() {
        val spec = getenv("PACKING_BENCH")?.toKString() ?: return
        val seconds = spec.substringBefore(',').toInt()
        val rounds = spec.substringAfter(',', "1").toInt()
        repeat(rounds) { round ->
            for (size in intArrayOf(16, 128)) {
                for (writers in intArrayOf(1, 8, 64)) {
                    for (nd in listOf(true, false)) {
                        val r = runBlocking { cell(size, writers, nd, seconds) }
                        println("BENCH\t$round\toneway\t$size\t$writers\t${if (nd) "on" else "off"}\t${r.joinToString("\t")}")
                    }
                }
            }
        }
    }

    private class Usage(
        val sends: Long,
        val cpuNanos: Long,
    )

    private fun usage(): Usage =
        memScoped {
            val u = alloc<rusage>()
            getrusage(RUSAGE_SELF, u.ptr)
            val cpu =
                (u.ru_utime.tv_sec + u.ru_stime.tv_sec) * 1_000_000_000L +
                    (u.ru_utime.tv_usec + u.ru_stime.tv_usec).toLong() * 1_000L
            Usage(u.ru_msgsnd, cpu)
        }

    @Volatile
    private var running = true

    private suspend fun cell(
        size: Int,
        writers: Int,
        noDelay: Boolean,
        seconds: Int,
    ): List<String> {
        val options = if (noDelay) TcpOptions.Default.withNoDelay() else TcpOptions.Default
        val config = TcpConfig.server(TransportConfig.Default, options = options)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = PlatformTcpListener.allocate(config)
        val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val received = AtomicLong(0)
        scope.launch {
            accepted.collect { peer ->
                launch {
                    try {
                        while (true) {
                            received.addAndGet(peer.read { consume() }.fold({ it }, { break }).toLong())
                        }
                    } catch (_: Exception) {
                    } finally {
                        peer.close()
                    }
                }
            }
        }
        val client = TcpConnection.connect(Dial("127.0.0.1", server.port()), config).orReturn { error("no connection: $it") }
        running = true
        repeat(writers) {
            scope.launch {
                val msg = BufferFactory.Default.allocate(size.bytes)
                repeat(size) { msg.writeByte(7) }
                try {
                    while (running) {
                        msg.position(0)
                        msg.setLimit(size)
                        while (msg.hasRemaining()) client.writeAvailable(msg, Duration.INFINITE)
                    }
                } catch (_: Exception) {
                }
            }
        }
        delay(1000)
        val b0 = received.value
        val u0 = usage()
        val t0 = TimeSource.Monotonic.markNow()
        delay(seconds * 1000L)
        val b1 = received.value
        val u1 = usage()
        val elapsed = t0.elapsedNow().inWholeNanoseconds / 1e9
        running = false
        client.close()
        delay(50)
        server.close()
        scope.cancel()
        val msgs = (b1 - b0).toDouble() / size
        val mib = (b1 - b0).toDouble() / (1 shl 20)
        return listOf(
            (msgs / elapsed).toLong().toString(),
            ((u1.sends - u0.sends) / msgs).toString().take(6),
            ((u1.cpuNanos - u0.cpuNanos) / 1e6 / mib).toLong().toString(),
        )
    }
}
