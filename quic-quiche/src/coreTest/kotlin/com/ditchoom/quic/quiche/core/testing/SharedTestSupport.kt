package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.transport.SocketAddress
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

// What the shared core suites (src/coreTest) stand on where the JVM's `java.*` used to be: the same on every target.

/** The key of the IP literal [host] at [port], as an engine sees a socket's address. */
internal fun pathKeyOf(
    host: String,
    port: Int,
): PathKey = SocketAddress.ofLiteral(host, port).toPathKey()

/** A byte sink that grows, for the tests that gather what a loop or an outbox handed over. */
internal class ByteSink {
    private var bytes = ByteArray(INITIAL)
    private var length = 0

    fun write(byte: Int) {
        if (length == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
        bytes[length++] = byte.toByte()
    }

    fun write(
        from: ByteArray,
        offset: Int = 0,
        count: Int = from.size - offset,
    ) {
        for (i in offset until offset + count) write(from[i].toInt())
    }

    fun toByteArray(): ByteArray = bytes.copyOf(length)

    fun size(): Int = length

    private companion object {
        const val INITIAL = 256
    }
}

/** A list many threads add to and read: every member under one monitor, in order. */
internal class SyncList<T> : Iterable<T> {
    private val lock = SynchronizedObject()
    private val items = ArrayList<T>()

    fun add(item: T) {
        synchronized(lock) { items.add(item) }
    }

    operator fun contains(item: T): Boolean = synchronized(lock) { items.contains(item) }

    val size: Int get() = synchronized(lock) { items.size }

    /** A snapshot: what was added when it was asked, in order. */
    override fun iterator(): Iterator<T> = synchronized(lock) { items.toList() }.iterator()
}

/**
 * A queue ordered by [order], earliest first, equal ones in the order they were added: what a link's datagrams in flight
 * are, by the time each arrives. Few are in flight at once, so it keeps a sorted list.
 */
internal class OrderedQueue<T>(
    private val order: Comparator<T>,
) : Iterable<T> {
    private val items = ArrayList<T>()

    fun add(item: T) {
        var at = items.size
        while (at > 0 && order.compare(items[at - 1], item) > 0) at--
        items.add(at, item)
    }

    fun isEmpty(): Boolean = items.isEmpty()

    fun isNotEmpty(): Boolean = items.isNotEmpty()

    val size: Int get() = items.size

    fun peek(): T = items.first()

    fun poll(): T = items.removeAt(0)

    fun removeAll(gone: Set<T>) {
        items.removeAll(gone)
    }

    override fun iterator(): Iterator<T> = items.toList().iterator()
}
