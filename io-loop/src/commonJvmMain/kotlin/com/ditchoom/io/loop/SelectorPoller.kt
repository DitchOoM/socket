package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedChannelException
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.function.Consumer

private sealed interface Scanner {
    class ByConsumer(
        val scan: ConsumerScan,
    ) : Scanner

    class BySet(
        val scan: SetScan,
    ) : Scanner
}

/**
 * The JDK stack's poller: an NIO [Selector] over the loop's sockets. A socket's token rides on its key as the key's
 * attachment, made once when it registers, so a ready key names its token with no lookup and no allocation.
 */
@LoopOnly
@InternalIoApi
class SelectorPoller internal constructor(
    scan: SelectedKeys,
    private val readyOps: ReadyOps,
    /** The poller's own from now on: it closes it. */
    private val selector: Selector,
) : Poller {
    constructor(scan: SelectedKeys) : this(scan, ReadyOps.OfKey, Selector.open())

    private val keys = ArrayList<SelectionKey>()
    private var tokens = IntArray(INITIAL_SOCKETS)
    private var readySeen = 0

    /** Where a select that is no wait of the loop's puts what it finds: that is ready in the next wait too. */
    private val passedOver = ReadyTokens(INITIAL_SOCKETS)
    private var current = passedOver
    private val onReady = Consumer<SelectionKey> { key -> found(key) }
    private val scanner: Scanner =
        when (scan) {
            SelectedKeys.ByConsumer -> Scanner.ByConsumer(ConsumerScan(selector, onReady))
            SelectedKeys.BySet -> Scanner.BySet(SetScan(selector, onReady))
        }

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        if (keys.size == tokens.size) tokens = tokens.copyOf(tokens.size * 2)
        tokens[keys.size] = token
        when (val handle = socket.handle) {
            is SocketHandle.Channel ->
                try {
                    keys.add(handle.current.get().register(selector, SelectionKey.OP_READ, Token(token)))
                } catch (closed: ClosedChannelException) {
                    return PollerAnswer.Refused(closed)
                } catch (cancelled: CancelledKeyException) {
                    return PollerAnswer.Refused(cancelled)
                }
            // A descriptor belongs to the native stack's poller; no stack builds one for this selector.
            is SocketHandle.Descriptor, is SocketHandle.NotPolled -> Unit
        }
        return PollerAnswer.Taken
    }

    /**
     * Seats [socket]'s channel for [ops] as [token], for an owner that keeps the key and sets its interest itself (a TCP
     * link turns reading off when its reader is behind). Its readiness is reported like any other; [unseat] ends it. Not
     * for [remove] or [interest], which are for the sockets [add] watches.
     */
    fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey =
        when (val handle = socket.handle) {
            is SocketHandle.Channel -> SeatKey(handle.current.get().register(selector, ops, Token(token)))
            // A descriptor or a lent socket has no channel for the JDK's selector: it is seated as a closed one.
            is SocketHandle.Descriptor, is SocketHandle.NotPolled -> unwatched(token)
        }

    /** A key already cancelled, still named [token]: what a socket this poller cannot watch is seated as, so its seat reads it closed. */
    private fun unwatched(token: Int): SeatKey {
        val pipe = Pipe.open().source()
        pipe.configureBlocking(false)
        return SeatKey(pipe.register(selector, 0, Token(token))).also { pipe.close() }
    }

    /** Cancels [key]; the token it was seated as. */
    fun unseat(key: SeatKey): Int {
        key.key.cancel()
        return (key.key.attachment() as Token).value
    }

    override fun remove(token: Int) {
        for (i in keys.indices) {
            if (tokens[i] != token) continue
            keys[i].cancel()
            keys.removeAt(i)
            for (j in i until keys.size) tokens[j] = tokens[j + 1]
            // The JDK closes a registered channel's descriptor only once its key is deregistered, in a select: do it
            // now, so a channel closed after this frees its port at once and a socket reopened on it can bind it.
            passedOver.clear()
            current = passedOver
            select(Wait.Now, 0L)
            return
        }
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        val wanted =
            when (write) {
                WriteInterest.None -> SelectionKey.OP_READ
                WriteInterest.Wanted -> SelectionKey.OP_READ or SelectionKey.OP_WRITE
                WriteInterest.Alone -> SelectionKey.OP_WRITE
            }
        return try {
            for (i in keys.indices) {
                if (tokens[i] == token && keys[i].interestOps() != wanted) keys[i].interestOps(wanted)
            }
            PollerAnswer.Taken
        } catch (cancelled: CancelledKeyException) {
            // The channel was closed under the loop, which cancelled its key.
            PollerAnswer.Refused(cancelled)
        }
    }

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        ready.clear()
        current = ready
        readySeen = 0
        until.fold(
            none = { select(Wait.Forever, 0L) },
            due = { due ->
                val nanos = due - now.value
                // The selector counts whole milliseconds; a shorter wait rounds up, so a wait of less than one is never rounded to none (the loop
                // would spin on it). The system may still end it a timer tick early (Windows): the loop's clock decides what is due.
                if (nanos <= 0) {
                    select(Wait.Now, 0L)
                } else {
                    select(Wait.Timed, (nanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI)
                }
            },
        )
        return when {
            readySeen and SelectionKey.OP_READ != 0 -> WakeCause.Readable
            readySeen and SelectionKey.OP_WRITE != 0 -> WakeCause.Writable
            until != NextDue.None -> WakeCause.Deadline
            else -> WakeCause.Woken
        }
    }

    override fun wake() {
        selector.wakeup()
    }

    override fun close() {
        selector.close()
    }

    private fun found(key: SelectionKey) {
        // A caller's thread may close the channel (cancelling its key) after the selector chose the key and before this
        // reads it: that key is skipped, never thrown out of the pass, which would stop the loop for every channel on it.
        val ready =
            try {
                readyOps.of(key)
            } catch (_: CancelledKeyException) {
                return
            }
        readySeen = readySeen or ready
        current.add((key.attachment() as Token).value, ready)
    }

    private fun select(
        how: Wait,
        millis: Long,
    ): Int =
        when (val s = scanner) {
            is Scanner.ByConsumer ->
                when (how) {
                    Wait.Forever -> s.scan.forever()
                    Wait.Timed -> s.scan.timed(millis)
                    Wait.Now -> s.scan.now()
                }
            is Scanner.BySet ->
                when (how) {
                    Wait.Forever -> s.scan.forever()
                    Wait.Timed -> s.scan.timed(millis)
                    Wait.Now -> s.scan.now()
                }
        }
}

private enum class Wait { Forever, Timed, Now }

/** How a ready key's ops are read: [OfKey] everywhere but in a test that closes a channel inside that read. */
internal fun interface ReadyOps {
    fun of(key: SelectionKey): Int

    object OfKey : ReadyOps {
        override fun of(key: SelectionKey): Int = key.readyOps()
    }
}

/** A registered socket's token, as its key's attachment. */
internal class Token(
    val value: Int,
)

private const val NANOS_PER_MILLI = 1_000_000L
private const val INITIAL_SOCKETS = 4
