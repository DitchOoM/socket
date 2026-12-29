package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.NextDue
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.ByteBuffer
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.nio.channels.spi.AbstractSelectableChannel
import java.nio.channels.spi.AbstractSelectionKey
import java.nio.channels.spi.AbstractSelector
import java.nio.channels.spi.SelectorProvider
import java.util.function.Consumer

/** An NIO channel over a [ScriptedSocket], connected from the start: it can be registered with a [ScriptedSelector] only. */
class ScriptedSocketChannel(
    val socket: ScriptedSocket,
) : SocketChannel(SelectorProvider.provider()) {
    private val noSocket = Socket()

    override fun read(dst: ByteBuffer): Int {
        val from = socket.taken
        val start = dst.position()
        val moved = socket.read(dst.remaining().toLong()).toInt()
        socket.peerBytes.put(from, moved) { at, byte -> dst.put(start + at, byte) }
        dst.position(start + moved)
        return moved
    }

    override fun read(
        dsts: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = throw UnsupportedOperationException("the loops read into one buffer")

    override fun write(src: ByteBuffer): Int {
        val moved = socket.write(src.remaining().toLong()).toInt()
        src.position(src.position() + moved)
        return moved
    }

    override fun write(
        srcs: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long {
        var asked = 0L
        for (i in offset until offset + length) asked += srcs[i].remaining()
        val moved = socket.write(asked)
        var left = moved
        for (i in offset until offset + length) {
            val here = minOf(left, srcs[i].remaining().toLong()).toInt()
            srcs[i].position(srcs[i].position() + here)
            left -= here
        }
        return moved
    }

    override fun bind(local: SocketAddress?): SocketChannel = this

    override fun <T : Any?> setOption(
        name: SocketOption<T>?,
        value: T,
    ): SocketChannel = this

    override fun <T : Any?> getOption(name: SocketOption<T>?): T = throw UnsupportedOperationException("$name")

    override fun supportedOptions(): Set<SocketOption<*>> = emptySet()

    override fun shutdownInput(): SocketChannel = this

    override fun shutdownOutput(): SocketChannel = this

    override fun socket(): Socket = noSocket

    override fun isConnected(): Boolean = true

    override fun isConnectionPending(): Boolean = false

    override fun connect(remote: SocketAddress?): Boolean = true

    override fun finishConnect(): Boolean = true

    override fun getRemoteAddress(): SocketAddress? = null

    override fun getLocalAddress(): SocketAddress? = null

    override fun implCloseSelectableChannel() = Unit

    override fun implConfigureBlocking(block: Boolean) = Unit
}

/**
 * An NIO selector over a [ScriptedSystem]. A change of a key's interest reaches the system as the JDK's selectors on Linux and macOS hand it over:
 * in the next select, and only where what is wanted then differs from what the system watches; one that was taken back meanwhile is no call.
 */
class ScriptedSelector(
    private val system: ScriptedSystem,
) : AbstractSelector(SelectorProvider.provider()) {
    private val watches = ScriptedWatches(system)
    private val seated = LinkedHashSet<Key>()
    private var nextToken = 0

    private inner class Key(
        val channel: ScriptedSocketChannel,
        private var wanted: Int,
    ) : AbstractSelectionKey() {
        val watch = ScriptedWatch(channel.socket, nextToken++, forReads = false, forWrites = false)
        private var watchedFor = 0
        private var ready = 0

        override fun channel(): SelectableChannel = channel

        override fun selector(): Selector = this@ScriptedSelector

        override fun interestOps(): Int = wanted

        override fun interestOps(ops: Int): SelectionKey {
            wanted = ops
            return this
        }

        override fun readyOps(): Int = ready

        fun handOver() {
            if (wanted == watchedFor) return
            watchedFor = wanted
            system.called(SystemCall.Watch, channel.socket.id)
            watch.forReads = wanted and OP_READ != 0
            watch.forWrites = wanted and OP_WRITE != 0
        }

        fun seen() {
            ready = (if (watch.readable) OP_READ else 0) or (if (watch.writable) OP_WRITE else 0)
        }

        fun leaves() {
            if (watchedFor != 0) system.called(SystemCall.Watch, channel.socket.id)
            deregister(this)
        }
    }

    override fun register(
        ch: AbstractSelectableChannel,
        ops: Int,
        att: Any?,
    ): SelectionKey {
        val key = Key(ch as ScriptedSocketChannel, ops)
        key.attach(att)
        seated += key
        watches.add(key.watch)
        return key
    }

    private fun select(
        until: NextDue,
        action: Consumer<SelectionKey>,
    ): Int {
        val gone = cancelledKeys()
        synchronized(gone) {
            for (key in gone) {
                if (key is Key && seated.remove(key)) {
                    watches.remove(key.watch.token)
                    key.leaves()
                }
            }
            gone.clear()
        }
        for (key in seated) key.handOver()
        val byToken = seated.associateBy { it.watch.token }
        var found = 0
        val ready = ArrayList<Key>()
        watches.wait(until) { watch -> byToken[watch.token]?.let { ready += it } }
        for (key in ready) key.seen()
        for (key in ready) {
            found++
            action.accept(key)
        }
        return found
    }

    override fun select(action: Consumer<SelectionKey>): Int = select(NextDue.None, action)

    override fun select(
        action: Consumer<SelectionKey>,
        timeout: Long,
    ): Int = select(NextDue.at(system.now.value + timeout * NANOS_PER_MILLI), action)

    override fun selectNow(action: Consumer<SelectionKey>): Int = select(NextDue.at(system.now.value), action)

    override fun wakeup(): Selector {
        system.wake()
        return this
    }

    override fun keys(): Set<SelectionKey> = seated.toSet()

    override fun selectedKeys(): MutableSet<SelectionKey> = throw UnsupportedOperationException("the loops select with a consumer")

    override fun selectNow(): Int = throw UnsupportedOperationException("the loops select with a consumer")

    override fun select(timeout: Long): Int = throw UnsupportedOperationException("the loops select with a consumer")

    override fun select(): Int = throw UnsupportedOperationException("the loops select with a consumer")

    override fun implCloseSelector() = Unit

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
