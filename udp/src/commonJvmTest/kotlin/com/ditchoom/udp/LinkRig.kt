@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ChannelWait
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.Put
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** The loopback v4 address, on [port] (zero: the system chooses). */
internal fun loopback4(port: Int = 0): PeerKey = PeerKey.v4(port, 0x7F000001L)

/** The loopback v6 address, on [port]. */
internal fun loopback6(port: Int = 0): PeerKey = PeerKey.v6(port, 0L, 1L)

internal fun specOf(
    local: PeerKey,
    peering: Peering = Peering.Unconnected,
    buffers: SocketBufferSizes = SocketBufferSizes.PlatformDefault,
    binding: NetworkBinding = NetworkBinding.DefaultRoute,
    share: PortShare = PortShare.Alone,
) = LinkSpec(local, peering, binding, share, buffers, UdpBatching.OneDatagramPerCall, Fragmentation.Allowed)

/** Opens a link on [engine] or fails the test with what the engine said. */
internal fun openOn(
    engine: DatagramEngine,
    spec: LinkSpec,
): Opened.Link =
    when (val opened = engine.open(spec)) {
        is Opened.Link -> opened
        is Opened.Refused -> fail("the engine refused ${spec.local}: ${opened.refusal}")
    }

/**
 * One link as a loop uses it: its own inbox and outbox from the default factory, and a selector that waits on the link's
 * [LinkWaits.Channel]. A wait ends on the event, never on a sleep; [boundMillis] only turns a wait that would never end into
 * a failed test.
 */
internal class LinkRig(
    val opened: Opened.Link,
    slots: Int = 8,
    slotBytes: Int = 1500,
    private val boundMillis: Long = 30_000,
) {
    val link: DatagramLink = opened.link
    val local: PeerKey = opened.local
    val inbox = DatagramInbox(BufferFactory.Default, slots, slotBytes)
    val outbox = DatagramOutbox(link, BufferFactory.Default, slots, slotBytes)
    private val selector: Selector = Selector.open()
    private var key: SelectionKey

    init {
        val waits = link.waits
        assertIs<LinkWaits.Channel>(waits)
        key = selectableOf(waits.channel).register(selector, SelectionKey.OP_READ)
    }

    /**
     * Re-opens the link's socket as the loop does: out of the selector first (a channel registered with a selector is not
     * really closed until it is deregistered, and the new one binds the same port), then back in on the new channel.
     */
    fun reopen(): Reopened {
        key.cancel()
        selector.selectNow()
        val result = opened.paths.reopen()
        val waits = link.waits as LinkWaits.Channel
        key = selectableOf(waits.channel).register(selector, SelectionKey.OP_READ)
        return result
    }

    /** Queues [payload] for [to]. */
    fun queue(
        to: PeerKey,
        payload: ByteArray,
    ) {
        val buffer = outbox.buffer(PeerKey.Unknown)
        for (b in payload) buffer.writeByte(b)
        assertEquals(Put.Taken, outbox.cut(to))
    }

    /** Sends what is queued once, settles it, and answers what became of each record. */
    fun flush(): List<RecordOutcome> {
        val count = outbox.count
        val result = link.send(outbox)
        val took = (result as? SendResult.Took)?.count ?: fail("the link refused the pass: ${(result as SendResult.Refused).refusal}")
        val outcomes = (0 until took).map { outbox.outcome(it) }
        outbox.consume(took)
        assertEquals(count, took, "the pass left records behind")
        return outcomes
    }

    /** Waits until the link has [count] datagrams for the inbox, collecting each as its sender and bytes. */
    fun receive(count: Int): List<Pair<PeerKey, List<Byte>>> {
        val got = ArrayList<Pair<PeerKey, List<Byte>>>()
        while (got.size < count) {
            when (val result = link.receive(inbox)) {
                is ReceiveResult.Got -> collect(result.count, got)
                is ReceiveResult.Backlog -> collect(result.count, got)
                ReceiveResult.Empty -> awaitReadable()
                is ReceiveResult.Refused -> fail("the link refused a receive: ${result.refusal}")
            }
        }
        return got
    }

    private fun collect(
        count: Int,
        into: MutableList<Pair<PeerKey, List<Byte>>>,
    ) {
        for (i in 0 until count) {
            val view = inbox.view(i)
            val bytes = ArrayList<Byte>(view.remaining())
            while (view.remaining() > 0) bytes += view.readByte()
            into += inbox.peer(i) to bytes
        }
        inbox.release()
    }

    /** Blocks until the selector says the link's socket is readable, or [wake]d. */
    fun awaitReadable() {
        if (selector.select(boundMillis) == 0) fail("nothing became readable in $boundMillis ms")
        selector.selectedKeys().clear()
    }

    /** As [awaitReadable], and returns when [wake]n or when the link is closed under it, instead of failing. */
    fun awaitReadableOrWoken() {
        selector.select(boundMillis)
        selector.selectedKeys().clear()
    }

    /** Ends a wait from another thread, as the loop does when it is told a link was closed. */
    fun wake() {
        selector.wakeup()
    }

    fun close() {
        selector.close()
        link.close()
        inbox.free()
        outbox.free()
    }
}

internal fun selectableOf(wait: ChannelWait): java.nio.channels.SelectableChannel = wait.channel()

internal fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
