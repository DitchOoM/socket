package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

// What the shared core suites (src/coreTest) stand on where the JVM's `java.*` used to be: the same on every target.

/** The same port on the address whose last eight bytes are [lo]. */
internal fun PeerKey.withLo(lo: Long): PeerKey = if (family == PeerFamily.V6) PeerKey.v6(port, hi, lo, scope) else PeerKey.v4(port, lo)

/** This IPv6 address on the interface [scope]. */
internal fun PeerKey.withScope(scope: Int): PeerKey = PeerKey.v6(port, hi, lo, scope)

/**
 * The key of the IP literal [host] at [port], as an engine sees a socket's address: IPv4 dotted, or IPv6 with `::` and a
 * trailing dotted IPv4 allowed; an IPv4-mapped IPv6 address is the IPv4 one, as the JDK's own address types collapse it.
 */
internal fun peerKeyOf(
    host: String,
    port: Int,
): PeerKey {
    val groups = ipv6Groups(host)
    return when {
        groups == null -> PeerKey.v4(port, ipv4Of(host))
        groups.take(5).all { it == 0 } && groups[5] == 0xFFFF ->
            PeerKey.v4(port, (groups[6].toLong() shl 16) or groups[7].toLong())
        else -> {
            var hi = 0L
            var lo = 0L
            for (i in 0 until 4) hi = (hi shl 16) or groups[i].toLong()
            for (i in 4 until 8) lo = (lo shl 16) or groups[i].toLong()
            PeerKey.v6(port, hi, lo)
        }
    }
}

private fun ipv4Of(text: String): Long {
    val parts = text.split('.')
    require(parts.size == 4) { "not an IPv4 literal: $text" }
    var value = 0L
    for (part in parts) value = (value shl 8) or part.toInt().also { require(it in 0..255) { "not an IPv4 literal: $text" } }.toLong()
    return value
}

/** The eight 16-bit groups of an IPv6 literal, or null when [text] is not one. */
private fun ipv6Groups(text: String): List<Int>? {
    if (':' !in text) return null
    val sides = text.split("::")
    require(sides.size <= 2) { "not an IPv6 literal: $text" }

    fun groupsOf(side: String): List<Int> {
        if (side.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        for (part in side.split(':')) {
            if ('.' in part) {
                val v4 = ipv4Of(part)
                out += (v4 shr 16).toInt()
                out += (v4 and 0xFFFF).toInt()
            } else {
                out += part.toInt(16)
            }
        }
        return out
    }
    val head = groupsOf(sides[0])
    val tail = if (sides.size == 2) groupsOf(sides[1]) else emptyList()
    return if (sides.size == 2) head + List(8 - head.size - tail.size) { 0 } + tail else head
}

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
