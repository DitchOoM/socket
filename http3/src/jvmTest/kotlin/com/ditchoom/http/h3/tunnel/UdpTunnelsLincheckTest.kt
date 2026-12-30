package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.HttpDatagramRoute
import com.ditchoom.http.h3.HttpDatagramRoutes
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.webtransport.DatagramHandoff
import com.ditchoom.transport.TransportConfig
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * What the tunnels of a proxy share, met by several connections at once: no order lets more in than a limit, loses a place that was given
 * back, lets more through than a rate, or leaves whoever closes a connection waiting for tunnels that are gone.
 *
 * [CountsThenEntersModel] is the control: a ledger that is asked how many there are and entered afterwards. It must fail.
 */
class UdpTunnelsLincheckTest {
    @Test
    fun aLedgerNeverLetsInMoreThanItsLimit() = options().check(LedgerModel::class.java)

    @Test
    fun aLedgerAskedFirstAndEnteredThenWould() {
        assertFailsWith<LincheckAssertionError> { options().check(CountsThenEntersModel::class.java) }
    }

    @Test
    fun aRateLetsThroughWhatItMay() = options().check(RateModel::class.java)

    @Test
    fun theDoorTellsWhoeverClosedIt() = options().check(DoorModel::class.java)

    @Test
    fun aRouteComesAndGoesBesideAnother() = options().check(RoutesModel::class.java)

    private fun options() =
        ModelCheckingOptions()
            // Each model has three calls, each once, one to a thread: every scenario is those three.
            .iterations(3)
            .invocationsPerIteration(1_000)
            .threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
}

private val LIMITS =
    UdpTunnelLimits.Default
        .withClient(UdpTunnelShare(2, UdpTunnelRate.Unlimited))
        .withProxy(UdpTunnelShare(3, UdpTunnelRate.Unlimited))

private val ONE = TunnelClient.of(IpAddress("203.0.113.1"))
private val TWO = TunnelClient.of(IpAddress("203.0.113.2"))

/** One place of each client is taken; both ask for another at once while the first one of [ONE] is left, long after it was taken. */
internal open class LedgerModel {
    private val ledger = TunnelLedger(LIMITS)
    private val connection = TunnelRateGate(UdpTunnelRate.Unlimited)
    private val first = ledger.place(ONE)
    private val inside = AtomicInteger(2)
    private val most = AtomicInteger(2)

    init {
        ledger.place(TWO)
    }

    private fun TunnelLedger.place(client: TunnelClient): TunnelLedger.Place =
        (enter(client, connection, 1, 0) as TunnelLedger.Entry.Entered).place

    protected open fun enters(client: TunnelClient): Boolean = ledger.enter(client, connection, 1, LATER) is TunnelLedger.Entry.Entered

    private fun asks(client: TunnelClient) {
        if (enters(client)) most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
    }

    @Operation(runOnce = true)
    fun oneAsks() = asks(ONE)

    @Operation(runOnce = true)
    fun twoAsks() = asks(TWO)

    protected open fun leaves() = ledger.leave(first, LATER)

    @Operation(runOnce = true)
    fun oneLeaves() {
        inside.decrementAndGet()
        leaves()
    }

    @Validate
    fun neverOverTheLimitAndNothingLost() {
        check(most.get() <= 3) { "${most.get()} at once" }
        // Every place that is free can be taken again, and not one more.
        val free = 3 - inside.get()
        val more = listOf(ONE, TWO, ONE, TWO).count { enters(it) }
        check(more == free) { "$more places where $free are free" }
        sharedByThoseInside()
    }

    /** The rate is even among the three that are in now, whichever way they came and went. */
    protected open fun sharedByThoseInside() = check(connection.sharers == 3L) { "shared by ${connection.sharers}" }

    private companion object {
        const val LATER = 5_000_000_000L
    }
}

/** The control: it looks, and enters afterwards whatever happened since. */
internal class CountsThenEntersModel : LedgerModel() {
    private val open = AtomicInteger(2)

    override fun enters(client: TunnelClient): Boolean {
        if (open.get() >= 3) return false
        open.incrementAndGet()
        return true
    }

    override fun leaves() {
        open.decrementAndGet()
    }

    override fun sharedByThoseInside() = Unit
}

/** Three datagrams at the same moment at a rate that lets two through. */
internal class RateModel {
    private val gate = TunnelRateGate(UdpTunnelRate.PerSecond.of(20, 1_000_000.bytes))
    private val went = AtomicInteger()

    private fun asks() {
        if (gate.ask(1, 1_000) == RateAnswer.Goes) went.incrementAndGet()
    }

    @Operation(runOnce = true)
    fun first() = asks()

    @Operation(runOnce = true)
    fun second() = asks()

    @Operation(runOnce = true)
    fun third() = asks()

    @Validate
    fun twoWent() {
        repeat(3) { asks() }
        check(went.get() == 2) { "${went.get()} went" }
    }
}

/** A tunnel leaves and another comes while the connection closes. */
internal class DoorModel {
    private val tunnels = UdpTunnels()
    private val first = (tunnels.enter(9) as TunnelEntry.Entered).place
    private val asked = AtomicInteger()
    private val told = AtomicInteger()

    @Operation(runOnce = true)
    fun leaves() = tunnels.leave(first)

    @Operation(runOnce = true)
    fun comesAndGoes() {
        when (val entry = tunnels.enter(9)) {
            is TunnelEntry.Entered -> tunnels.leave(entry.place)
            TunnelEntry.Closing, TunnelEntry.Full -> Unit
        }
    }

    @Operation(runOnce = true)
    fun closes() {
        asked.incrementAndGet()
        val ending: suspend () -> Unit = { tunnels.endAll() }
        ending.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    told.incrementAndGet()
                }
            },
        )
    }

    @Validate
    fun whoeverClosedIsTold() {
        tunnels.leave(first)
        check(tunnels.size == 0) { "left behind: ${tunnels.size}" }
        check(told.get() == asked.get()) { "nobody told the close that no tunnel is left" }
    }
}

/** A stream's route begins and another's ends. */
internal class RoutesModel {
    private val routes = HttpDatagramRoutes(QuicLink(FakeQuicConnection(), TransportConfig.Default))
    private val old = route(0)
    private val new = route(4)

    init {
        routes.add(old)
        routes.add(route(8))
    }

    private fun route(id: Long) = HttpDatagramRoute(id) { DatagramHandoff.Delivered }

    @Operation(runOnce = true)
    fun oneEnds() = routes.remove(old)

    @Operation(runOnce = true)
    fun oneBegins() = routes.add(new)

    @Operation(runOnce = true)
    fun counted() = routes.size.let { }

    @Validate
    fun whatIsLeft() {
        routes.remove(old)
        routes.remove(new)
        check(routes.size == 1) { "${routes.size} routes left" }
        routes.add(new)
        routes.add(old)
    }
}
