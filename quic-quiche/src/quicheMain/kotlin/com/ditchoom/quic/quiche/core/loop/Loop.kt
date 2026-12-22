package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.LateLoops
import com.ditchoom.io.loop.AfterPass
import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPass
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.PassDrivers
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollingDriver
import com.ditchoom.io.loop.PortGauge
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.Rearmable
import com.ditchoom.io.loop.SkippedSleep
import com.ditchoom.io.loop.Slept
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.quic.quiche.core.life.Tier
import com.ditchoom.quic.quiche.core.life.Tiers
import com.ditchoom.quic.quiche.core.observe.CallerCounts
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.observe.TraceMark
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traceBegin
import com.ditchoom.quic.quiche.core.observe.traceEnd
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.LoopHandlers
import com.ditchoom.quic.quiche.core.sched.Turned
import com.ditchoom.quic.quiche.core.sched.loopPort
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.sansio.PassCounter
import kotlinx.coroutines.Runnable
import kotlin.time.Duration

/** Runs [step]; what it throws is kept in the outcome instead of cutting the stop short. */
private inline fun StopOutcome.then(step: () -> Unit): StopOutcome =
    try {
        step()
        this
    } catch (failure: Throwable) {
        when (this) {
            is StopOutcome.Failed -> {
                first.addSuppressed(failure)
                this
            }
            is StopOutcome.Clean, is StopOutcome.AlreadyStopped -> StopOutcome.Failed(failure)
        }
    }

/**
 * One platform thread's run-to-completion loop over its sockets. A pass: fire due deadlines, receive from every socket
 * that may hold datagrams, run work handed over, then serve each socket's connection and send its output. Then the steps
 * of application code it runs itself, and what they wrote is served and sent too, together, before the pass ends. Other
 * threads reach it only through [port]. Its passes are a [LoopPass]: the driver [drivers] makes runs them and waits
 * between them. The loop-tier containment site: what [failed] is given ends every connection on this loop, and an
 * `Error` is reported on this thread; what one socket's io throws ends that socket's connection only.
 */
@LoopOnly
internal class Loop(
    val id: Int,
    val name: String,
    internal val poller: Poller,
    /** The loop's time, which its connections read too. */
    val clock: LoopClock,
    private val receive: ReceiveBatch,
    /** What the loop frees when it stops: its receive memory, and its founding share of what its connections hold. */
    private val freeOnStop: (LoopEnd) -> Unit,
    val time: QuicheTime = QuicheTime.Own,
    /** A handler step that holds the loop's thread longer than this is reported. */
    handlerStallBound: Duration = HandlerPool.DEFAULT_STALL_BOUND,
    /** How the loop's thread runs its passes and waits between them. */
    drivers: PassDrivers = PollingDriver,
    /** The count of this loop's passes that the facts its connections tell carry. */
    passes: PassCounter = PassCounter(),
    /** The idle read buffers of the connections placed here: swept by this loop's own timer, freed when it stops. */
    private val idle: LoopIdle = NoIdle,
) : LoopPass {
    val counts = LoopCounts(passes)

    private val made = clock.now()
    val flight = LoopFlight(made)
    val callerCounts = CallerCounts()
    val port = loopPort(poller, callerCounts, name)

    /** Armed by the idle read bank of this loop's connections, which is swept when it fires. */
    private val idleSweep: Rearmable = port.rearmable { idle.sweep() }

    init {
        idle.armedBy { period -> port.arm(idleSweep, Nanos(clock.now().value + period)) }
    }

    val life = LoopLifeCell(listForFailures(this))

    /** The lanes of handler pools whose steps a pass resumed, made ready together at its end, and the lanes run here. */
    val handlers = LoopHandlers(Runnable { port.poke() }, name, handlerStallBound, counts, clock)

    /** Connections placed here, counted when placed and not when they end: what placement balances. */
    val connections = Counter()
    private val slots = LoopSlots()
    private val ready = ReadyTokens(READY_TOKENS)
    private val budget = ReceiveBudget(clock)
    private var run: Run = Run.Running
    private val driver = drivers.driver(poller, port, clock, ready)

    /** The system trace's section for the wait in progress, closed when it ends. */
    private var waitMark = TraceMark.Skipped

    /** Whether the last pass ran a step of application code on this thread. */
    private var steps = Turned.NoWork

    /** Any thread: how many idle read buffers rest in this loop's bank now (a count for a test or a report). */
    fun idleResting(): Int = idle.resting()

    /** Any thread: [endpoint] joins this loop; its connection may start once this returns. */
    fun place(endpoint: Endpoint) = port.submit(PlaceWork(this, endpoint))

    /** Any thread: a connection placed here left, or ended before it joined: the seat it was counted for is given back. */
    fun seatGivenBack() = connections.decrement()

    /** Any thread: the loop stops, ends every connection on it, and then runs [then]. */
    fun close(then: Runnable) = port.submit(StopWork(this, then))

    /** Loop thread only: the body of the loop's thread. A loop that stopped returns at once. */
    fun run() {
        if (run is Run.Stopped) return
        val listed = LateLoops.register(PortGauge(name, port, clock))
        try {
            driver.drive(this)
        } finally {
            listed.stopped()
        }
    }

    override fun started(now: Nanos) = counts.started(now.value - made.value)

    override fun passed(
        began: Nanos,
        ended: Nanos,
    ): AfterPass {
        counts.timedPass(ended.value - began.value)
        if (ended.value - began.value > LateLoops.BOUND_NANOS) {
            LateLoops.passRanLong(name, ended.value - began.value, port.passesBegun())?.let { LateLoops.report(it) }
        }
        return when (val now = run) {
            is Run.Running -> AfterPass.Wait
            is Run.Closing -> {
                val stopped = stop(LoopEnd.Closed)
                now.then.run()
                contained(stopped)
                AfterPass.End
            }
            is Run.Stopped -> AfterPass.End
        }
    }

    /** A loop whose own steps keep handing it work never sleeps: its sockets are looked at all the same. */
    override fun skipped(): SkippedSleep = if (steps === Turned.Ran) SkippedSleep.Look else SkippedSleep.Pass

    override fun sleeping() {
        counts.waited()
        waitMark = traceBegin(TraceSection.PollWait)
    }

    override fun slept(
        sleep: Slept,
        from: Nanos,
        woke: Nanos,
    ) {
        when (sleep) {
            is Slept.Waited -> {
                endWaitTrace()
                counts.woke(sleep.wake)
                flight.ring.wake(woke.value, sleep.wake.ordinal, from.value)
            }
            is Slept.Looked -> counts.woke(sleep.wake)
            Slept.Skipped -> Unit
        }
        counts.timedWait(woke.value - from.value, woke.value)
    }

    /** Only a stop that never began runs here: one that began, failed or not, is not run again. */
    override fun failed(failure: Throwable) {
        endWaitTrace()
        when (val stopped = stop(LoopEnd.PassFailed(failure))) {
            is StopOutcome.Failed -> failure.addSuppressed(stopped.first)
            is StopOutcome.Clean, is StopOutcome.AlreadyStopped -> Unit
        }
        contain(failure)
    }

    private fun endWaitTrace() {
        traceEnd(waitMark)
        waitMark = TraceMark.Skipped
    }

    /**
     * The thread that drives the loop, or any thread before one has: stops it now for [end], with no further pass. What
     * it holds is released once by this stop; a loop that stopped already releases nothing.
     */
    fun stopHere(end: LoopEnd) = contained(stop(end))

    private fun contained(stopped: StopOutcome) =
        when (stopped) {
            is StopOutcome.Failed -> contain(stopped.first)
            is StopOutcome.Clean, is StopOutcome.AlreadyStopped -> Unit
        }

    /** What reached the loop tier: a process-tier failure is reported on this thread, and the rest end with the loop. */
    private fun contain(failure: Throwable) {
        when (Tiers.of(failure)) {
            Tier.Connection -> Unit
            Tier.Process -> reportOnThisThread(failure)
        }
    }

    /** One pass at [now], libquiche's time too where [QuicheTime.Pinned]; returns when the loop next needs to run without input. */
    override fun pass(now: Nanos): NextDue =
        when (run) {
            is Run.Stopped -> NextDue.None
            is Run.Running, is Run.Closing ->
                when (val t = time) {
                    is QuicheTime.Own -> traced(TraceSection.LoopPass) { passInside(now) }
                    is QuicheTime.Pinned -> {
                        t.loop.pass(now)
                        try {
                            traced(TraceSection.LoopPass) { passInside(now) }
                        } finally {
                            t.loop.release()
                        }
                    }
                }
        }

    private fun passInside(now: Nanos): NextDue {
        counts.passed()
        handlers.outbox.begin()
        port.fireDue(now)
        slots.readable(ready)
        // The clock is read only after a socket read that returned datagrams: a pass's reads follow its work.
        budget.begin(now)
        for (i in 0 until slots.size) {
            when (val slot = slots[i]) {
                is LoopSlot.Taken -> {
                    settleOn(slot.endpoint)
                    receiveOn(slot.endpoint, Via.Carrying)
                }
                is LoopSlot.Second -> receiveOn(slot.endpoint, Via.Probing)
                is LoopSlot.Empty -> Unit
            }
        }
        counts.ran(port.runWork())
        val served = slots.serve(this, now)
        steps = handlers.outbox.end()
        val backlog = if (steps === Turned.Ran) serveSteps(served) else served
        port.endPass()
        val due = port.nextDue(now)
        // With datagrams an io holds, or a step that only this loop runs, the next pass is due now.
        return if (backlog === Backlog.Held || handlers.outbox.owed()) NextDue.at(now.value) else due
    }

    /** Steps run on this thread left their connections' work in [port]: served once, together, in the pass that ran them. */
    private fun serveSteps(served: Backlog): Backlog {
        handlers.outbox.begin()
        val work = port.runWork()
        counts.ran(work)
        val backlog = if (work == 0) served else slots.serve(this, clock.now())
        handlers.outbox.ready()
        return backlog
    }

    internal fun attach(endpoint: Endpoint) {
        val token = slots.take(LoopSlot.Taken(endpoint))
        endpoint.placed(token, poller, this)
        poller.add(endpoint.refs.carrying, token)
    }

    /** A token naming [slot]: a second socket's, which the poller reports as its [Via.Probing]. */
    internal fun seat(slot: LoopSlot): Int = slots.take(slot)

    internal fun unseat(token: Int) = slots.giveBack(token)

    /** Reads [endpoint]'s left socket empty before it is closed: what its io throws is that socket's alone, which fails. */
    internal fun readLeft(
        endpoint: Endpoint,
        poller: Poller,
    ) {
        try {
            endpoint.readLeftEmpty(receive, counts, clock)
        } catch (failure: Exception) {
            receive.release()
            endpoint.ioThrew(Thrown(failure), Via.Probing, poller, this)
        }
    }

    internal fun beginClosing(then: Runnable) {
        when (run) {
            is Run.Running -> run = Run.Closing(then)
            // A second close in the same pass: the port answers it as gone once the loop stopped, running [then].
            is Run.Closing, is Run.Stopped -> port.submit(StopWork(this, then))
        }
    }

    private fun receiveOn(
        endpoint: Endpoint,
        via: Via,
    ) {
        try {
            endpoint.receive(via, receive, counts, clock, budget, poller, this)
        } catch (failure: Exception) {
            receive.release()
            endpoint.ioThrew(Thrown(failure), via, poller, this)
        }
    }

    /** A second socket being made is looked at: what its io throws is that socket's failure alone. */
    private fun settleOn(endpoint: Endpoint) {
        try {
            endpoint.settle(poller, this)
        } catch (failure: Exception) {
            endpoint.ioThrew(Thrown(failure), Via.Probing, poller, this)
        }
    }

    /**
     * Connections first, so their own requests are queued before the port shuts and answers them as gone. Runs once:
     * it moves to [Run.Stopped] before it releases anything, and takes each endpoint off its slot before ending it, so
     * a step that throws is not repeated and the steps after it still run.
     */
    private fun stop(loopEnd: LoopEnd): StopOutcome {
        if (run is Run.Stopped) return StopOutcome.AlreadyStopped
        run = Run.Stopped
        life.stopped(name, loopEnd, counts, flight)
        val end = loopEnd.connEnd()
        // A pass that threw left its resumed lanes unclaimed; what the stop resumes is queued as from any thread.
        var outcome: StopOutcome = StopOutcome.Clean.then { handlers.outbox.end() }.then { handlers.stopped() }
        slots.clear { slot ->
            when (slot) {
                is LoopSlot.Taken -> outcome = outcome.then { slot.endpoint.loopEnded(end, poller, this) }
                is LoopSlot.Second, is LoopSlot.Empty -> Unit
            }
        }
        outcome = outcome.then { poller.close() }
        outcome = outcome.then { idle.close() }
        outcome = outcome.then { port.stop(end) }
        return outcome.then { freeOnStop(loopEnd) }
    }

    private companion object {
        const val READY_TOKENS = 256
    }
}
