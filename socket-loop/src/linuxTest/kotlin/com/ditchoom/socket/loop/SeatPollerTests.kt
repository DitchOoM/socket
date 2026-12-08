@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.loop

import com.ditchoom.socket.loop.edge.PollRefused
import com.ditchoom.socket.loop.edge.SeatedClosed
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.AF_UNIX
import platform.posix.SOCK_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.socketpair
import platform.posix.write
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** epoll under a loop: what it reports, when it wakes, and whose descriptor it names. */
class SeatPollerTests {
    private val opened = ArrayList<Int>()

    /** Two connected non-blocking ends. */
    private fun pair(): Pair<Int, Int> =
        memScoped {
            val ends = allocArray<IntVar>(2)
            check(socketpair(AF_UNIX, (SOCK_STREAM or SOCK_NONBLOCK).convert(), 0, ends) == 0)
            opened += ends[0]
            opened += ends[1]
            ends[0] to ends[1]
        }

    private fun ref(
        fd: Int,
        letGo: () -> Unit = {},
    ) = SocketRef(letGo) { PollHandle.Descriptor(fd) }

    private fun sendByte(fd: Int) = check(write(fd, "x".cstr, 1u) == 1L)

    @AfterTest
    fun closeAll() = opened.forEach { close(it) }

    private fun SeatPoller.look(
        ready: ReadyTokens,
        within: Long = 0L,
    ): WakeCause {
        val now = Nanos(monotonicNanos())
        return await(NextDue.at(now.value + within), ready, now)
    }

    @Test
    fun aReadySocketIsReportedByItsTokenUntilItsInterestGoes() {
        val (a, b) = pair()
        val poller = SeatPoller()
        val ready = ReadyTokens(8)
        val key = poller.seat(ref(a), Ops.READ, 7)
        poller.look(ready)
        assertEquals(0, ready.count)
        sendByte(b)
        repeat(2) {
            assertEquals(WakeCause.Readable, poller.look(ready))
            assertEquals(1, ready.count)
            assertEquals(7, ready.tokenAt(0))
            assertEquals(Ops.READ, ready.opsAt(0))
        }
        key.interest = 0
        poller.look(ready)
        assertEquals(0, ready.count)
        key.interest = Ops.READ or Ops.WRITE
        poller.look(ready)
        assertEquals(Ops.READ or Ops.WRITE, ready.opsAt(0))
        poller.close()
    }

    /** epoll reports a hang-up whatever the interest is: without interest it must not spin the loop. */
    @Test
    fun aHungUpSocketNobodyWaitsOnDoesNotSpinTheLoop() {
        val (a, b) = pair()
        val poller = SeatPoller()
        val ready = ReadyTokens(8)
        val key = poller.seat(ref(a), Ops.READ, 0)
        close(b)
        opened -= b
        poller.look(ready)
        assertEquals(Ops.READ, ready.opsAt(0))
        key.interest = 0
        val waited = measureTime { repeat(6) { poller.look(ready, 50.milliseconds.inWholeNanoseconds) } }
        assertEquals(0, ready.count)
        assertTrue(waited >= 200.milliseconds, "six waits of 50 ms took $waited")
        poller.close()
    }

    /** The wake lands between the loop's last look and its wait: the wait must end at once, and only that one. */
    @Test
    fun aWakeBeforeTheWaitEndsIt() {
        val poller = SeatPoller()
        val ready = ReadyTokens(8)
        poller.wake()
        poller.wake()
        val woken = measureTime { poller.await(NextDue.None, ready, Nanos(monotonicNanos())) }
        assertTrue(woken < 5.seconds)
        val undisturbed = measureTime { poller.look(ready, 60.milliseconds.inWholeNanoseconds) }
        assertTrue(undisturbed >= 60.milliseconds, "a wake already taken ended a later wait after $undisturbed")
        poller.close()
        poller.wake()
        poller.close()
    }

    @Test
    fun aDeadlineIsNeverEarly() {
        val poller = SeatPoller()
        val ready = ReadyTokens(8)
        for (nanos in longArrayOf(1L, 400_000L, 1_000_001L, 7_300_000L)) {
            val took = measureTime { poller.look(ready, nanos) }
            assertTrue(took.inWholeNanoseconds >= nanos, "$nanos ns waited $took")
        }
        poller.close()
    }

    @Test
    fun aDescriptorIsLetGoOnceWhenItsSeatEnds() {
        val (a, b) = pair()
        val poller = SeatPoller()
        var letGo = 0
        val key = poller.seat(ref(a) { letGo++ }, Ops.READ, 0)
        poller.seat(ref(b) { letGo += 10 }, Ops.READ, 1)
        assertEquals(0, poller.unseat(key))
        poller.unseat(key)
        assertEquals(1, letGo)
        assertEquals(false, key.isValid)
        poller.close()
        assertEquals(11, letGo, "a poller that closes lets go of what is still seated")
        poller.unseat(key)
        assertEquals(11, letGo)
    }

    @Test
    fun aDescriptorTheKernelRefusesIsLetGo() {
        val poller = SeatPoller()
        var letGo = 0
        assertFailsWith<PollRefused> { poller.seat(ref(NO_SUCH_DESCRIPTOR) { letGo++ }, Ops.READ, 0) }
        assertEquals(1, letGo)
        assertFailsWith<SeatedClosed> { poller.seat(SocketRef { PollHandle.NotPolled }, Ops.READ, 0) }
        poller.close()
    }

    private abstract class Seat : ChannelSeat {
        lateinit var key: SeatKey

        override fun loopStopped(end: LoopStopped) = Unit
    }

    private class Task(
        private val body: (ChannelLoop) -> Unit,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = body(loop)

        override fun gone(end: LoopStopped) = Unit
    }

    /**
     * Two connections are ready in one wait. The first one's turn ends the second, and a new connection takes the
     * second's token, on the second's closed and reused number: the second's readiness must not reach it.
     */
    @Test
    fun readinessOfAClosedConnectionNeverReachesTheOneThatTookItsTokenAndNumber() =
        runBlocking {
            val loop = ChannelLoop("stale-token")
            loop.start()
            val strangers = AtomicInt(0)
            val swapped = CompletableDeferred<Unit>()
            val ends = List(2) { pair() }
            ends.forEach { sendByte(it.second) }
            loop.submit(
                Task { on ->
                    val seats = ArrayList<Seat>()
                    val fds = ends.map { it.first }
                    for (i in 0..1) {
                        seats +=
                            object : Seat() {
                                override fun ready(ops: Int) {
                                    if (swapped.isCompleted) return
                                    key.interest = 0
                                    on.detach(seats[1 - i].key)
                                    val reused = fds[1 - i]
                                    close(reused)
                                    opened -= reused
                                    val (fresh, _) = pair()
                                    check(fresh == reused) { "the number was not reused: $fresh, $reused" }
                                    val stranger =
                                        object : Seat() {
                                            override fun ready(ops: Int) {
                                                strangers.incrementAndGet()
                                            }
                                        }
                                    stranger.key = on.attach(ref(fresh), Ops.READ, stranger)
                                    swapped.complete(Unit)
                                }
                            }
                    }
                    seats.forEachIndexed { i, seat -> seat.key = on.attach(ref(fds[i]), Ops.READ, seat) }
                },
            )
            withTimeout(5.seconds) { swapped.await() }
            // The pass that swapped them has ended once the loop has run something more.
            repeat(2) {
                val passed = CompletableDeferred<Unit>()
                loop.submit(Task { passed.complete(Unit) })
                withTimeout(5.seconds) { passed.await() }
            }
            delay(20)
            assertEquals(0, strangers.value)
        }

    private companion object {
        const val NO_SUCH_DESCRIPTOR = 1_000_000
    }
}
