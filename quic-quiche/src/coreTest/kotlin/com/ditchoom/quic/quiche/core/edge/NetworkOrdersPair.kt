package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.StandbySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What kind of connect a [NetworkOrdersPair] runs its orders against. */
internal enum class PairConnect {
    Plain,

    /** A resumed one, whose 0-RTT data is on its way as the readings come. */
    EarlyData,

    /** To a server that forbids migration. */
    PeerForbidsMoves,

    /** By a client that holds an attached standby link from the start. */
    StandbyHeld,
}

/** The real client and server cores of a [VirtualPair], 30 ms apart, on the walk's device: one pair for each connect. */
internal class NetworkOrdersPair(
    private val kind: PairConnect,
) {
    fun connect(opened: Opened): Came {
        lateinit var came: Came
        val standby = ScriptedStandby().apply { attach() }
        VirtualPair.with(
            options =
                when (kind) {
                    PairConnect.Plain, PairConnect.PeerForbidsMoves -> scenarioOptions
                    PairConnect.EarlyData -> scenarioOptions
                    PairConnect.StandbyHeld -> STANDBY_OPTIONS
                },
            standby =
                when (kind) {
                    PairConnect.StandbyHeld -> standby.source
                    PairConnect.Plain, PairConnect.EarlyData, PairConnect.PeerForbidsMoves -> StandbySource.None
                },
            serverOptions = { options ->
                when (kind) {
                    PairConnect.PeerForbidsMoves -> options.withMigration(MigrationPolicy.Forbidden)
                    PairConnect.EarlyData -> options.withEarlyData(ServerEarlyData.Accepted)
                    PairConnect.Plain, PairConnect.StandbyHeld -> options
                }
            },
            start =
                when (kind) {
                    PairConnect.EarlyData -> PairStart.Established
                    PairConnect.Plain, PairConnect.PeerForbidsMoves, PairConnect.StandbyHeld -> PairStart.Started
                },
            openedOn = opened.on,
            into = IntoVpn.OnceItAnswers,
        ) { pair ->
            try {
                if (kind == PairConnect.EarlyData) resume(pair, opened.on) else serveEchoes(pair)
                came = run(pair, opened)
            } finally {
                coroutineContext.cancelChildren()
            }
        }
        return came
    }

    /** A second connect of the pair's, with the ticket of the first, sends a request before its handshake is done. */
    private suspend fun CoroutineScope.resume(
        pair: VirtualPair,
        on: OpenedOn,
    ) {
        launch { runCatching { pair.accept() } }
        pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
        val issued = pair.client.connection.sessionTicket.value as QuicSessionTicketState.Issued
        val resumption = QuicResumption.ResumeWithEarlyData(issued.ticket) { openUni() }
        val options: QuicClientOptions = scenarioOptions.withResumption(resumption)
        val client = pair.reconnect(options, openedOn = on, into = IntoVpn.OnceItAnswers)
        serveEchoes(pair)
        launch { runCatching { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } } }
    }

    private suspend fun CoroutineScope.run(
        pair: VirtualPair,
        opened: Opened,
    ): Came {
        val device = opened.device
        val spots = hashMapOf(pair.clientPort() to opened.opensAt)
        val sentBefore = pair.sentBy(End.Client).size
        pair.boundAt = { bind, port ->
            device.spotOf(bind)?.let {
                spots[port] = it
                peerKeyOf(device.literal(it.address), 0)
            }
        }
        var questions = 0
        val feed =
            pair.client.scope.feedClient(
                opened.on,
                device,
                ClientFeed(pair.client.connection, pair.client.parts),
                { device.route().also { questions++ } },
                OnMove.Migrate,
                opened.before,
                coroutineContext.minusKey(Job),
                pair.feedTimer,
            ) { host -> peerKeyOf(host, 0) }

        fun say(reading: SaidAt) {
            device.says(reading.says)
            pair.defaultDark = device.spot == null
        }
        pair.defaultDark = device.spot == null
        pair.runFor(5.milliseconds)
        opened.later.filter { it.at == ConnectStep.InTheHandshake }.forEach(::say)
        pair.runFor(85.milliseconds)
        opened.later.filter { it.at == ConnectStep.Unconfirmed }.forEach(::say)
        pair.runFor(90.milliseconds)
        for (reading in opened.later.filter { it.at >= ConnectStep.SoonAfter }) {
            pair.runFor(if (reading.at == ConnectStep.SoonAfter) 10.milliseconds else 1.seconds)
            say(reading)
        }
        pair.runFor(3.seconds)
        val came =
            Came(
                sockets = spots.size - 1,
                moves = pair.promotions,
                datagrams = pair.sentBy(End.Client).size - sentBefore,
                on = spots[pair.clientPort()],
                then = asked(pair, device, spots),
                questions = questions,
            )
        feed.cancel()
        return came
    }

    /** Every network but the one named last goes dead, and a request is asked: a server that forbids moves is asked on the one there is. */
    private suspend fun CoroutineScope.asked(
        pair: VirtualPair,
        device: WalkedDevice,
        spots: Map<Int, Spot>,
    ): Came.Then {
        val named = device.spot ?: return Came.Then.NotAsked
        if (kind != PairConnect.PeerForbidsMoves) pair.deadClientPorts += spots.filterValues { it != named }.keys
        var answered = 0
        // swallowed-cause-ok: a request that ends by an exception is one not answered, which is what the walk reports with its order
        val asking = launch { answered = runCatching { pair.requestOnce(REQUEST, readWithin = 10.seconds) }.getOrDefault(0) }
        pair.runUntil(within = 13.seconds) { asking.isCompleted }
        val early = pair.client.connection.resumption
        val kept = kind != PairConnect.EarlyData || early == QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted)
        return Came.Then.Asked(answered == REQUEST && kept, spots[pair.clientPort()], pair.promotions)
    }

    private companion object {
        const val REQUEST = 200
    }
}
