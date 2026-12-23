@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    ExperimentalSansIoApi::class,
    InternalSansIoApi::class,
    InternalIoApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.drive
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkMoves
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.tcp.testkit.contract.TcpPair
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One buffer, larger than anything a socket buffers, sent to a peer that reads nothing: this platform's engine tells what it took of it,
 * which is some and not all, long before the write of the whole could be over. Then the peer reads, and all of it is told as taken.
 */
abstract class UploadMovesSuite(
    private val pairs: ContractFactory<TcpPair>,
) {
    private class OneBody(
        private val body: PlatformBuffer,
    ) : MachineFactory,
        Machine {
        private var isSent = false

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = this

        override fun verdict(end: Failure): Failure = end

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.More

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (!isSent) {
                isSent = true
                assertEquals(Put.Taken, out.link(byteSegmentsOfChunk(body), Mark.None))
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    @Test
    fun aBodyInOneBufferIsToldAsThePeerTakesIt() =
        runTest {
            try {
                val pair = pairs.create()
                // Real time: what is waited for is the platform's.
                withContext(Dispatchers.Default) { sendTo(pair) }
            } finally {
                pairs.dispose()
            }
        }

    private suspend fun sendTo(pair: TcpPair) =
        coroutineScope {
            val body = BufferFactory.Default.allocate(BODY.bytes)
            body.position(BODY)
            body.resetForRead()
            val someTaken = CompletableDeferred<Long>()
            val allTaken = CompletableDeferred<Long>()
            val session = Session(OneBody(body), Limits.Default, Reconnect.Never)
            session.watchMoves(
                object : LinkMoves {
                    override fun arrived() = Unit

                    override fun left(
                        written: Long,
                        taken: Long,
                    ) {
                        if (taken > 0) someTaken.complete(taken)
                        if (taken == written) allTaken.complete(taken)
                    }
                },
            )
            val run =
                launch {
                    drive(
                        ByteStreamLink(pair.client),
                        session.driven,
                        MonotonicClock,
                        Limits.Default,
                        (64 * 1024).bytes,
                        BufferFactory.Default,
                    )
                }
            val some = someTaken.await()
            assertTrue(some < BODY, "a peer that read nothing took $some of $BODY")
            assertTrue(!allTaken.isCompleted, "all of it was taken by a peer that read nothing")
            val peer =
                launch {
                    var got = 0
                    pair.accepted
                        .readEach {
                            got += remaining
                            skip()
                        }.let { }
                }
            assertEquals(BODY.toLong(), allTaken.await())
            peer.cancelAndJoin()
            run.cancelAndJoin()
        }

    private companion object {
        const val BODY = 32 * 1024 * 1024
    }
}

class TcpUploadMovesTests : UploadMovesSuite(LoopbackPairs(tls = false))
