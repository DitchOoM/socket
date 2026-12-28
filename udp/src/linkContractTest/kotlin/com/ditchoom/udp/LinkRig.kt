@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.receive
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import kotlin.test.assertEquals
import kotlin.test.fail

/** The loopback v4 address, on [port] (zero: the system chooses). */
internal fun loopback4(port: Int = 0): PeerKey = PeerKey.v4(port, 0x7F000001L)

/** The loopback v6 address, on [port]. */
internal fun loopback6(port: Int = 0): PeerKey = PeerKey.v6(port, 0L, 1L)

/** The bind a test names by a key: no address is the dual-stack wildcard, an all-zero one its family's, anything else that address. */
internal fun bindOf(local: PeerKey): LinkBind =
    when {
        local == PeerKey.Unknown -> LinkBind.Wildcard.of(WildcardStack.Dual)
        local.hi != 0L || local.lo != 0L -> LinkBind.At(local)
        local.family == PeerFamily.V4 -> LinkBind.Wildcard.of(WildcardStack.V4).withPort(local.port)
        else -> LinkBind.Wildcard.of(WildcardStack.V6).withPort(local.port)
    }

internal fun specOf(
    local: PeerKey,
    peering: Peering = Peering.AnyPeer,
    buffers: SocketBufferSizes = SocketBufferSizes.PlatformDefault,
    binding: NetworkBinding = NetworkBinding.DefaultRoute,
    batching: UdpBatching = UdpBatching.OneDatagramPerCall,
    fragmentation: Fragmentation = Fragmentation.Allowed,
    watch: Watch = Watch.Off,
    at: Where.Link = Where.Link("udp"),
) = LinkSpec
    .of(bindOf(local))
    .withPeering(peering)
    .withBinding(binding)
    .withBuffers(buffers)
    .withBatching(batching)
    .withFragmentation(fragmentation)
    .withWatch(watch)
    .withAt(at)

/**
 * Runs [body] on a host with an IPv6 loopback. A host without one must refuse to open a socket there, by a typed refusal, and never hand out
 * one that cannot carry: it is IPv6 that is missing, not a skipped test.
 */
internal inline fun onIpv6(
    engine: DatagramEngine,
    body: () -> Unit,
) {
    if (hostHasIpv6Loopback()) {
        body()
    } else if (engine.open(specOf(loopback6())) !is Opened.Refused) {
        fail("a host with no IPv6 loopback opened an IPv6 loopback socket")
    }
}

/** Opens a link on [engine] or fails the test with what the engine said. */
internal fun openOn(
    engine: DatagramEngine,
    spec: LinkSpec,
): Opened.Link =
    when (val opened = engine.open(spec)) {
        is Opened.Link -> opened
        is Opened.Refused -> fail("the engine refused ${spec.bind}: ${opened.refusal}")
    }

/**
 * A loopback link on a port that a test may bind again after it closed the link. No system hands out a port of [PORTS_NO_SYSTEM_HANDS_OUT] by itself
 * (Linux starts at 32,768, macOS and Windows at 49,152), so no other process is given it in between; one that is held is passed over.
 */
internal fun openToBindAgain(
    engine: DatagramEngine,
    peering: Peering = Peering.AnyPeer,
): Opened.Link =
    onAPortNoSystemHandsOut { port ->
        engine.openUnlessHeld(specOf(loopback4(port), peering = peering, batching = UdpBatching.Newest), port)
    }

/**
 * The link [spec] opens, or null when the engine says the port is held by another ([DatagramRefusal.Address.InUse]): the one answer that
 * passes a port over. Any other refusal ends the test at once with the refusal in its text, so a host that refuses for another reason
 * (no descriptor, no route, no permission) is not reported as "no port was free".
 */
internal fun DatagramEngine.openUnlessHeld(
    spec: LinkSpec,
    port: Int,
): Opened.Link? =
    when (val opened = open(spec)) {
        is Opened.Link -> opened
        is Opened.Refused ->
            if (opened.refusal ===
                DatagramRefusal.Address.InUse
            ) {
                null
            } else {
                fail("the engine refused port $port for ${spec.bind}: ${opened.refusal}")
            }
    }

/**
 * What [bind] made of a port of [PORTS_NO_SYSTEM_HANDS_OUT], for a test that needs one port more than once, held each time from the bind on. A
 * port that another process holds, in either family, is passed over: [bind] closes what it opened there and answers null, and it answers null
 * for nothing else (a refusal for another reason fails the test: see [openUnlessHeld]).
 */
internal inline fun <R : Any> onAPortNoSystemHandsOut(bind: (port: Int) -> R?): R {
    repeat(TRIES) { bind(PORTS_NO_SYSTEM_HANDS_OUT.random())?.let { return it } }
    fail("every one of $TRIES ports of $PORTS_NO_SYSTEM_HANDS_OUT answered 'held by another' ([bind] returned null each time)")
}

private val PORTS_NO_SYSTEM_HANDS_OUT = 12_000..32_000
private const val TRIES = 100

/**
 * How a test waits for a link's socket to have something to read: the loop's own wait, as the platform has it (a selector over
 * the JDK channel, `poll` over the descriptor, the virtual net's clock). A wait ends on the event, never on a sleep; the bound
 * only turns a wait that would never end into a failed test.
 */
internal interface LinkWaiter {
    /** Returns when the link's socket is readable, or [wake]d; fails the test if neither happens within the bound. */
    fun awaitReadable()

    /** As [awaitReadable], and returns when [wake]n or when the link is closed under it, instead of failing. */
    fun awaitReadableOrWoken()

    /** Ends a wait from another thread, as the loop does when it is told a link was closed. */
    fun wake()

    /** The link's socket is about to be re-opened: the loop takes it out of its poller. */
    fun beforeReopen()

    /** The link's socket was re-opened: back into the poller. */
    fun afterReopen()

    fun close()
}

/** A [LinkWaiter] for [link] on this platform's real sockets. */
internal expect fun waiterFor(link: DatagramLink): LinkWaiter

/** Memory the link tests lend: native where the platform's engine needs it. */
internal expect val linkTestFactory: BufferFactory

/** Whether this host has an IPv6 loopback to bind. */
internal expect fun hostHasIpv6Loopback(): Boolean

/**
 * One link as a loop uses it: its own inbox and outbox, and a [LinkWaiter].
 */
internal class LinkRig(
    val opened: Opened.Link,
    slots: Int = 8,
    slotBytes: Int = 1500,
    val factory: BufferFactory = linkTestFactory,
    val waiter: LinkWaiter = waiterFor(opened.link),
) {
    val link: DatagramLink = opened.link
    val local: PeerKey = opened.local
    val inbox = DatagramInbox(factory, slots, slotBytes)
    val outbox = DatagramOutbox(link, factory, slots, slotBytes)

    /**
     * Re-opens the link's socket as the loop does: out of its poller first, then back in on the new socket, if there is one. The system may refuse it:
     * between the two sockets the port is anybody's, and the answer says so.
     */
    fun reopen(): Reopened {
        waiter.beforeReopen()
        val result = opened.paths.reopen()
        if (result == Reopened.SameEndpoint) waiter.afterReopen()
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

    /**
     * Sends everything that is queued, as a link that takes a part of a pass allows: the rest goes when the link says it has room (a completion of
     * an earlier send wakes [waiter]), never before. For a test that counts what a pass does and not how many places the link had free.
     */
    fun flushAll() {
        while (outbox.count > 0) {
            val result = link.send(outbox)
            val took = (result as? SendResult.Took)?.count ?: fail("the link refused the pass: ${(result as SendResult.Refused).refusal}")
            outbox.consume(took)
            // A wait that nothing ends fails the test at the waiter's own bound.
            if (outbox.count > 0) waiter.awaitReadable()
        }
    }

    /** Waits until the link has [count] datagrams for the inbox, collecting each as its sender and bytes. */
    fun receive(count: Int): List<Pair<PeerKey, List<Byte>>> {
        val got = ArrayList<Pair<PeerKey, List<Byte>>>()
        while (got.size < count) {
            when (val result = link.receive(inbox)) {
                is ReceiveResult.Got -> collect(result.count, got)
                is ReceiveResult.Backlog -> collect(result.count, got)
                ReceiveResult.Empty -> waiter.awaitReadable()
                is ReceiveResult.Refused -> fail("the link refused a receive: ${result.refusal}")
                is ReceiveResult.PeerRefused -> Unit // a hint about one peer: read on
            }
        }
        return got
    }

    /** Waits until the link has [count] datagrams for the inbox, collecting the mark each came with. */
    fun receiveMarks(count: Int): List<Ecn> {
        val got = ArrayList<Ecn>()
        while (got.size < count) {
            when (val result = link.receive(inbox)) {
                is ReceiveResult.Got -> for (i in 0 until result.count) got += inbox.mark(i)
                is ReceiveResult.Backlog -> for (i in 0 until result.count) got += inbox.mark(i)
                ReceiveResult.Empty -> waiter.awaitReadable()
                is ReceiveResult.Refused -> fail("the link refused a receive: ${result.refusal}")
                is ReceiveResult.PeerRefused -> Unit // a hint about one peer: read on
            }
            inbox.release()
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

    fun awaitReadable() = waiter.awaitReadable()

    fun awaitReadableOrWoken() = waiter.awaitReadableOrWoken()

    fun wake() = waiter.wake()

    fun close() {
        waiter.close()
        link.close()
        inbox.free()
        outbox.free()
    }
}

internal fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
