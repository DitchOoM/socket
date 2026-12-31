@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)
@file:MustUseReturnValues

package com.ditchoom.tcp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.MonotonicClock
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ConnectionInvalid
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LayerLane
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Where
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The operating system's sockets, as a [SocketNetwork]: what a [RecordingNetwork] records when it is made over nothing else. */
internal object OsNetwork : SocketNetwork {
    /** [networksHere] tells of none to choose from, so [route] is always the system's own. */
    override fun allocateClient(
        config: TcpConfig,
        route: DialRoute,
    ): TcpClientConnection = TcpConnection.allocate(config, route.binding)

    override fun allocateServer(config: TcpConfig): PlatformTcpListener = PlatformTcpListener.allocate(config)
}

/**
 * A network whose connections tell what they did to a recording: each dial's answer, every chunk the socket read (the bytes, kept
 * as real data), every send's size, our half close and how the connection ended. The recording is replayed by `:testkit`'s
 * `TcpPeer`, which plays the other end of each recorded connection. Over TLS it records above the TLS: plaintext, no keys.
 *
 * It wraps the sockets of another network (the operating system's, or a test's `FakeNetwork`): the sockets are that network's own, one
 * delegating wrapper per client socket that tells the recording at the places every engine shares, so there is no second copy
 * of any engine. A connection nobody records costs nothing: no wrapper exists, and the shared read path makes one call that does nothing.
 *
 * ```kotlin skip="the steps of a recording in short, not one program"
 * val recorder = Recorder<FromStart>(8.MiB, WhenFull.Stop)
 * val net = RecordingNetwork.of(recorder)
 * val answer = net.connect(Dial("example.com", 7000)).orReturn { return it }      // the app's own connect, on the recording network
 * ...
 * val file = recorder.recording().encode(BufferFactory.Default, net.connections(), Began.At(startedAtMillis))
 * ```
 *
 * Both ends are recorded. A server bound through it is the wrapped network's own listener, and each connection it accepts is told to
 * the same recording under its own session (`tcp-accepted-N`, protocol [TcpWire.ACCEPTED_PROTOCOL]): the bytes it read, the sizes it
 * wrote and how it ended, so a test's replay file holds both directions. The accepted side is not played back (a peer plays the
 * dialled ends): it is there to read. Nothing is told for a connection nobody records.
 */
public class RecordingNetwork private constructor(
    private val network: SocketNetwork,
    private val on: Replaying.On,
    private val book: Book,
) : SocketNetwork {
    /** The connections dialled through this network so far, in order, each with the address it went to: what `encode` of its recording needs. */
    public fun connections(): Connections = Connections.of(book.listed.load())

    /** This network copying the bytes it records into [memory] (the default is heap memory, which needs no giving back); what it recorded so far stays. */
    @RecordsRealBytes
    public fun withMemory(memory: BufferFactory): RecordingNetwork =
        RecordingNetwork(network, Replaying.of(on.recorder, on.clock, memory) as Replaying.On, book)

    override fun networksHere(): NetworksHere = network.networksHere()

    override fun stands(
        route: DialRoute.Over,
        around: AroundVpn,
    ): NetworkStands = network.stands(route, around)

    override suspend fun changed(
        route: DialRoute.Over,
        around: AroundVpn,
        than: NetworkStands,
    ): NetworkStands = network.changed(route, around, than)

    override fun allocateClient(
        config: TcpConfig,
        route: DialRoute,
    ): TcpClientConnection {
        val session = Where.Session("tcp-${book.numbers.fetchAndAdd(1)}")
        val recording = ClientRecording(session, on.lane(session, TcpWire.LAYER), book)
        val client = network.allocateClient(config, route)
        if (client is RecordableClient) {
            client.recordInto(recording)
            return client
        }
        return RecordedClient(client, recording)
    }

    override fun allocateServer(config: TcpConfig): PlatformTcpListener = RecordedListener(network.allocateServer(config), on, book)

    override fun disclosure(chosen: Disclosure): Disclosure = network.disclosure(chosen)

    override fun time(): NetworkTime = network.time()

    internal class Book {
        val numbers = AtomicInt(1)
        val accepted = AtomicInt(1)
        val listed = AtomicReference<List<RecordedConnection>>(emptyList())

        fun add(connection: RecordedConnection) {
            while (true) {
                val was = listed.load()
                if (listed.compareAndSet(was, was + connection)) return
            }
        }
    }

    public companion object {
        /**
         * A network that records the connections of the operating system into [recorder]. The recorder keeps real bytes, so the
         * compiler asks for the opt-in where one is made.
         */
        @RecordsRealBytes
        public fun of(recorder: Recorder<out Replayable>): RecordingNetwork = over(OsNetwork, recorder)

        /**
         * A network that records the connections [network] makes (a test's `FakeNetwork`, or a transport of its own) into [recorder], read on
         * the clock [network] runs on: the test's virtual time on a simulated one, the process's otherwise.
         */
        @RecordsRealBytes
        public fun over(
            network: SocketNetwork,
            recorder: Recorder<out Replayable>,
        ): RecordingNetwork =
            RecordingNetwork(network, Replaying.of(recorder, clockOf(network.time()), BufferFactory.managed()) as Replaying.On, Book())

        /** The clock the recording's times are read from: the network's own when it is simulated, else the process's. */
        private fun clockOf(
            time: NetworkTime,
            process: Clock = MonotonicClock,
        ): Clock =
            when (time) {
                NetworkTime.Process -> process
                is NetworkTime.Simulated -> time.clocks.monotonic
            }
    }
}

/**
 * What one dialled connection tells its recording: the dial and its answer, the read tap once the socket is open, and our half close.
 * A socket that is [RecordableClient] is told to it by the network and calls it from its own `open` and `closeWrite`, so the test is
 * handed the very object its network made; any other socket (the operating system's) is wrapped in a delegating [RecordedClient].
 */
@InternalSocketApi
public class ClientRecording internal constructor(
    private val session: Where.Session,
    private val lane: LayerLane,
    private val book: RecordingNetwork.Book,
) {
    /** Runs [dial] (the socket's own open of [to]) and tells how it was answered; once open, taps the reads of [socket]. */
    public suspend fun open(
        socket: TcpClientConnection,
        to: Dial,
        dial: suspend () -> Unit,
    ) {
        book.add(RecordedConnection(session, TcpWire.PROTOCOL, originOf(to)))
        try {
            dial()
        } catch (e: Throwable) {
            lane.tell(TcpWire.CONNECT, answerOf(e).code)
            throw e
        }
        lane.tell(TcpWire.CONNECT, ConnectAnswer.Connected.code)
        when (val reads = socket.scopedReads) {
            is TcpReads -> reads.recordTo(lane)
            else -> Unit // an engine that builds no TcpReads has no tap to install; its connection is recorded without bytes
        }
    }

    /** Runs [close] (the socket's own half close) and tells the FIN when it succeeded. */
    public suspend fun <F : CloseWriteFailed> closeWrite(close: suspend () -> Outcome<Unit, F>): Outcome<Unit, F> {
        val answer = close()
        answer.fold({ lane.tell(TcpWire.FIN) }, { })
        return answer
    }
}

/**
 * A client socket that records itself: [RecordingNetwork] hands it its [ClientRecording] right after the network made it, and the socket
 * tells it from its own `open` and `closeWrite`. Until then (and for a connection nobody records) it holds nothing and does nothing.
 */
@InternalSocketApi
public interface RecordableClient {
    public fun recordInto(recording: ClientRecording)
}

/** A client socket of the wrapped network that tells its recording how its dial was answered and when we ended our direction. */
private class RecordedClient(
    private val socket: TcpClientConnection,
    private val recording: ClientRecording,
) : TcpClientConnection by socket {
    override suspend fun open(to: Dial) = recording.open(socket, to) { socket.open(to) }

    override suspend fun closeWrite(): Outcome<Unit, CloseWriteFailed> = recording.closeWrite { socket.closeWrite() }
}

/**
 * A server of the wrapped network that tells its recording each connection it accepts: the connection is listed, and its reads, its
 * sends' sizes and its end go to a lane of their own. The accepted sockets are the wrapped network's own; only their tap is set.
 */
private class RecordedListener(
    private val listener: PlatformTcpListener,
    private val on: Replaying.On,
    private val book: RecordingNetwork.Book,
) : PlatformTcpListener by listener {
    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> =
        listener.bind(at, backlog).map { accepted ->
            val session = Where.Session("tcp-accepted-${book.accepted.fetchAndAdd(1)}")
            book.add(RecordedConnection(session, TcpWire.ACCEPTED_PROTOCOL, Origin.Unknown))
            when (val reads = accepted.scopedReads) {
                is TcpReads -> reads.recordTo(on.lane(session, TcpWire.LAYER))
                else -> Unit // an engine that builds no TcpReads has no tap; its accepted connection is listed without bytes
            }
            accepted
        }
}

/** Where [to] went, as a connection line of a file says it; unknown for an address too long for the line. */
private fun originOf(to: Dial): Origin =
    try {
        Origin.At("${to.identity.certificateHost}:${to.primaryPort.number}")
    } catch (e: ConnectionInvalid) {
        Origin.Unknown
    }

/** How a recording names the dial that threw [e]. A cancellation is the connect timeout running out. */
private fun answerOf(e: Throwable): ConnectAnswer =
    when {
        e is CancellationException -> ConnectAnswer.NoAnswer
        e is TransportException ->
            when (e.failure) {
                is TransportFailure.Connect.Refused -> ConnectAnswer.Refused
                is TransportFailure.Timeout.Connect -> ConnectAnswer.NoAnswer
                is TransportFailure.UnknownHost -> ConnectAnswer.UnknownHost
                else -> ConnectAnswer.OtherFailure
            }
        else -> ConnectAnswer.OtherFailure
    }
