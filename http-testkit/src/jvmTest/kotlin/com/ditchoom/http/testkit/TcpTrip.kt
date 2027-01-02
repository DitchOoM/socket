@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.testkit.RecordingSource
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ConnectAnswer
import com.ditchoom.tcp.ConnectionEnd
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.AppReplayFailed
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.TcpPeer
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testkit.net.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The app of a TCP recording, which holds how much it sent and when, not what: it connects, sends as many bytes and ends its direction
 * where the recorded app did, after as many bytes read. [differences] says where it was given other bytes, or another end.
 */
internal class TcpTrip(
    private val file: ReadBack.Replayable,
) {
    val differences = ArrayList<String>()

    suspend fun TestScope.playAll(source: RecordingSource) {
        val connections =
            (0 until file.connections.size).map { i ->
                val connection = file.connections[i]
                connection.origin to TcpRecordings.stepsOf(file.recorder.recording(), connection.session)
            }
        val first = connections.flatMap { it.second }.minOfOrNull { it.at.raw } ?: return
        replayApp(source, TcpPeer.Default.withOrigin(HOST, PORT), realBytes = RealBytes.Allow) {
            coroutineScope {
                for ((number, connection) in connections.withIndex()) {
                    val (origin, steps) = connection
                    if (steps.firstOrNull().let { it !is TcpStep.ConnectAnswered || it.answer != ConnectAnswer.Connected }) continue
                    launch {
                        delay((steps.first().at.raw - first).nanoseconds)
                        connection(number, origin, steps)
                    }
                }
            }
        }
    }

    private suspend fun AppReplay.connection(
        number: Int,
        origin: Origin,
        steps: List<TcpStep>,
    ) {
        val dial =
            when (origin) {
                is Origin.At -> Dial(origin.address.substringBeforeLast(':'), origin.address.substringAfterLast(':').toInt())
                Origin.Unknown -> Dial(HOST, PORT)
            }
        val socket =
            net.connect(dial, ClientTls.Plaintext, config = config).fold({ it }, {
                differences += "connection $number is not made: $it"
                return
            })
        coroutineScope { Connection(number, socket).follow(this, steps) }
        socket.abort()
    }

    private inner class Connection(
        private val number: Int,
        private val socket: TcpConnection,
    ) {
        private val read = MutableStateFlow(0L)
        private val over = MutableStateFlow(false)
        private val given = ByteArrayOutputStream()

        suspend fun follow(
            scope: CoroutineScope,
            steps: List<TcpStep>,
        ) {
            val recorded = ByteArrayOutputStream()
            var since = steps.first().at.raw
            lateinit var end: End
            val reading =
                scope.launch {
                    end =
                        socket.readEach {
                            val size = remaining
                            repeat(size) { given.write(readByte().toInt()) }
                            read.value += size
                        }
                    over.value = true
                }
            for (step in steps) {
                if (!readsAsFarAs(recorded.size())) break
                when (step) {
                    is TcpStep.ConnectAnswered -> Unit
                    is TcpStep.BytesRead -> {
                        val part = BufferFactory.managed().allocate(step.size.bytes)
                        step.writeTo(part)
                        part.resetForRead()
                        repeat(step.size) { recorded.write(part.readByte().toInt()) }
                    }
                    is TcpStep.BytesWritten -> {
                        delay((step.at.raw - since).coerceAtLeast(0).nanoseconds)
                        send(step.size)
                    }
                    is TcpStep.OurDirectionEnded -> {
                        delay((step.at.raw - since).coerceAtLeast(0).nanoseconds)
                        val _ = socket.closeWrite()
                    }
                    is TcpStep.ConnectionEnded -> ended(step.end, reading::join) { end }
                }
                since = step.at.raw
            }
            if (readsAsFarAs(recorded.size()) && !given.toByteArray().contentEquals(recorded.toByteArray())) {
                differences += "connection $number read other bytes than recorded, ${given.size()} for ${recorded.size()}"
            }
            reading.cancel()
        }

        /** Waits for the peer's first [size] bytes, and says it when the connection was over before them. */
        private suspend fun readsAsFarAs(size: Int): Boolean {
            read.combine(over) { count, ended -> ended || count >= size }.first { it }
            if (read.value >= size) return true
            val short = "connection $number is over after ${read.value} bytes read, $size recorded"
            if (short !in differences) differences += short
            return false
        }

        private suspend fun ended(
            recorded: ConnectionEnd,
            over: suspend () -> Unit,
            end: () -> End,
        ) {
            val same: (End) -> Boolean =
                when (recorded) {
                    ConnectionEnd.PeerFinished -> { it -> it is End.PeerFinished }
                    ConnectionEnd.PeerReset -> { it -> it is End.PeerReset }
                    is ConnectionEnd.Lost -> { it -> it is End.Lost && it.why == recorded.why }
                    is ConnectionEnd.LostForGood -> { it -> it is End.Lost && it.why == recorded.why }
                    ConnectionEnd.WeClosed, ConnectionEnd.Other -> return
                }
            over()
            if (!same(end())) differences += "connection $number ended ${end()::class.simpleName}, not $recorded"
        }

        private suspend fun send(size: Long) {
            var left = size
            while (left > 0) {
                val part = minOf(left, PART.toLong()).toInt()
                val _ = socket.write { repeat(part) { writeByte(0) } }
                left -= part
            }
        }
    }

    private companion object {
        const val HOST = "trip.test"
        const val PORT = 443
        const val PART = 1 shl 16
    }
}

/** Plays [source], the file this trip was made of, and keeps what the peer missed among the differences. */
internal suspend fun TestScope.play(
    trip: TcpTrip,
    source: RecordingSource,
) {
    try {
        with(trip) { playAll(source) }
    } catch (e: AppReplayFailed) {
        trip.differences += e.problems.map { "$it" }
    }
}
