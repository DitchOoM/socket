package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.InternetAccess
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.NetworkMonitorSource
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicSessionStore
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.core.conn.FlightSize
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceSink
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client's route as a test moves it: the network monitor its feed reads and the address its route leaves from. Each
 * [move] puts the route on the wildcard (a socket bound there and connected to a loopback peer is another endpoint
 * every time) and switches the network, so the client opens a socket there, probes the path and migrates.
 */
internal class RouteMover {
    private val monitor = MovingMonitor()
    private var source: RouteSource = RouteSource.Resolved(LOOPBACK)
    private var moves = 0

    fun options(base: QuicOptions): QuicOptions =
        base.copy(
            networkMonitor = NetworkMonitorSource.Supplied(monitor),
            migration = MigrationPolicy.Automatic,
            sessionStore = QuicSessionStore.NotKept,
        )

    /** The route's source address, as the client's connect and its feed ask for it. */
    fun routeSource(): RouteSource = source

    /** The route moves to another address on another network. */
    fun move() {
        moves++
        source = RouteSource.Resolved(WILDCARD)
        monitor.state.value = if (moves % 2 == 1) AFTER else BEFORE
    }

    private class MovingMonitor : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(BEFORE)

        override fun close() = Unit
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val WILDCARD = "0.0.0.0"
        private val BEFORE: NetworkState =
            NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 518_801_772_557L), InternetAccess.Observed.Confirmed)
        private val AFTER: NetworkState =
            NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 523_096_739_853L), InternetAccess.Observed.Pending)
    }
}

/** A core client to [host]:[port] on the platform's own ride (a socket, or Network.framework on Apple), its route moved by [mover]. */
internal suspend fun connectMoving(
    mover: RouteMover,
    port: Int,
    options: QuicOptions = coreTestOptions,
    host: String = RouteMover.LOOPBACK,
    api: QuicheApi = platformQuicheApi(),
    factory: BufferFactory = BufferFactory.network(),
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it },
    flight: FlightSize = MOVE_FLIGHT,
): CoreClient =
    coreConnect(
        mismatch = MismatchResponse.Fail,
        host = host,
        port = port,
        serverName = "localhost",
        options = mover.options(options),
        factory = factory,
        api = api,
        deadline = ConnectDeadline.after(MOVE_WAIT),
        readPolicy = ReadPolicy.Bounded(MOVE_WAIT),
        writePolicy = WritePolicy.Bounded(MOVE_WAIT),
        wrapIo = wrapIo,
        routeSource = { mover.routeSource() },
        flight = flight,
    )

/**
 * A moving client's flight ring: [pathMarks] reads the marks from it, so it holds every record of a move made with a
 * stream's bytes in flight. A 256 KiB echo writes about 460 records, which push a move's marks out of [TEST_FLIGHT].
 */
internal val MOVE_FLIGHT = FlightSize(records = 4096)

/** The path marks of the client's flight recording, in order. */
internal suspend fun CoreClient.pathMarks(): List<String> {
    val marks = ArrayList<String>()
    connection.dumpFlight(TraceSink { if (it is TraceEvent.PathState) marks += it.phase })
    return marks
}

/** Waits for the client's [count]th migration; one that does not come, or a connection that ended, fails naming what it saw. */
internal suspend fun CoreClient.awaitMigrations(
    count: Int,
    within: Duration = MOVE_WAIT,
): List<String> {
    withTimeoutOrNull(within) {
        while (pathMarks().count { it == "Migrated" } < count && connection.end() is EdgeEnd.Open) delay(10.milliseconds)
    }
    val marks = pathMarks()
    assertTrue(
        marks.count { it == "Migrated" } >= count,
        "migration $count did not come: connection ${connection.end()}, path marks $marks",
    )
    return marks
}

internal val MOVE_WAIT = 10.seconds
