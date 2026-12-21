@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp.internal.seat.tape

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.Ops
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.internal.seat.ChunkSource
import com.ditchoom.tcp.internal.seat.NioSeatChannel
import com.ditchoom.tcp.internal.seat.SeatChannel
import com.ditchoom.tcp.internal.seat.TcpSeat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.coroutines.CoroutineContext

/** Read buffers of a fixed size, from the default factory (a JVM buffer, which the NIO channel reads into). */
internal class TapeChunks : ChunkSource {
    override fun take(): PlatformBuffer = BufferFactory.Default.allocate(CHUNK.bytes)

    companion object {
        const val CHUNK = 1024
    }
}

/** A dispatcher whose tasks run only when the pump runs them, on the pump's thread, so a run has one thread and one order. */
internal class TapeDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        synchronized(queue) { queue.addLast(block) }
    }

    /** Runs every task queued, and those they queue; how many ran. */
    fun runAll(): Int {
        var ran = 0
        while (true) {
            val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return ran
            next.run()
            ran++
        }
    }
}

/**
 * A seat over [channel] on a loop that is never started, with one thread running everything: the app's coroutines, the seat's tasks
 * ([ChannelLoop.port] work) and the poller's turns, which this rig makes by hand ([SeatRig.ready]). Which of them runs when is the
 * pump's order, so a run's calls to the channel have one order.
 */
internal class SeatRig(
    channel: SeatChannel,
    scenario: SeatScenario,
    trace: (AppStep) -> Unit,
) {
    private val loop = ChannelLoop("seat-tape")
    private val dispatcher = TapeDispatcher()
    private val scope = CoroutineScope(dispatcher)
    val seat = TcpSeat(channel, loop, TapeChunks())
    private val app: Deferred<Unit> = scope.async { scenario.app(AppSide(seat, trace), this) }

    /** Runs the app's coroutines and the seat's tasks until neither has anything left; whether the app is done. */
    fun settle(): Boolean {
        while (dispatcher.runAll() + loop.port.runWork() > 0) Unit
        return app.isCompleted
    }

    /** The poller's turn: the socket is ready for [ops] ([Ops] bits). */
    fun ready(ops: Int) = seat.ready(ops)

    /** The app's own failure, if it threw one the scenario did not expect. */
    fun appFailure(): Throwable? = if (app.isCompleted) app.getCompletionExceptionOrNull() else null
}

/** A live run: the seat over a real loopback socket, telling a [SeatTapeFile.Sink] what its channel did and what the app saw. */
@OptIn(ExperimentalSansIoApi::class)
internal object LiveRun {
    private const val WAIT_MILLIS = 10_000L

    /** The run waits for something that never comes: [message] says what it waited for. */
    class Stuck(
        message: String,
    ) : IllegalStateException(message)

    fun run(
        scenario: SeatScenario,
        sink: SeatTapeFile.Sink,
    ) {
        val listener = ServerSocketChannel.open()
        scenario.peerTune(listener)
        listener.bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open()
        scenario.tune(client)
        client.connect(listener.localAddress)
        val peerSocket = listener.accept()
        client.configureBlocking(false)
        peerSocket.configureBlocking(false)
        try {
            val gate = ReadyGate()
            val rig =
                SeatRig(RecordingSeatChannel(NioSeatChannel(client), sink.seat, gate), scenario) { step ->
                    if (step.bytes.isEmpty()) sink.app.tell(step.event, step.a) else sink.app.tell(step.event, wrap(step.bytes), step.a)
                }
            val script = scenario.peer(LivePeer(peerSocket))
            var acted = false
            // The peer's own socket becoming readable (the seat's end or bytes arriving) is a signal for the peer's next turn too.
            var peerWoke = false
            var peerQuiet = false
            while (!rig.settle()) {
                // A peer's action is followed by the kernel's turn, so what it did is seen before it does the next.
                if (!acted) {
                    when (script.onIdle()) {
                        Peered.Silent -> {
                            peerQuiet = false
                            continue
                        }
                        Peered.Visible -> {
                            acted = true
                            peerQuiet = false
                            continue
                        }
                        // A turn the peer's own socket woke it for, which did nothing: it is not woken by that socket again until the seat moves.
                        Peered.Nothing -> peerQuiet = peerWoke
                    }
                }
                acted = false
                peerWoke = false
                val want = (if (gate.readWaits) Ops.READ else 0) or (if (gate.writeWaits) Ops.WRITE else 0)
                if (!client.isOpen) throw Stuck("${scenario.name}: the seat's socket is closed and the app is not done")
                if (want == 0 &&
                    (peerQuiet || !peerSocket.isOpen)
                ) {
                    throw Stuck("${scenario.name}: the seat waits for no readiness and the app is not done")
                }
                val (ready, peerReady) = awaitKernel(client, want, if (peerQuiet || !peerSocket.isOpen) null else peerSocket)
                if (ready == 0) {
                    if (!peerReady) throw Stuck("${scenario.name}: nothing came: the seat waits for $want")
                    peerWoke = true
                    continue
                }
                peerQuiet = false
                sink.seat.tell("ready", ready.toLong())
                rig.ready(ready)
            }
            rig.appFailure()?.let { throw it }
        } finally {
            client.close()
            peerSocket.close()
            listener.close()
        }
    }

    private fun wrap(bytes: ByteArray): com.ditchoom.buffer.ReadBuffer {
        val out = BufferFactory.Default.allocate(bytes.size.bytes)
        for (b in bytes) out.writeByte(b)
        out.resetForRead()
        return out
    }

    /** What the kernel says is ready of [want] ([Ops] bits) and whether [peer] is readable: a selector's signal, with a bound only so a hang ends. */
    private fun awaitKernel(
        client: SocketChannel,
        want: Int,
        peer: SocketChannel?,
    ): Pair<Int, Boolean> =
        Selector.open().use { selector ->
            val key = if (want != 0) client.register(selector, want) else null
            val peerKey = peer?.register(selector, SelectionKey.OP_READ)
            if (selector.select(WAIT_MILLIS) == 0) {
                0 to false
            } else {
                (key?.readyOps() ?: 0) to (peerKey?.isReadable ?: false)
            }
        }
}

/** What a replay found wrong, each in words; none when the seat did with the tape what it did when the tape was made. */
internal class ReplayResult(
    val problems: List<String>,
) {
    val clean: Boolean get() = problems.isEmpty()
}

/** A replay: the same app over a [ScriptedSeatChannel], the poller's turns played from the tape. */
internal object ReplayRun {
    /** [engine] sees the channel between the seat and the tape (a broken engine goes here; the default is the seat as it is). */
    fun run(
        tape: SeatTape,
        scenario: SeatScenario,
        engine: (SeatChannel) -> SeatChannel = { it },
    ): ReplayResult {
        val dummy = SocketChannel.open().also { it.configureBlocking(false) }
        try {
            val scripted = ScriptedSeatChannel(tape.seat, dummy)
            val saw = ArrayList<AppStep>()
            val rig = SeatRig(engine(scripted), scenario) { saw += it }
            var stuck: String? = null
            while (!rig.settle()) {
                val ops = scripted.takeReady()
                if (ops == null) {
                    stuck = "the seat waits and the tape's next step is ${scripted.next() ?: "none (the tape ended)"}"
                    break
                }
                rig.ready(ops)
            }
            val problems = ArrayList<String>()
            stuck?.let { problems += it }
            scripted.divergence?.let { problems += it }
            rig.appFailure()?.let { problems += "the app failed: $it" }
            if (stuck == null &&
                scripted.left().isNotEmpty()
            ) {
                problems += "the seat stopped short: the tape still had ${scripted.left().first()}"
            }
            if (saw.size != tape.app.size || saw.indices.any { !saw[it].same(tape.app[it]) }) {
                problems += "the app saw $saw where the tape had ${tape.app}"
            }
            return ReplayResult(problems)
        } finally {
            dummy.close()
        }
    }
}
