@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.WorkMeter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.address.Dial as DialTo

/** How one address answers a dial. */
internal sealed interface Dial {
    /** A SYN into a blackhole. */
    data object Silent : Dial

    data class Refuses(
        val after: Duration,
    ) : Dial

    data class Connects(
        val after: Duration,
    ) : Dial

    /** Connects after [after] even once cancelled, as a platform callback does after the race moved on; its close then throws. */
    data class ConnectsRegardless(
        val after: Duration,
        val closeThrows: Boolean = false,
    ) : Dial
}

/** What a resolver answers, and when. */
internal sealed interface Answer {
    /** These records, in the order the OS gave them, handed over as every platform resolver does ([resolvedInOrder]). */
    data class Records(
        val records: List<IpAddress>,
        val after: Duration = Duration.ZERO,
    ) : Answer

    data object NoAddress : Answer

    data class Failed(
        val why: ResolveFailure,
    ) : Answer
}

/** How a connect ended, after the table's virtual time. */
internal sealed interface RaceEnd {
    /** Still racing. */
    data object Pending : RaceEnd

    @Value
    class Connected(
        val ip: String,
    ) : RaceEnd

    /** Every attempt failed; the last one's failure is the error. */
    data class RefusedBy(
        val ip: String,
    ) : RaceEnd

    data class UnknownHost(
        val host: String,
    ) : RaceEnd

    /** The pacing was refused when it was built: no connect began. */
    data object PacingRefused : RaceEnd
}

/** What one scenario did, in virtual milliseconds: when each attempt began, how it ended, which were cancelled or closed. */
internal data class Raced(
    val starts: List<Pair<String, Long>>,
    val ended: RaceEnd,
    val cancelled: List<String>,
    val closed: List<String>,
    /** The connect's own record of each attempt, in the order it ended, when the scenario watches (empty otherwise). */
    val observed: List<String>,
)

/** The pacing a row asks for: one the type made, or one it refused. */
internal sealed interface Asked {
    class Made(
        val pacing: ConnectPacing,
    ) : Asked

    data object Refused : Asked
}

private fun staggered(delay: Duration): Asked =
    when (val made = ConnectPacing.Staggered.of(delay)) {
        is ConnectPacing.Staggered.Made.Ok -> Asked.Made(made.pacing)
        is ConnectPacing.Staggered.Made.TooShort, is ConnectPacing.Staggered.Made.TooLong -> Asked.Refused
    }

internal class Scenario(
    val answer: Answer,
    val dials: Map<String, Dial> = emptyMap(),
    /** Built when the row plays, so a pacing the type refuses is the row's outcome. */
    val pacing: () -> Asked = { Asked.Made(ConnectPacing.Staggered.RECOMMENDED) },
    val watched: Boolean = false,
)

/**
 * RFC 8305 (Happy Eyeballs v2) as the connect path implements it: the resolvers' address order (section 4), the staggered
 * attempts (section 5) and the resolution seam, driven under virtual time through the same `candidatesFor` -> `connectRace`
 * every platform's connect calls. Every row is one scenario; the table plays it on a test scheduler, so a row asserts *when*
 * each attempt began and which ones ended up open, never a wall-clock measure.
 *
 * A row marked [Row.notDone] pins what the connect does today where RFC 8305 asks for more, with the reason.
 */
internal class HappyEyeballsTable : ConformanceTable<Raced>("happy-eyeballs-8305") {
    // A row has no bytes: it costs its one step and the dials the race made (most: 5), so 16 is a race that doubled.
    override val workBudget get() = WorkBudget(base = 16, perByte = 0)

    class Row(
        val id: CaseId.Rfc,
        val scenario: Scenario,
        val horizon: Duration,
        val verdict: Raced,
        /** Why the stack deliberately does not do what the RFC asks here; the verdict is what it does instead. */
        val notDone: String? = null,
    )

    private fun v6(n: Int) = IpAddress("2001:db8::$n")

    private fun v4(n: Int) = IpAddress("192.0.2.$n")

    private fun starts(vararg pairs: Pair<IpAddress, Long>) = pairs.map { it.first.toString() to it.second }

    private fun row(
        section: String,
        rule: String,
        scenario: Scenario,
        horizon: Duration,
        verdict: Raced,
        notDone: String? = null,
    ) = Row(CaseId.Rfc(8305, section, rule), scenario, horizon, verdict, notDone)

    private fun raced(
        starts: List<Pair<String, Long>>,
        ended: RaceEnd = RaceEnd.Pending,
        cancelled: List<IpAddress> = emptyList(),
        closed: List<IpAddress> = emptyList(),
        observed: List<String> = emptyList(),
    ) = Raced(starts, ended, cancelled.map { it.toString() }, closed.map { it.toString() }, observed)

    private val silent6 = (1..6).associate { v6(it).toString() to Dial.Silent }
    private val silent4 = (1..6).associate { v4(it).toString() to Dial.Silent }
    private val allSilent: Map<String, Dial> = silent6 + silent4

    val rows: List<Row> =
        listOf(
            // ---- section 4: the order the attempts take ----
            row(
                "4",
                "families alternate, starting with the family of the first record",
                Scenario(Answer.Records(listOf(v6(1), v6(2), v4(1), v4(2))), allSilent),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 250L, v6(2) to 500L, v4(2) to 750L)),
            ),
            row(
                "4",
                "a resolver that answers IPv4 first is interleaved from IPv4",
                Scenario(Answer.Records(listOf(v4(1), v4(2), v6(1), v6(2))), allSilent),
                1.seconds,
                raced(starts(v4(1) to 0L, v6(1) to 250L, v4(2) to 500L, v6(2) to 750L)),
            ),
            row(
                "4",
                "the order within a family is the resolver's",
                Scenario(Answer.Records(listOf(v6(2), v4(2), v6(1), v4(1))), allSilent),
                1.seconds,
                raced(starts(v6(2) to 0L, v4(2) to 250L, v6(1) to 500L, v4(1) to 750L)),
            ),
            row(
                "4",
                "the longer family's remaining addresses follow the alternation",
                Scenario(Answer.Records(listOf(v6(1), v6(2), v6(3), v4(1))), allSilent),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 250L, v6(2) to 500L, v6(3) to 750L)),
            ),
            row(
                "4",
                "an AAAA-only answer is tried in order",
                Scenario(Answer.Records(listOf(v6(1), v6(2))), allSilent),
                1.seconds,
                raced(starts(v6(1) to 0L, v6(2) to 250L)),
            ),
            row(
                "4",
                "an A-only answer is tried in order",
                Scenario(Answer.Records(listOf(v4(1), v4(2))), allSilent),
                1.seconds,
                raced(starts(v4(1) to 0L, v4(2) to 250L)),
            ),
            row(
                "4",
                "First Address Family Count is fixed at 1",
                Scenario(Answer.Records(listOf(v6(1), v6(2), v6(3), v4(1), v4(2))), allSilent),
                2.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 250L, v6(2) to 500L, v4(2) to 750L, v6(3) to 1000L)),
                notDone =
                    "RFC 8305 section 4 makes First Address Family Count a configurable SHOULD defaulting to 1; the default is what " +
                        "runs and no knob exists: no consumer has asked for a burst of the preferred family, and a knob is API to keep",
            ),
            // ---- section 3: resolution ----
            row(
                "3",
                "a late AAAA holds the whole answer: no Resolution Delay",
                Scenario(Answer.Records(listOf(v6(1), v4(1)), after = 300.milliseconds), allSilent),
                1.seconds,
                raced(starts(v6(1) to 300L, v4(1) to 550L)),
                notDone =
                    "RFC 8305 section 3 starts on the A answer after a 50 ms Resolution Delay when AAAA is late. Every platform " +
                        "resolver here is one call that returns both families together (getaddrinfo, dns.lookup, InetAddress, " +
                        "NWConnection), so a late AAAA is a late answer for the connect; a per-family resolver seam is a separate design",
            ),
            row(
                "3",
                "a name with no address is an unknown host before any attempt",
                Scenario(Answer.NoAddress),
                1.seconds,
                raced(emptyList(), ended = RaceEnd.UnknownHost("example.test")),
            ),
            row(
                "3",
                "a resolver that fails is an unknown host before any attempt",
                Scenario(Answer.Failed(ResolveFailure.TimedOut)),
                1.seconds,
                raced(emptyList(), ended = RaceEnd.UnknownHost("example.test")),
            ),
            // ---- section 5: the attempts ----
            row(
                "5",
                "the first attempt starts at once",
                Scenario(Answer.Records(listOf(v6(1), v4(1))), allSilent + mapOf(v6(1).toString() to Dial.Connects(10.milliseconds))),
                1.seconds,
                raced(starts(v6(1) to 0L), ended = RaceEnd.Connected(v6(1).toString())),
            ),
            row(
                "5",
                "the next attempt starts one Connection Attempt Delay after the previous one",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1), v6(2))),
                    allSilent + mapOf(v6(2).toString() to Dial.Connects(10.milliseconds)),
                ),
                1.seconds,
                raced(
                    starts(v6(1) to 0L, v4(1) to 250L, v6(2) to 500L),
                    ended = RaceEnd.Connected(v6(2).toString()),
                    cancelled = listOf(v6(1), v4(1)),
                ),
            ),
            row(
                "5",
                "a failed attempt starts the next at once",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    mapOf(v6(1).toString() to Dial.Refuses(20.milliseconds), v4(1).toString() to Dial.Connects(30.milliseconds)),
                ),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 20L), ended = RaceEnd.Connected(v4(1).toString())),
            ),
            row(
                "5",
                "the delay runs from the previous attempt's start, not from an earlier failure",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1), v6(2))),
                    allSilent + mapOf(v6(1).toString() to Dial.Refuses(100.milliseconds)),
                ),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 100L, v6(2) to 350L), cancelled = emptyList()),
            ),
            row(
                "5",
                "the first success wins and the attempts still racing are cancelled",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1), v6(2))),
                    mapOf(
                        v6(1).toString() to Dial.Silent,
                        v4(1).toString() to Dial.Connects(100.milliseconds),
                        v6(2).toString() to Dial.Silent,
                    ),
                ),
                1.seconds,
                raced(
                    starts(v6(1) to 0L, v4(1) to 250L),
                    ended = RaceEnd.Connected(v4(1).toString()),
                    cancelled = listOf(v6(1)),
                ),
            ),
            row(
                "5",
                "an attempt that connects after losing is closed, not leaked",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    mapOf(
                        v6(1).toString() to Dial.ConnectsRegardless(400.milliseconds),
                        v4(1).toString() to Dial.Connects(10.milliseconds),
                    ),
                ),
                1.seconds,
                raced(
                    starts(v6(1) to 0L, v4(1) to 250L),
                    ended = RaceEnd.Connected(v4(1).toString()),
                    cancelled = listOf(v6(1)),
                    closed = listOf(v6(1)),
                ),
            ),
            row(
                "5",
                "a losing connection whose close throws does not cost the winner",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    mapOf(
                        v6(1).toString() to Dial.ConnectsRegardless(400.milliseconds, closeThrows = true),
                        v4(1).toString() to Dial.Connects(10.milliseconds),
                    ),
                ),
                1.seconds,
                raced(
                    starts(v6(1) to 0L, v4(1) to 250L),
                    ended = RaceEnd.Connected(v4(1).toString()),
                    cancelled = listOf(v6(1)),
                    closed = listOf(v6(1)),
                ),
            ),
            row(
                "5",
                "the recommended Connection Attempt Delay is 250 ms",
                Scenario(Answer.Records(listOf(v6(1), v4(1))), allSilent, pacing = { Asked.Made(ConnectPacing.Staggered.RECOMMENDED) }),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 250L)),
            ),
            row(
                "5",
                "a Connection Attempt Delay below 10 ms is refused",
                Scenario(Answer.Records(listOf(v6(1), v4(1))), allSilent, pacing = {
                    staggered(9.milliseconds)
                }),
                1.seconds,
                raced(emptyList(), ended = RaceEnd.PacingRefused),
            ),
            row(
                "5",
                "a Connection Attempt Delay above 2 s is refused",
                Scenario(Answer.Records(listOf(v6(1), v4(1))), allSilent, pacing = {
                    staggered(2001.milliseconds)
                }),
                1.seconds,
                raced(emptyList(), ended = RaceEnd.PacingRefused),
            ),
            row(
                "5",
                "the minimum Connection Attempt Delay, 10 ms, is used as given",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    allSilent,
                    pacing = { staggered(ConnectPacing.Staggered.MIN) },
                ),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 10L)),
            ),
            row(
                "5",
                "the maximum Connection Attempt Delay, 2 s, is used as given",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    allSilent,
                    pacing = { staggered(ConnectPacing.Staggered.MAX) },
                ),
                3.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 2000L)),
            ),
            row(
                "5",
                "a Connection Attempt Delay inside 10 ms to 2 s is used as given",
                Scenario(Answer.Records(listOf(v6(1), v4(1))), allSilent, pacing = {
                    staggered(75.milliseconds)
                }),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 75L)),
            ),
            row(
                "5",
                "the delay is fixed: no history shortens or lengthens it",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1), v6(2))),
                    allSilent + mapOf(v6(1).toString() to Dial.Refuses(1.milliseconds)),
                ),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 1L, v6(2) to 251L)),
                notDone =
                    "RFC 8305 section 5 allows a delay adapted from measured round-trip times; the connect keeps the recommended " +
                        "fixed one, as it keeps no per-network history (section 4's history-based sorting is not done for the same reason)",
            ),
            // ---- every attempt fails ----
            row(
                "5",
                "when every attempt fails the last failure is the error",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1), v6(2))),
                    mapOf(
                        v6(1).toString() to Dial.Refuses(400.milliseconds),
                        v4(1).toString() to Dial.Refuses(10.milliseconds),
                        v6(2).toString() to Dial.Refuses(500.milliseconds),
                    ),
                ),
                2.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 250L, v6(2) to 260L), ended = RaceEnd.RefusedBy(v6(2).toString())),
            ),
            row(
                "5",
                "when every attempt fails the connect's record names each one and how it ended",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    mapOf(v6(1).toString() to Dial.Refuses(10.milliseconds), v4(1).toString() to Dial.Refuses(20.milliseconds)),
                    watched = true,
                ),
                1.seconds,
                raced(
                    starts(v6(1) to 0L, v4(1) to 10L),
                    ended = RaceEnd.RefusedBy(v4(1).toString()),
                    observed = listOf("${v6(1)}:Lost", "${v4(1)}:Lost"),
                ),
            ),
            // ---- pacings that are not RFC 8305, by design ----
            row(
                "5",
                "Simultaneous pacing starts every attempt at once",
                Scenario(Answer.Records(listOf(v6(1), v4(1), v6(2))), allSilent, pacing = { Asked.Made(ConnectPacing.Simultaneous) }),
                1.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 0L, v6(2) to 0L)),
                notDone =
                    "an opt-in for peer-to-peer connects, where each NAT needs an outbound packet to every candidate at once; " +
                        "the default and every client connect stay on the RFC's stagger",
            ),
            row(
                "5",
                "Sequential pacing waits for each failure",
                Scenario(
                    Answer.Records(listOf(v6(1), v4(1))),
                    mapOf(v6(1).toString() to Dial.Refuses(400.milliseconds), v4(1).toString() to Dial.Connects(10.milliseconds)),
                    pacing = { Asked.Made(ConnectPacing.Sequential) },
                ),
                2.seconds,
                raced(starts(v6(1) to 0L, v4(1) to 400L), ended = RaceEnd.Connected(v4(1).toString())),
                notDone = "an opt-in for callers that must not open a second connection while the first is pending",
            ),
            // ---- section 7: IPv6-only networks ----
            row(
                "7",
                "an IPv4-only answer is tried as IPv4: no NAT64 synthesis",
                Scenario(Answer.Records(listOf(v4(1))), mapOf(v4(1).toString() to Dial.Connects(10.milliseconds))),
                1.seconds,
                raced(starts(v4(1) to 0L), ended = RaceEnd.Connected(v4(1).toString())),
                notDone =
                    "RFC 8305 section 7 has the client synthesise an IPv6 address from an IPv4 one on a DNS64/NAT64 network. " +
                        "Apple's Network.framework does that for the connects it resolves; no other platform resolver here does, and " +
                        "common code cannot learn the network's NAT64 prefix (RFC 7050 discovery is not implemented)",
            ),
        )

    override val cases: List<Case<Raced>> =
        rows.map { Case(it.id, Script(listOf(Step.Advance(it.horizon))), it.verdict) }

    override fun observe(
        case: Case<Raced>,
        steps: List<Step>,
    ): Raced {
        val row = rows.first { it.id == case.id }
        val horizon = steps.filterIsInstance<Step.Advance>().fold(Duration.ZERO) { sum, step -> sum + step.by }
        return play(row.scenario, horizon)
    }

    private fun play(
        scenario: Scenario,
        horizon: Duration,
    ): Raced {
        val scheduler = TestCoroutineScheduler()
        val starts = ArrayList<Pair<String, Long>>()
        val cancelled = ArrayList<String>()
        val closed = ArrayList<String>()
        var ended: RaceEnd = RaceEnd.Pending

        val lane = Watch.of(Observer { }, DrainStart { }) as Watch.On
        val recorder = ConnectRecorder(lane, LinkNames.next("tcp"), 443, tlsFollows = false)

        val resolver =
            HostResolver { host ->
                when (val answer = scenario.answer) {
                    is Answer.Records -> {
                        delay(answer.after)
                        resolvedInOrder(answer.records, host)
                    }
                    Answer.NoAddress -> Resolution.NoAddress(host)
                    is Answer.Failed -> Resolution.Failed(host, answer.why)
                }
            }

        val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
        val context = if (scenario.watched) recorder else kotlin.coroutines.EmptyCoroutineContext
        val pacing =
            when (val asked = scenario.pacing()) {
                is Asked.Made -> asked.pacing
                is Asked.Refused -> return Raced(emptyList(), RaceEnd.PacingRefused, emptyList(), emptyList(), emptyList())
            }
        scope.launch(context) {
            try {
                val candidates = NameResolution.Via(resolver).candidatesFor(Host("example.test"))
                val won =
                    connectRace(
                        candidates = candidates,
                        dialedOf = { Dialed.Target(DialTo("example.test", 443)) },
                        pacing = pacing,
                        verdict = AttemptVerdict::of,
                        close = { connection: Link ->
                            closed += connection.ip
                            if (scenario.dials[connection.ip].let { it is Dial.ConnectsRegardless && it.closeThrows }) {
                                throw IllegalStateException("close failed")
                            }
                        },
                        attempt = { address ->
                            starts += address.toString() to scheduler.currentTime
                            try {
                                when (val dial = scenario.dials.getValue(address.toString())) {
                                    Dial.Silent -> delay(3600.seconds)
                                    is Dial.Refuses -> {
                                        delay(dial.after)
                                        throw Refusal(address.toString())
                                    }
                                    is Dial.Connects -> delay(dial.after)
                                    is Dial.ConnectsRegardless -> withContext(NonCancellable) { delay(dial.after) }
                                }
                            } finally {
                                if (!currentCoroutineContext().isActive) cancelled += address.toString()
                            }
                            Link(address.toString())
                        },
                    )
                ended = RaceEnd.Connected(won.ip)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: Refusal) {
                ended = RaceEnd.RefusedBy(refused.ip)
            } catch (unknown: TransportException) {
                val failure = unknown.failure
                if (failure !is TransportFailure.UnknownHost) throw unknown
                ended = RaceEnd.UnknownHost(failure.name.ascii)
            }
        }

        scheduler.advanceTimeBy(horizon.inWholeMilliseconds)
        scheduler.runCurrent()
        val observed =
            if (!scenario.watched) {
                emptyList()
            } else {
                recorder.timing().phases.filterIsInstance<ConnectPhase.Attempt>().map {
                    it.address.toString() + ":" +
                        when (it.result) {
                            AttemptResult.Won -> "Won"
                            is AttemptResult.Lost -> "Lost"
                            AttemptResult.Cancelled -> "Cancelled"
                        }
                }
            }
        // The machine is a coroutine race on virtual time, not a harness: what it did is the attempts it started and undid.
        WorkMeter.charge((starts.size + cancelled.size + closed.size).toLong())
        val result = Raced(starts.toList(), ended, cancelled.toList(), closed.toList(), observed)
        scope.coroutineContext[Job]!!.cancel()
        scheduler.runCurrent()
        return result
    }

    private class Link(
        val ip: String,
    )

    private class Refusal(
        val ip: String,
    ) : RuntimeException("refused by $ip")
}
