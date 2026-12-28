@file:OptIn(com.ditchoom.io.InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.client.Frame
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.HoldsNothing
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

/** What the server of an https origin answers a dial with. */
internal sealed interface Server {
    object Http2 : Server

    object Http11 : Server

    class Refuses(
        val why: Failure,
    ) : Server
}

/**
 * A client over scripted servers: an https origin's handshake picks what [servers] says, each connection is a link the test plays the
 * server on, every connection is pumped inline and time is the [clock]'s. [held] holds every handshake until it is completed.
 */
internal class ClientRig(
    /** Where the facts of the client and its connections go. */
    private val watching: Watch = Watch.Off,
    override val memory: BufferFactory = BufferFactory.managed(),
    pause: (Int) -> Unit = Pool.NoPause,
    override val clock: VirtualClock = VirtualClock(),
    settings: (HttpSettings) -> HttpSettings = { it },
) : Dials {
    private val nets = LinkedHashMap<Origin, VirtualTransport>()
    val servers = HashMap<Origin, Server>()

    /** The protocols each handshake offered, in order. */
    val offers = ArrayList<List<ApplicationProtocol>>()
    var held: CompletableDeferred<Unit> = CompletableDeferred(Unit)

    /** The calendar on the wall: it goes with [clock], and on through a sleep of the device, and is set when someone sets it. */
    val wall = Wall(clock)
    override val calendar: Calendar = Calendar.Is(wall)
    val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
    val http = owner.httpClientOver(this, settings(HttpSettings.Default.withDispatcher(Dispatchers.Unconfined)), pause = pause)

    /** The coroutines of the client that are still running, from its owner down. */
    fun running(): Int =
        http.core.scope.coroutineContext[Job]!!
            .countActive()

    private fun Job.countActive(): Int = children.sumOf { (if (it.isActive) 1 else 0) + it.countActive() }

    fun net(origin: Origin): VirtualTransport = nets.getOrPut(origin) { VirtualTransport(clock, LinkInfo.ByteStream, 1 shl 20, memory) }

    override fun watch(): Watch = watching

    override fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher = own

    override fun learns(origin: Origin): Learns =
        when (origin) {
            is Origin.Http -> Learns.ByAssumption
            is Origin.Https ->
                Learns.ByHandshake { offer ->
                    offers.add(offer)
                    held.await()
                    when (val server = servers[origin] ?: Server.Http2) {
                        Server.Http2 -> Picked.Http2(net(origin), HoldsNothing)
                        Server.Http11 -> Picked.Http11(net(origin), HoldsNothing)
                        is Server.Refuses -> Picked.Failed(server.why)
                    }
                }
        }

    override fun known(
        origin: Origin,
        offer: ApplicationProtocol,
    ): Transport = net(origin)

    /** The oldest dial to [origin] comes up: the test is its server. */
    fun link(
        origin: Origin,
        room: Int = Int.MAX_VALUE,
    ): MachineHarness = net(origin).open(room)

    /** As [link], an HTTP/2 server that said hello. */
    fun peer(
        origin: Origin,
        vararg settings: Pair<Int, Long>,
    ): Http2Peer = Http2Peer(link(origin)).also { it.hello(*settings) }

    /** The client's immediate end. A scripted dial nobody opened cannot be cancelled, so it comes up first. */
    suspend fun cut(): ShutdownReport {
        for (net in nets.values) while (net.waiting > 0) net.open().let { }
        return http.shutdown(Shutdown.Immediate)
    }

    companion object {
        val A = Origin.Https("a.test")
        val B = Origin.Https("b.test")
        val PLAIN = Origin.Http("plain.test")
    }
}

/** A calendar over [clock] that the test moves alone: the device slept, or its date was set. */
internal class Wall(
    private val clock: VirtualClock,
) : kotlin.time.Clock {
    private var apart = Duration.ZERO

    override fun now(): Instant = Instant.fromEpochSeconds(1_800_000_000) + clock.now().raw.nanoseconds + apart

    fun moves(by: Duration) {
        apart += by
    }
}

/** An HTTP/2 server of [origin] that said hello, and the calls that waited for it sent. */
internal fun TestScope.peer(
    rig: ClientRig,
    origin: Origin,
    vararg settings: Pair<Int, Long>,
): Http2Peer = rig.peer(origin, *settings).also { runCurrent() }

/** The time of [rig]'s clock passes, and what waits for it runs. */
internal fun TestScope.pass(
    rig: ClientRig,
    time: Duration,
) {
    rig.clock.advance(time.inWholeNanoseconds)
    runCurrent()
}

internal fun <T> HttpResult<T>.success(): T = assertIs<HttpResult.Success<T>>(this, "$this").value

/** The frames of [type] the client wrote since the last look. */
internal fun Http2Peer.wrote(type: Int): List<Frame> = frames().filter { it.type == type }
