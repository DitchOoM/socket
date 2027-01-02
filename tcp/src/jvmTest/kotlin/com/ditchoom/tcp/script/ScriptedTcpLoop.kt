@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.script

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.LookClock
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.loop.DeadlineFired
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.testkit.script.Conduct
import com.ditchoom.io.loop.testkit.script.PeerBytes
import com.ditchoom.io.loop.testkit.script.ScriptedChannelLoop
import com.ditchoom.io.loop.testkit.script.ScriptedLoop
import com.ditchoom.io.loop.testkit.script.ScriptedSocket
import com.ditchoom.io.loop.testkit.script.ScriptedSocketChannel
import com.ditchoom.io.loop.testkit.script.ScriptedSystem
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.TcpReceiving
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.tcp.internal.seat.SeatTcpConnection
import com.ditchoom.tcp.internal.seat.TcpSeat
import com.ditchoom.tcp.leakedConfig
import com.ditchoom.tcp.receiveFrames
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

/** Where the code of a scripted connection runs. */
internal enum class RunsOn {
    /** A coroutine that reads and writes, on the application's one thread. */
    ItsCaller,

    /** `receiveFrames`: on the loop, in the pass that read the bytes. */
    TheLoop,
}

/** The connection as an accept makes it, over a channel and a loop of the script's. */
internal class ScriptedTcpConnection(
    val channel: ScriptedSocketChannel,
    on: ScriptedChannelLoop,
    config: TcpConfig,
) : SeatTcpConnection(config) {
    init {
        seated(TcpSeat(channel, on.loop, chunks = plainChunks()))
    }

    val itsSeat: TcpSeat get() = linkSeat
    val itsReads: TcpReads get() = scopedReads as TcpReads
}

/** TCP's loop on the JVM over a script: the production loop, poller, seat and connection; the selector and the channels are the script's. */
internal class ScriptedTcpLoop(
    private val runsOn: RunsOn,
    looks: LookClock = LookClock.Process,
) : ScriptedLoop {
    /** A millisecond a call: NIO's selector waits whole ones, and with less a timer beside a flood would be late by that and not by the flood. */
    override val system = ScriptedSystem(nanosACall = 1_000_000L)
    val on = ScriptedChannelLoop(system, looks = looks)
    private val callers = CoroutineScope(on.callers)
    private val connections = mutableListOf<ScriptedTcpConnection>()
    private val messages = TickCodec(WireSize.exact(ScriptedLoop.MESSAGE.bytes), DecodeCost.Parse)

    /** What a connection that only takes is sent: frames so large that decoding them is not the work of the test. */
    private val bulk = TickCodec(WireSize.exact(BULK_FRAME.bytes), DecodeCost.Parse)

    private fun codecOf(conduct: Conduct) = if (conduct == Conduct.Takes) bulk else messages

    private val answer =
        Tick().also {
            it.id = 1
            it.payload = ScriptedLoop.MESSAGE.toInt() - TickCodec.HEADER
        }

    /** The connections' clock stands still: how long a callback took is no part of the script. */
    val config = leakedConfig().withClocks(TestCoroutineScheduler().virtualClocks())

    fun connect(
        config: TransportConfig = this.config,
        frame: Long = ScriptedLoop.MESSAGE,
    ): ScriptedTcpConnection {
        val channel = on.channel()
        channel.socket.peerBytes = PeerBytes.frames(frame.toInt())
        return ScriptedTcpConnection(channel, on, TcpConfig.client(config)).also { connections += it }
    }

    override fun connection(conduct: Conduct): ScriptedSocket {
        val connection =
            connect(
                if (conduct == Conduct.AnswersAndSetsATimer) config.withReadPolicy(AN_HOUR) else config,
                if (conduct == Conduct.Takes) BULK_FRAME else ScriptedLoop.MESSAGE,
            )
        when (runsOn) {
            RunsOn.ItsCaller -> callers.launch(start = CoroutineStart.UNDISPATCHED) { converse(connection, conduct) }
            RunsOn.TheLoop -> receive(connection, conduct)
        }
        return connection.channel.socket
    }

    private suspend fun converse(
        connection: ScriptedTcpConnection,
        conduct: Conduct,
    ) {
        val codec = codecOf(conduct)
        while (true) {
            connection.read(codec) { _: Tick -> }.getOrElse { return }
            // Queued: the answers to a flood leave together, once the loop's turn is over.
            if (conduct != Conduct.Takes) connection.queue(answer, codec).getOrElse { return }
        }
    }

    private fun receive(
        connection: ScriptedTcpConnection,
        conduct: Conduct,
    ) {
        val timer = on.loop.port.rearmable(DeadlineFired { })
        val codec = codecOf(conduct)
        val receiving =
            connection.asTestConnection().receiveFrames(codec) { _: Tick, reply ->
                if (conduct == Conduct.AnswersAndSetsATimer) {
                    on.loop.port.arm(timer, Nanos(on.loop.now().value + 1.hours.inWholeNanoseconds))
                }
                if (conduct != Conduct.Takes) reply.trySend(answer, codec)
            }
        assertEquals(TcpReceiving.Receiving, receiving)
    }

    override fun post(work: () -> Unit) =
        on.loop.submit(
            object : LoopTask() {
                override fun run(loop: com.ditchoom.io.loop.ChannelLoop) = work()

                override fun gone(end: LoopStopped) = Unit
            },
        )

    override fun after(
        nanos: Long,
        fired: () -> Unit,
    ) {
        val _ = on.loop.port.arm(Nanos(on.loop.now().value + nanos), Runnable { fired() })
    }

    /** The script, and then the end of what it opened: a connection keeps what it read until it is closed, and a caller until it runs again. */
    override fun run() {
        try {
            on.run()
        } finally {
            connections.forEach { it.abort() }
            while (on.callers.hasSteps) on.callers.runOne()
        }
    }

    private companion object {
        const val BULK_FRAME = 4096L
        val AN_HOUR =
            com.ditchoom.io.Deadline
                .Within(1.hours)
    }
}
