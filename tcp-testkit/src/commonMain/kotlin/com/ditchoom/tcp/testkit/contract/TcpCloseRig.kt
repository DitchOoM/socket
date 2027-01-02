package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.io.testkit.contract.ContractFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What the report of a close can say of the bytes that were handed to the system, for the engine a [TcpCloseRig] runs. */
sealed interface CloseSees {
    /** The engine sees what arrived (the test kit's fake network): a close that lost nothing reports `Clean.Confirmed`, exactly. */
    data object Arrivals : CloseSees

    /**
     * The engine can never see what arrived (JVM, Android, Node: no acknowledgement counter): a close that lost nothing reports
     * `Clean.HandedOver(1)`, exactly. `Confirmed` here would say something nobody saw.
     */
    data object Never : CloseSees

    /**
     * The engine may or may not see what arrived, per close (Linux and Apple, once their counter can no longer be read): a close that lost
     * nothing reports `Clean`, either leaf, or (the kernel's queue still holding the last bytes at the FIN) an entry that says `notSent = 0`. Never unsent bytes.
     */
    data object MayNot : CloseSees
}

/** What a connection the rig broke ends with, read by the peer's side of the connection that waits in a close. */
sealed interface BrokenEnds {
    /** The peer's reset: the only way two ends on one machine's loopback are broken. */
    data object Reset : BrokenEnds

    /** The path lost the connection: [com.ditchoom.outcome.End.Lost]. */
    data object Lost : BrokenEnds
}

/** What a graceful close does after the last byte of ours is out. */
sealed interface CloseDrains {
    /** The close is not over until the peer's own end, or the goodbye's limit: a reset that comes meanwhile ends the wait, and the report says the peer was gone. */
    data object UntilThePeersEnd : CloseDrains

    /**
     * The close is over once what was owed left and the FIN is out (the JVM and Android selector loop, epoll, the test kit's fake network): the
     * seat reads and drops what the peer still sends in the background, and a reset after the close returned is no part of it.
     */
    data object NotAtAll : CloseDrains
}

/**
 * What [TcpCloseContract] needs of an engine besides its pairs: how a test runs on it, and what it can see. An engine under test is
 * run with [RealEngineRig] over its own factory of pairs; the test kit's fake network has its own in `:tcp`'s tests.
 */
interface TcpCloseRig {
    val sees: CloseSees

    /** Whether a close waits for the peer's end once nothing of ours is owed. */
    val drains: CloseDrains

    /** What breaking the connection ([breakTheConnection]) ends the waiting side's reads with. */
    val brokenEnds: BrokenEnds

    /** How many bytes a write must be for the peer that takes nothing to leave some of it owed (the size of a socket's buffers and more). */
    val unreadBytes: ByteCount get() = 64.MiB

    /** Runs [body] the way this engine's tests run: on real time for a real engine, on the test's virtual time for a fake. */
    fun run(body: suspend CoroutineScope.(pairs: ContractFactory<TcpPair>) -> Unit): TestResult

    /** From now the peer of [pair]'s client takes nothing it is sent: a real peer does that by not reading, a fake is told to hold its sends. */
    suspend fun peerStopsTaking(pair: TcpPair)

    /** Returns once what was queued to a peer that takes nothing has filled what the system holds, and the rest stays owed: real time for a real engine, none for a fake. */
    suspend fun untilWritesAreStuck()

    /**
     * [untilWritesAreStuck] for a rig that can check its precondition: [queueing] is the job that queues messages, [queued] how many it got
     * the library to take so far. A real engine returns once [queued] stopped moving with [queueing] still waiting at the library's limit (so
     * bytes ARE owed), and fails when the system took everything (nothing is owed, and the case would mean nothing). The default waits as
     * [untilWritesAreStuck] does.
     */
    suspend fun untilTheQueueIsFull(
        queueing: Job,
        queued: () -> Long,
    ) = untilWritesAreStuck()

    /** The connection of [pair] is broken from the outside: the peer resets it, or the path loses it. */
    suspend fun breakTheConnection(pair: TcpPair)
}

/** An engine of this platform, its pairs made by [pairs]: a peer that does not read simply does not read, and a break is the peer's reset. */
class RealEngineRig(
    private val pairs: ContractFactory<TcpPair>,
    override val sees: CloseSees = CloseSees.MayNot,
    override val drains: CloseDrains = CloseDrains.NotAtAll,
) : TcpCloseRig {
    override val brokenEnds: BrokenEnds get() = BrokenEnds.Reset

    override fun run(body: suspend CoroutineScope.(pairs: ContractFactory<TcpPair>) -> Unit): TestResult =
        runTcpContract(pairs) { body(pairs) }

    override suspend fun peerStopsTaking(pair: TcpPair) = Unit

    /** The system's buffers fill in a blink on loopback; this is long beside it, and short beside a test's limit. */
    override suspend fun untilWritesAreStuck() = delay(500.milliseconds)

    /** Polls, and never trusts a fixed wait: a slow machine, or a system whose buffers take more than [unreadBytes], is said, not passed over. */
    override suspend fun untilTheQueueIsFull(
        queueing: Job,
        queued: () -> Long,
    ) {
        var last = -1L
        var still = 0
        var polls = 0
        while (still < STILL_POLLS) {
            delay(POLL)
            assertFalse(
                queueing.isCompleted,
                "the system took all ${queued()} queued messages: nothing is owed to the peer that does not read, so this case means nothing here (raise unreadBytes)",
            )
            val now = queued()
            if (now == last && now > 0L) still++ else still = 0
            last = now
            assertTrue(++polls < MOST_POLLS, "the queue never stopped moving after $polls polls (queued $now)")
        }
    }

    private companion object {
        val POLL = 100.milliseconds
        const val STILL_POLLS = 5
        const val MOST_POLLS = 600
    }

    override suspend fun breakTheConnection(pair: TcpPair) = pair.accepted.abort()
}
