@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp.bogo

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindLoopback
import com.ditchoom.tcp.closeWriteIfPossible
import com.ditchoom.tcp.writeAll
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** One shim run as the daemon saw it: the runner's test name, the answer, and the first line the shim said. */
internal class ShimRecord(
    val test: String,
    val exit: Int,
    val said: String,
)

/**
 * The shim of [BogoShim] behind a plain TCP port: the runner's launcher (tcp/bogo/launcher) sends each test's flags (hex, one
 * line) and reads back the exit code and stderr. One process holds every run, so the JVM (or the native image) starts once.
 */
internal class BogoDaemon(
    private val shim: BogoShim,
) {
    private val records = ArrayList<ShimRecord>()
    private val lock = Mutex()

    suspend fun records(): List<ShimRecord> = lock.withLock { records.toList() }

    /** Serves until the returned job is cancelled; answers the port. */
    suspend fun start(scope: CoroutineScope): Pair<Int, Job> {
        val listener =
            TcpListener.bindLoopback(0, TransportConfig.Default).fold({ it }, { error("the shim daemon did not bind: $it") })
        val job =
            scope.launch(Dispatchers.Default) {
                try {
                    listener.serve { answer(this) }
                } finally {
                    listener.stopAccepting()
                }
            }
        return listener.port.number to job
    }

    private suspend fun answer(connection: TcpConnection) {
        val line = StringBuilder()
        while (!line.endsWith('\n')) {
            val chunk =
                connection.read(Deadline.Within(30.seconds)) { copy() }.fold({ it }, { return })
            val bytes = chunk.readByteArray(chunk.remaining())
            chunk.freeIfNeeded()
            bytes.forEach { line.append(it.toInt().toChar()) }
        }
        val args =
            line
                .toString()
                .trim()
                .split(' ')
                .filter { it.isNotEmpty() }
                .map(::unhex)
        val test = args.zipWithNext().firstOrNull { it.first == "-bogo-test-name" }?.second ?: "?"
        val answer =
            try {
                withTimeoutOrNull(RUN_LIMIT) { shim.run(args) } ?: ShimAnswer(HUNG, "the shim run did not end within $RUN_LIMIT\n")
            } catch (e: CancellationException) {
                throw e
            }
        lock.withLock {
            records +=
                ShimRecord(
                    test,
                    answer.exit,
                    answer.stderr
                        .lineSequence()
                        .firstOrNull()
                        .orEmpty(),
                )
        }
        val reply = "${answer.exit}\n${answer.stderr}".encodeToByteArray()
        connection.writeAll(BufferFactory.Default.wrap(reply))
        connection.closeWriteIfPossible()
    }

    private fun unhex(text: String): String =
        buildString {
            var i = 0
            while (i + 1 < text.length) {
                append(text.substring(i, i + 2).toInt(16).toChar())
                i += 2
            }
        }

    companion object {
        /** exit code the daemon answers when a run hangs: the runner's own timeout would otherwise end it with no word. */
        const val HUNG = 3
        val RUN_LIMIT = 30.seconds
    }
}
