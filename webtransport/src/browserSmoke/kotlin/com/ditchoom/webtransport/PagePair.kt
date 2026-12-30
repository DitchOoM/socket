@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred

/** One direction of a stream between two pages, with the reasons a real page's reader and writer are rejected with. */
internal class PagePipe {
    private val arrived = ArrayList<BrowserChunk>()
    private var news = CompletableDeferred<Unit>()
    private var cut: BrowserStreamRejection? = null
    private var stopped: BrowserStreamRejection? = null
    private var cancelled = false
    private var sessionOver = false

    /** Done once nothing more crosses: finished, aborted, cancelled, or the session is over. */
    val over = CompletableDeferred<Unit>()

    /** The session ended under the stream: what arrived is still read, then its reads and writes are rejected. */
    fun sessionEnds() {
        sessionOver = true
        over.complete(Unit)
        told()
    }

    /** What a finish waits for, as a peer that reads slowly makes it. */
    var closes = CompletableDeferred(Unit)

    /** What a write waits for. */
    var takes = CompletableDeferred(Unit)

    private fun told() {
        news.complete(Unit)
    }

    val writer =
        object : BrowserWriter {
            override suspend fun write(bytes: ReadBuffer) {
                stopped?.let { throw BrowserRejected(it) }
                if (sessionOver) throw BrowserRejected(BrowserStreamRejection.SessionEnded)
                val from = bytes.position()
                val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
                copy.write(bytes)
                copy.resetForRead()
                bytes.position(from)
                arrived += BrowserChunk.Bytes(copy)
                told()
                takes.await()
            }

            override suspend fun close() {
                arrived += BrowserChunk.Done
                over.complete(Unit)
                told()
                closes.await()
            }

            override fun abort(code: UInt) {
                cut = BrowserStreamRejection.PeerAborted(code)
                over.complete(Unit)
                told()
            }
        }

    val reader =
        object : BrowserReader {
            override suspend fun read(): BrowserChunk {
                while (true) {
                    cut?.let { throw BrowserRejected(it) }
                    if (cancelled) return BrowserChunk.Done
                    if (arrived.isNotEmpty()) return arrived.removeAt(0)
                    if (sessionOver) throw BrowserRejected(BrowserStreamRejection.SessionEnded)
                    news = CompletableDeferred()
                    news.await()
                }
            }

            override fun cancel(code: UInt) {
                stopped = BrowserStreamRejection.PeerAborted(code)
                cancelled = true
                over.complete(Unit)
                told()
            }
        }
}

/** One of two pages whose sessions reach each other. */
internal class MemoryPage : BrowserPage {
    lateinit var peer: MemoryPage
    private val ended = CompletableDeferred<BrowserClosed>()

    /** What an open waits for, as a peer whose stream limit is reached makes it. */
    var opens = CompletableDeferred(Unit)

    /** Whether the peer allows one stream at a time: the page then makes the next once both directions of the last are over. */
    var oneAtATime = false

    /** The pipes this page opened streams with, its own direction first. */
    val opened = ArrayList<Pair<PagePipe, PagePipe>>()

    /** The streams of one kind, read through promises as a page's reader is. */
    class Incoming<S> : BrowserIncoming<S> {
        private val waiting = ArrayList<S>()
        private var over = false
        private var asked: CompletableDeferred<BrowserArrival<S>>? = null
        private val pending = PendingRead { CompletableDeferred<BrowserArrival<S>>().also { asked = it }.also { answer() } }

        override suspend fun next(): BrowserArrival<S> = pending.taken { it.await() }

        fun arrives(stream: S) {
            waiting += stream
            answer()
        }

        fun ends() {
            over = true
            answer()
        }

        private fun answer() {
            val to = asked ?: return
            when {
                waiting.isNotEmpty() -> to.complete(BrowserArrival.Stream(waiting.removeAt(0)))
                over -> to.complete(BrowserArrival.NoMore)
                else -> return
            }
            asked = null
        }
    }

    override val bidi = Incoming<BrowserBidi>()
    override val uni = Incoming<BrowserReader>()

    override val subprotocol: WebTransportSubprotocol get() = WebTransportSubprotocol.None

    /** What the other side asks for a drain with. */
    val drains = CompletableDeferred<Unit>()

    override suspend fun draining() = drains.await()

    override suspend fun closed(): BrowserClosed = ended.await()

    /** The browser lost the session's connection. */
    fun loses() {
        ended.completeExceptionally(IllegalStateException("the connection was lost"))
    }

    override suspend fun openBidi(): BrowserBidi {
        opens.await()
        while (oneAtATime) {
            val (sent, answered) = opened.firstOrNull { (a, b) -> !a.over.isCompleted || !b.over.isCompleted } ?: break
            sent.over.await()
            answered.over.await()
        }
        check(!ended.isCompleted) { "the session is closed" }
        val out = PagePipe()
        val back = PagePipe()
        opened += out to back
        peer.bidi.arrives(BrowserBidi(back.writer, out.reader))
        return BrowserBidi(out.writer, back.reader)
    }

    override suspend fun openUni(): BrowserWriter {
        opens.await()
        check(!ended.isCompleted) { "the session is closed" }
        val out = PagePipe()
        peer.uni.arrives(out.reader)
        return out.writer
    }

    override fun close(
        code: UInt,
        reason: String,
    ) {
        for (page in listOf(this, peer)) {
            page.ended.complete(BrowserClosed(code, reason))
            for ((sent, answered) in page.opened) {
                sent.sessionEnds()
                answered.sessionEnds()
            }
            page.bidi.ends()
            page.uni.ends()
        }
    }
}

/** The sessions of two pages: what one opens the other accepts. */
internal class PagePair(
    config: TransportConfig = TransportConfig.Default,
) {
    val near = MemoryPage()
    val far = MemoryPage()
    val local: BrowserWebTransportSession
    val remote: BrowserWebTransportSession

    init {
        near.peer = far
        far.peer = near
        local = BrowserWebTransportSession(near, NoDatagrams, config)
        remote = BrowserWebTransportSession(far, NoDatagrams, config)
    }
}

/** These pages are asked for streams only. */
private object NoDatagrams : Datagrams.OnePeer {
    override val peer = SocketAddress(IpAddress.V4(0), Port(443))
    override val maxPayload: ByteCount get() = 0.bytes
    override val isOpen: Boolean get() = false
    override val delivery: DatagramDelivery get() = DatagramDelivery.Deduplicated

    override fun send(payload: ReadBuffer): DatagramSend = DatagramSend.Dropped.Closed

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = DatagramReceipt.Closed()

    override fun close() = Unit
}
