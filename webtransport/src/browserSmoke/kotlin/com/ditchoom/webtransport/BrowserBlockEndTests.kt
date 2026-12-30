@file:OptIn(
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.webtransport

import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.BidiConnection
import com.ditchoom.io.testkit.contract.BidiStreamsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.StreamsTransportContract
import com.ditchoom.io.testkit.contract.StreamsTransportRig
import com.ditchoom.io.testkit.contract.UniConnection
import com.ditchoom.io.testkit.contract.UniStreamsContract
import com.ditchoom.io.write
import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

// The page's side is in memory ([PagePair]), so these run on node: no browser is needed for what the library itself decides.

private fun PagePair.close() {
    // The close of a page does not wait.
    CoroutineScope(EmptyCoroutineContext).launch(start = CoroutineStart.UNDISPATCHED) { local.close() }
}

/** The browser session's openers answer the contract every engine's do. */
class BrowserBidiStreamsContractTests :
    BidiStreamsContract<WebTransportStream>(
        ContractFactory { PagePair().let { BidiConnection(it.local, it.remote, {}, it::close) } },
    )

class BrowserUniStreamsContractTests :
    UniStreamsContract<WebTransportSendStream, WebTransportReceiveStream>(
        ContractFactory { PagePair().let { UniConnection(it.local, it.remote, {}, it::close) } },
    )

/** A transport over a page's streams answers the contract QUIC's and the native WebTransport's do. */
class BrowserStreamsTransportContractTests :
    StreamsTransportContract<WebTransportAppErrorCode, WebTransportStream>({ memory ->
        ContractFactory {
            val pages = PagePair(TransportConfig.Default.withBufferFactory(memory))
            pages.near.oneAtATime = true
            StreamsTransportRig(pages.local.streamTransport(), pages.remote, { WebTransportAppErrorCode(it.toUInt()) }) {
                pages.remote.close(WebTransportAppErrorCode(1u), "over").let { }
            }
        }
    })

/** What a browser stream does when the block that has it is cancelled while a call of it waits for the page. */
class BrowserBlockEndTests {
    private fun onEventLoop(block: suspend CoroutineScope.() -> Unit): TestResult =
        recordedTest { withContext(Dispatchers.Default) { block() } }

    private suspend fun PagePair.opened(): WebTransportStream = assertIs<StreamOpen.Opened<WebTransportStream>>(local.open()).stream

    private fun Arrival<WebTransportStream>.stream() = assertIs<Arrival.Confirmed<WebTransportStream>>(this).stream

    /** Runs [block] for one stream, whose peer does not take what [holds] names, and cancels it there; the end the opener reads, and its bytes. */
    private suspend fun CoroutineScope.cancelledAt(
        holds: (PagePipe) -> Unit,
        block: suspend (WebTransportStream) -> Unit,
    ): Pair<Int, Failure> {
        val pages = PagePair()
        val stream = pages.opened()
        holds(
            pages.near.opened
                .single()
                .second,
        )
        val waits = CompletableDeferred<Unit>()
        val accept =
            launch {
                pages.remote.acceptEach {
                    launch {
                        // After the block's own steps, which end in a wait.
                        repeat(TURNS) { yield() }
                        waits.complete(Unit)
                    }
                    block(it.stream())
                }
            }
        waits.await()
        accept.cancelAndJoin()
        var bytes = 0
        val end = stream.readEach { bytes += remaining.also { skip() } }
        return bytes to end
    }

    /** WebTransport's codes have 32 bits: a machine's larger one is thrown, never sent as another number. */
    @Test
    fun aCodeOfMoreThan32BitsIsThrownAndTheStreamResetWithNone() =
        onEventLoop {
            val pages = PagePair()
            val ended = CompletableDeferred<Failure>()
            val accept = launch { pages.remote.acceptEach { ended.complete(it.stream().readEach { skip() }) } }
            val session = Session(AbortsAtOnce, Limits.Default, Reconnect.Never)
            assertEquals(1L shl 32, assertFailsWith<CodeOutOfRange> { session.runOn(pages.local.streamTransport()) }.wire)
            assertEquals(WebTransportAppErrorCode.None.end, assertIs<End.PeerReset>(ended.await()).code)
            accept.cancelAndJoin()
        }

    private object AbortsAtOnce : Machine, MachineFactory {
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
        ): Next = Next.abort(RawCode(1L shl 32))

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    @Test
    fun aFinishThatWaitsForThePageIsKept() =
        onEventLoop {
            val (bytes, end) =
                cancelledAt({ it.closes = CompletableDeferred() }) {
                    it.write { writeInt(7) }.fold({ }, { why -> error("$why") })
                    it.closeWrite()
                    error("the finish did not wait")
                }
            assertEquals(4, bytes)
            assertSame<Failure>(End.PeerFinished, end)
        }

    /** The page takes the write late, and the finish waits behind it: the direction ends once it did. */
    @Test
    fun aFinishThatWaitsBehindAWriteIsDoneOnceThePageTookIt() =
        onEventLoop {
            val pages = PagePair()
            val stream = pages.opened()
            val held = CompletableDeferred<Unit>()
            pages.near.opened
                .single()
                .second.takes = held
            val finishing = CompletableDeferred<Unit>()
            val accept =
                launch {
                    pages.remote.acceptEach {
                        it.stream().queue(7, Number).fold({ }, { why -> error("$why") })
                        finishing.complete(Unit)
                        it.stream().closeWrite()
                    }
                }
            finishing.await()
            accept.cancel()
            repeat(TURNS) { yield() }
            held.complete(Unit)
            var bytes = 0
            assertSame<Failure>(End.PeerFinished, stream.readEach { bytes += remaining.also { skip() } })
            assertEquals(4, bytes)
            accept.join()
        }

    @Test
    fun aWriteThatWaitsForThePageIsNotTheStreamsEnd() =
        onEventLoop {
            val (_, end) =
                cancelledAt({ it.takes = CompletableDeferred() }) {
                    it.write { writeInt(7) }
                    error("the write did not wait")
                }
            assertIs<End.PeerReset>(end)
        }

    /** A read that is cancelled leaves what the page reads for it to the next read. */
    @Test
    fun aCancelledReadLosesNoBytes() =
        onEventLoop {
            val pages = PagePair()
            val near = pages.opened()
            val seen = CompletableDeferred<Int>()
            val accept =
                launch {
                    pages.remote.acceptEach {
                        val stream = it.stream()
                        val read = launch { stream.read { error("nothing was written yet") } }
                        repeat(TURNS) { yield() }
                        read.cancelAndJoin()
                        near.write { writeInt(7) }.fold({ }, { why -> error("$why") })
                        seen.complete(stream.read { readInt() }.fold({ int -> int }, { why -> error("$why") }))
                    }
                }
            assertEquals(7, seen.await())
            accept.cancelAndJoin()
        }

    /** An accept that is cancelled leaves the stream its page reads for it to the next accept. */
    @Test
    fun aCancelledAcceptLosesNoStream() =
        onEventLoop {
            val pages = PagePair()
            val first = launch { pages.remote.acceptEach { error("no stream was opened yet") } }
            repeat(TURNS) { yield() }
            first.cancelAndJoin()
            pages.opened()
            val seen = CompletableDeferred<Unit>()
            val second =
                launch {
                    pages.remote.acceptEach {
                        seen.complete(Unit)
                        awaitCancellation()
                    }
                }
            seen.await()
            second.cancelAndJoin()
        }

    /** The page makes the stream after its opener left: the peer gets it, and its end at once. */
    @Test
    fun anOpenThatIsCancelledEndsTheStreamThePageMakes() =
        onEventLoop {
            val pages = PagePair()
            val room = CompletableDeferred<Unit>()
            pages.near.opens = room
            val opens = listOf(launch { pages.local.open() }, launch { pages.local.openUni() })
            repeat(TURNS) { yield() }
            opens.forEach { it.cancelAndJoin() }
            room.complete(Unit)
            bothEndAtThePeer(pages)
        }

    @Test
    fun anOpenThatRanOutOfTimeEndsTheStreamThePageMakes() =
        onEventLoop {
            val pages = PagePair()
            val room = CompletableDeferred<Unit>()
            pages.near.opens = room
            assertSame(StreamNotOpened.DeadlinePassed, pages.local.open(Deadline.Within(1.milliseconds)))
            assertSame(StreamNotOpened.DeadlinePassed, pages.local.openUni(Deadline.Within(1.milliseconds)))
            room.complete(Unit)
            bothEndAtThePeer(pages)
        }

    /** The one stream of each kind that reaches the far page is reset, and the bidirectional one takes nothing. */
    private suspend fun CoroutineScope.bothEndAtThePeer(pages: PagePair) {
        val bidi = CompletableDeferred<Failure>()
        val uni = CompletableDeferred<Failure>()
        val taken = CompletableDeferred<Failure>()
        val accepts =
            listOf(
                launch {
                    pages.remote.acceptEach {
                        val stream = it.stream()
                        bidi.complete(stream.readEach { error("nothing was written") })
                        stream.write { writeInt(7) }.fold({ error("the opener reads") }, { why -> taken.complete(why) })
                    }
                },
                launch {
                    pages.remote.acceptUniEach {
                        val stream = assertIs<Arrival.Confirmed<WebTransportReceiveStream>>(it).stream
                        uni.complete(stream.readEach { error("nothing was written") })
                    }
                },
            )
        assertIs<End.PeerReset>(bidi.await())
        assertIs<End.PeerReset>(uni.await())
        taken.await()
        accepts.forEach { it.cancelAndJoin() }
    }

    private companion object {
        /** Turns of the event loop that no path here needs as many of. */
        const val TURNS = 20
    }
}
