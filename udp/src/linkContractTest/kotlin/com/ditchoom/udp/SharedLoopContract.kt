@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.loop.Poller
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Answers each datagram with its bytes and its own number, and throws at one that says 13. */
internal class NumberedEcho(
    private val number: Int,
) : DatagramMachine {
    private val owed = ArrayDeque<Triple<PeerKey, PeerKey, Byte>>()

    /** How often the loop had a reason to call this machine. Loop thread's; read it from a command. */
    var flushes = 0
        private set
    var lost = 0
        private set

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val said = d.payload.get(d.payload.position())
        check(said != UNLUCKY) { "the machine was told to throw" }
        owed.addLast(Triple(d.from, d.on, said))
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) = Unit

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        lost++
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        flushes++
        while (owed.isNotEmpty()) {
            val (to, from, said) = owed.first()
            val room = out.buffer(from)
            if (room.remaining() == 0) break
            room.writeByte(said)
            room.writeByte(number.toByte())
            if (out.cut(to) == Put.Full) break
            owed.removeFirst()
        }
        return DatagramWake.Idle
    }

    companion object {
        const val UNLUCKY: Byte = 13
    }
}

/** Whether a test can hear what is reported on a thread. */
internal enum class Reports {
    Heard,

    /** Native: a report goes to the error stream only. */
    Printed,
}

/** Many machines on few threads, over an engine's real sockets. */
internal abstract class SharedLoopContract {
    protected abstract val engine: DatagramEngine

    /** The monotonic clock, unless a test moves time itself. */
    protected abstract val clock: Clock

    /**
     * Calls [heard] when [mine], and nothing else, is reported on this thread as uncaught, instead of what the platform does
     * with it: on Android that is the end of the process, as for any failure an app does not catch.
     */
    protected abstract fun hearOnThisThread(
        mine: Throwable,
        heard: () -> Unit,
    ): Reports

    private fun loops(
        threads: Int = 1,
        clock: Clock = this.clock,
    ) = SharedLinkLoops(engine, clock, linkTestFactory, LoopsOptions.Default.withThreads(threads))

    /** One hosted machine: its loop, its socket's address and how it ended. */
    private class Hosted(
        val loop: DatagramLoop,
        val machine: NumberedEcho,
        val at: PeerKey,
        val end: CompletableDeferred<LoopEnd>,
    )

    private suspend fun DatagramLoops.echo(number: Int): Hosted {
        val machine = NumberedEcho(number)
        val end = CompletableDeferred<LoopEnd>()
        val loop = host(machine) { end.complete(it) }
        return Hosted(loop, machine, loop.add(engine), end)
    }

    /** Opens a loopback link on the loop and answers its address. */
    private suspend fun DatagramLoop.add(engine: DatagramEngine): PeerKey {
        val added = CompletableDeferred<PeerKey>()
        post { host, _ ->
            val opened = openToBindAgain(engine)
            assertSame(LinkAdded.Added, host.add(opened.local, opened.link))
            added.complete(opened.local)
        }
        return added.await()
    }

    /** What [read] answers on the loop's thread. */
    private suspend fun <T> DatagramLoop.ask(read: (DatagramHost) -> T): T {
        val answer = CompletableDeferred<T>()
        post { host, _ -> answer.complete(read(host)) }
        return answer.await()
    }

    private fun looped(
        loops: DatagramLoops,
        body: suspend TestScope.(LinkRig) -> Unit,
    ): TestResult =
        runTest {
            val rig = LinkRig(openOn(engine, specOf(loopback4())))
            try {
                body(rig)
            } finally {
                loops.close()
                rig.close()
            }
        }

    private fun LinkRig.exchange(
        to: Hosted,
        said: Int,
    ): List<Byte> {
        queue(to.at, bytesOf(said))
        flush()
        val (from, bytes) = receive(1).single()
        assertEquals(to.at, from)
        return bytes
    }

    /** One machine asks for smaller slots of its own: it hears what they hold, and the others what the loop's do. */
    @Test
    fun aMachineWithSlotsOfItsOwnHearsWhatTheyHold(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val small = loops.host(NumberedEcho(21), HostOptions.Default.withSlots(DatagramSlots.of(1, 100.bytes)))
            val at = small.add(engine)
            val usual = loops.echo(22)
            for (to in listOf(at, usual.at)) client.queue(to, ByteArray(1_000) { 4 })
            assertEquals(List<RecordOutcome>(2) { RecordOutcome.Sent }, client.flush())
            assertEquals(listOf<Byte>(4, 22), client.receive(1).single().second)
            client.queue(at, ByteArray(100) { 5 })
            client.flush()
            assertEquals(listOf<Byte>(5, 21), client.receive(1).single().second)
            assertEquals(1L, small.ask { it.datagramsTruncated })
            assertEquals(0L, usual.loop.ask { it.datagramsTruncated })
        }
    }

    @Test
    fun manyMachinesShareOneThreadAndEachAnswersForItself(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val all = List(60) { loops.echo(it) }
            for (n in all.indices) assertEquals(listOf<Byte>(7, n.toByte()), client.exchange(all[n], 7))
            assertEquals(1, loops.running)
        }
    }

    @Test
    fun aMachineWithNoNewsIsNotCalled(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val idle = List(20) { loops.echo(it) }
            val busy = loops.echo(100)
            val before = idle.map { it.loop.ask { _ -> it.machine.flushes } }
            repeat(50) { client.exchange(busy, 1) }
            // The reading of each is a command, which is news: one flush more than before, and not one per pass of the loop.
            idle.forEachIndexed { i, it -> assertEquals(before[i] + 1, it.loop.ask { _ -> it.machine.flushes }, "idle machine $i") }
        }
    }

    @Test
    fun aMachineThatThrowsEndsAloneWithItsLinksClosedAndTheOthersGoOn(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val first = loops.echo(1)
            val doomed = loops.echo(2)
            val last = loops.echo(3)
            client.queue(doomed.at, bytesOf(NumberedEcho.UNLUCKY.toInt()))
            client.flush()
            val how = assertIs<LoopEnd.MachineThrew>(doomed.end.await())
            assertIs<IllegalStateException>(how.cause.cause)
            assertEquals(listOf<Byte>(5, 1), client.exchange(first, 5))
            assertEquals(listOf<Byte>(6, 3), client.exchange(last, 6))
            // Its socket is closed: the port can be bound again.
            LinkRig(openOn(engine, specOf(doomed.at))).close()
            assertEquals(0, doomed.machine.lost, "a machine that threw is not called again")
        }
    }

    @Test
    fun aCommandThatThrowsEndsItsOwnMachineAndTheNextCommandIsToldSo(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val other = loops.echo(4)
            val doomed = loops.echo(5)
            doomed.loop.post { _, _ -> error("a command that throws") }
            assertIs<LoopEnd.MachineThrew>(doomed.end.await())
            val gone = CompletableDeferred<LoopEnd>()
            doomed.loop.post(
                object : LoopCommand {
                    override fun run(
                        host: DatagramHost,
                        now: Nanos,
                    ) = error("it ran after the end")

                    override fun gone(how: LoopEnd) {
                        gone.complete(how)
                    }
                },
            )
            assertIs<LoopEnd.MachineThrew>(gone.await())
            assertEquals(listOf<Byte>(9, 4), client.exchange(other, 9))
        }
    }

    @Test
    fun aClosedMachineHearsItsLinkGoAndFreesItsPort(): TestResult {
        val loops = loops()
        return looped(loops) { _ ->
            val hosted = loops.echo(6)
            hosted.loop.close()
            hosted.loop.close()
            assertSame(LoopEnd.Closed, hosted.end.await())
            assertEquals(1, hosted.machine.lost)
            LinkRig(openOn(engine, specOf(hosted.at))).close()
        }
    }

    /** Says goodbye to [to] when it is asked to, and ends its loop in the same call. */
    private class SaysGoodbye(
        private val to: PeerKey,
    ) : DatagramMachine by NumberedEcho(0) {
        lateinit var loop: DatagramLoop
        var wish = Wish.Stay

        enum class Wish { Stay, Leave, LeaveAndClose }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (wish == Wish.Stay) return DatagramWake.Idle
            if (wish == Wish.LeaveAndClose) loop.close()
            wish = Wish.Stay
            out.buffer(PeerKey.Unknown).writeByte(GOODBYE)
            assertEquals(Put.Taken, out.cut(to))
            return DatagramWake.Idle
        }

        companion object {
            const val GOODBYE: Byte = 77
        }
    }

    private fun goodbyeIsHeard(ask: (SaysGoodbye) -> Unit): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val machine = SaysGoodbye(client.local)
            val end = CompletableDeferred<LoopEnd>()
            machine.loop = loops.host(machine) { end.complete(it) }
            val at = machine.loop.add(engine)
            machine.loop.post { _, _ -> ask(machine) }
            assertSame(LoopEnd.Closed, end.await())
            assertEquals(at to listOf(SaysGoodbye.GOODBYE), client.receive(1).single())
        }
    }

    @Test
    fun whatAMachineWritesInTheFlushThatClosesItsLoopIsSent(): TestResult = goodbyeIsHeard { it.wish = SaysGoodbye.Wish.LeaveAndClose }

    @Test
    fun whatAMachineWritesAfterTheCommandThatClosesItsLoopIsSent(): TestResult =
        goodbyeIsHeard {
            it.wish = SaysGoodbye.Wish.Leave
            it.loop.close()
        }

    @Test
    fun closingTheLoopsEndsEveryMachineAndOneThatComesAfterIsToldAtOnce(): TestResult {
        val loops = loops(threads = 2)
        return looped(loops) { _ ->
            val all = List(6) { loops.echo(it) }
            assertEquals(2, loops.running)
            loops.close()
            for (hosted in all) assertSame(LoopEnd.Closed, hosted.end.await())
            val late = CompletableDeferred<LoopEnd>()
            loops.host(NumberedEcho(9)) { late.complete(it) }
            assertSame(LoopEnd.Closed, late.await())
        }
    }

    /** Binds the address of a link again inside the call that says the link is gone, on the loop's own thread: nothing can come in between. */
    private class BindsAgainAtOnce(
        private val engine: DatagramEngine,
    ) : DatagramMachine by NumberedEcho(16) {
        val again = CompletableDeferred<Opened>()

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) {
            again.complete(engine.open(specOf(on)))
        }
    }

    private fun thePortIsFreeWhenTheMachineHearsIt(close: (DatagramLoop, Opened.Link) -> Unit): TestResult {
        val loops = loops()
        return looped(loops) { _ ->
            val machine = BindsAgainAtOnce(engine)
            val loop = loops.host(machine)
            val opened = openToBindAgain(engine)
            val added = CompletableDeferred<LinkAdded>()
            loop.post { host, _ -> added.complete(host.add(opened.local, opened.link)) }
            assertSame(LinkAdded.Added, added.await())
            close(loop, opened)
            assertIs<Opened.Link>(machine.again.await(), "the port was still held").link.close()
        }
    }

    @Test
    fun aPortIsFreeByTheTimeTheMachineHearsThatItsLoopWasClosed(): TestResult =
        thePortIsFreeWhenTheMachineHearsIt { loop, _ ->
            loop.close()
        }

    @Test
    fun aPortIsFreeByTheTimeTheMachineHearsThatItsLinkWasClosed(): TestResult =
        thePortIsFreeWhenTheMachineHearsIt { _, opened ->
            opened.link.close()
        }

    /** A machine may end itself: it closes the host it was given, and that is its end like any other. */
    @Test
    fun aMachineThatClosesItsOwnHostIsOverAndItsPortIsFree(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val other = loops.echo(7)
            lateinit var own: DatagramHost
            val machine =
                object : DatagramMachine by NumberedEcho(8) {
                    override fun onDatagram(
                        d: Arrived,
                        now: Nanos,
                    ) = own.close(now)
                }
            val end = CompletableDeferred<LoopEnd>()
            val loop = loops.host(machine) { end.complete(it) }
            loop.post { host, _ -> own = host }
            val at = loop.add(engine)
            client.queue(at, bytesOf(1))
            client.flush()
            assertSame(LoopEnd.Closed, end.await())
            val gone = CompletableDeferred<LoopEnd>()
            loop.post(tellsGone { gone.complete(it) })
            assertSame(LoopEnd.Closed, gone.await())
            LinkRig(openOn(engine, specOf(at))).close()
            assertEquals(listOf<Byte>(3, 7), client.exchange(other, 3))
        }
    }

    @Test
    fun aLinkAddedToAHostThatIsClosedStaysItsCallers(): TestResult {
        val loops = loops()
        return looped(loops) { _ ->
            val opened = openOn(engine, specOf(loopback4()))
            val answer = CompletableDeferred<LinkAdded>()
            loops.host(NumberedEcho(9)).post { host, now ->
                host.close(now)
                answer.complete(host.add(opened.local, opened.link))
            }
            assertSame(LinkAdded.HostClosed, answer.await())
            val rig = LinkRig(opened)
            rig.queue(rig.local, bytesOf(4))
            rig.flush()
            assertEquals(listOf<Byte>(4), rig.receive(1).single().second, "the link still carries")
            rig.close()
        }
    }

    @Test
    fun aCommandWhoseGoneThrowsHurtsNoOtherMachine(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val other = loops.echo(10)
            val ended = loops.echo(11)
            ended.loop.close()
            val mine = IllegalStateException("a command that throws when it is told that it did not run")
            val reported = CompletableDeferred<Unit>()
            ended.loop.post(
                tellsGone {
                    when (hearOnThisThread(mine) { reported.complete(Unit) }) {
                        Reports.Heard -> Unit
                        Reports.Printed -> reported.complete(Unit)
                    }
                    throw mine
                },
            )
            reported.await()
            assertSame(LoopEnd.Closed, ended.end.await())
            assertEquals(listOf<Byte>(2, 10), client.exchange(other, 2))
            loops.close()
            assertSame(LoopEnd.Closed, other.end.await())
        }
    }

    /** A machine that says which end it lost, and to whom. */
    private class SaysWhatItLost(
        number: Int,
        private val inner: NumberedEcho = NumberedEcho(number),
    ) : DatagramMachine by inner {
        val lost = Channel<PeerKey>(Channel.UNLIMITED)

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) {
            lost.trySend(on)
        }
    }

    @Test
    fun aMachineHearsThatALinkWasClosedByWhoeverOpenedIt(): TestResult {
        val loops = loops()
        return looped(loops) { _ ->
            val machine = SaysWhatItLost(12)
            val loop = loops.host(machine)
            val opened = openToBindAgain(engine)
            val added = CompletableDeferred<LinkAdded>()
            loop.post { host, _ -> added.complete(host.add(opened.local, opened.link)) }
            assertSame(LinkAdded.Added, added.await())
            opened.link.close()
            assertEquals(opened.local, machine.lost.receive())
            assertEquals(0, loop.ask { it.linkCount })
            LinkRig(openOn(engine, specOf(opened.local))).close()
        }
    }

    /** The system gives the number of a closed descriptor to the next one: letting go of the closed link leaves the new one watched. */
    @Test
    fun aLinkOpenedRightAfterAnotherWasClosedIsHeard(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val machine = SaysWhatItLost(14)
            val loop = loops.host(machine)
            val opened = CompletableDeferred<Opened.Link>()
            loop.post { host, _ ->
                val link = openOn(engine, specOf(loopback4()))
                assertSame(LinkAdded.Added, host.add(link.local, link.link))
                opened.complete(link)
            }
            val first = opened.await()
            val next = CompletableDeferred<PeerKey>()
            loop.post { host, _ ->
                first.link.close()
                val link = openOn(engine, specOf(loopback4()))
                assertSame(LinkAdded.Added, host.add(link.local, link.link))
                next.complete(link.local)
            }
            val at = next.await()
            assertEquals(first.local, machine.lost.receive())
            client.queue(at, bytesOf(6))
            client.flush()
            assertEquals(listOf<Byte>(6, 14), client.receive(1).single().second)
        }
    }

    /** What came before the loop watched the link is a level and not an edge: the next wait reports it, also when the link is added while the loop turns. */
    @Test
    fun aDatagramThatWaitedBeforeItsLinkWasAddedIsHeard(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val early = openOn(engine, specOf(loopback4()))
            client.queue(early.local, bytesOf(8))
            client.flush()
            val late = loops.host(NumberedEcho(17))
            val adds =
                object : DatagramMachine by NumberedEcho(18) {
                    override fun onDatagram(
                        d: Arrived,
                        now: Nanos,
                    ) = late.post { host, _ -> assertSame(LinkAdded.Added, host.add(early.local, early.link)) }
                }
            val at = loops.host(adds).add(engine)
            client.queue(at, bytesOf(1))
            client.flush()
            assertEquals(early.local to listOf<Byte>(8, 17), client.receive(1).single())
        }
    }

    @Test
    fun aHostedLinkThatIsReopenedIsStillHeard(): TestResult {
        val loops = loops()
        return looped(loops) { client ->
            val machine = NumberedEcho(13)
            val loop = loops.host(machine)
            val opened = CompletableDeferred<Opened.Link>()
            loop.post { host, _ ->
                val link = onAPortNoSystemHandsOut { port -> engine.openUnlessHeld(specOf(loopback4(port)), port) }
                assertSame(LinkAdded.Added, host.add(link.local, link.link))
                opened.complete(link)
            }
            val link = opened.await()
            val again = CompletableDeferred<Reopened>()
            loop.post { _, _ -> again.complete(link.paths.reopen()) }
            assertSame(Reopened.SameEndpoint, again.await())
            client.queue(link.local, bytesOf(5))
            client.flush()
            assertEquals(listOf<Byte>(5, 13), client.receive(1).single().second)
            assertEquals(0, loop.ask { machine.lost })
        }
    }

    /** The memory of the loop's machines cannot be freed: its poller is closed all the same, and the close does not say that all is back. */
    @Test
    fun whatCannotBeGivenBackIsReportedAndTheRestIsGivenBack(): TestResult =
        runTest {
            val mine = IllegalStateException("cannot be freed")
            val factory =
                object : BufferFactory by linkTestFactory {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer =
                        object : PlatformBuffer by linkTestFactory.allocate(size, byteOrder) {
                            override fun freeNativeMemory() = throw mine
                        }
                }
            val bodies = ArrayList<() -> Unit>()
            var pollersClosed = 0
            val real = waitingFor(engine)
            val counted =
                object : LoopWaiting by real {
                    override val poller =
                        object : Poller by real.poller {
                            override fun close() {
                                pollersClosed++
                                real.poller.close()
                            }
                        }
                }
            val loops =
                SharedLinkLoops(engine, clock, factory, makeWaiting = { counted }, startThread = {
                    _,
                    body,
                    ->
                    bodies += body
                }, settlesOn = { it() })
            val told = ArrayList<LoopEnd>()
            loops.host(NumberedEcho(1)) { told += it }
            loops.close()
            loops.host(NumberedEcho(2)) { told += it }
            hearOnThisThread(mine) { }
            bodies.single()()
            assertEquals(listOf<LoopEnd>(LoopEnd.Closed, LoopEnd.Closed), told)
            assertEquals(1, pollersClosed)
            val left = assertIs<ShutdownReport.Incomplete>(loops.close(Shutdown.Immediate)).unfinished
            for (u in left) assertSame(mine, assertIs<End.Threw>(assertIs<UnfinishedWhy.CloseFailed>(u.why).failure).cause)
        }

    private fun tellsGone(told: (LoopEnd) -> Unit) =
        object : LoopCommand {
            override fun run(
                host: DatagramHost,
                now: Nanos,
            ) = error("it ran after the end")

            override fun gone(how: LoopEnd) = told(how)
        }

    /** Time is the test's: the machine asks to be called at a time, and is called when the clock has reached it and never before. */
    @Test
    fun aMachineIsCalledAtTheTimeItAskedForAndNotBefore(): TestResult {
        val time = HeldClock()
        val loops = loops(clock = time)
        return looped(loops) { _ ->
            val calls = ArrayList<Long>()
            val timer =
                object : DatagramMachine by NumberedEcho(0) {
                    override fun onFlush(
                        out: DatagramOutlet,
                        now: Nanos,
                    ): DatagramWake {
                        calls += now.raw
                        return DatagramWake.at(Nanos(DUE))
                    }
                }
            loops.host(timer)
            val other = loops.host(NumberedEcho(1))
            // Read through the other machine, on the same thread: a command to this one would be news, and a call of its own.
            // The first question may run in the pass both were put on, before either was flushed; the second one cannot.
            other.ask { }
            assertEquals(listOf(0L), other.ask { calls.toList() }, "its first flush")
            time.nanos = DUE - 1
            other.ask { }
            assertEquals(listOf(0L), other.ask { calls.toList() }, "one nanosecond early it is not called")
            // The clock moves inside a pass that began before the time was due, and each question is asked in the pass before the one it runs in. A pass
            // runs its commands ahead of its machines: the first question runs in the pass that finds the machine due, the second after its call.
            val answer = CompletableDeferred<List<Long>>()
            other.post { _, _ ->
                time.nanos = DUE
                other.post { _, _ -> other.post { _, _ -> answer.complete(calls.toList()) } }
            }
            assertEquals(listOf(0L, DUE), answer.await(), "due, it is called once")
        }
    }

    private class HeldClock : Clock {
        @Volatile
        var nanos = 0L

        override fun now(): Nanos = Nanos(nanos)

        override suspend fun sleepUntil(time: Nanos) = error("nothing sleeps on this clock")
    }

    private companion object {
        /** Far beyond the test: a loop that waited for it really would never answer. */
        const val DUE = 3_600_000_000_000L
    }
}
