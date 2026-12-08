@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.core.udp.Arrival
import com.ditchoom.socket.udp.nw.nw_udp_cancel
import com.ditchoom.socket.udp.nw.nw_udp_copy_local_sockaddr
import com.ditchoom.socket.udp.nw.nw_udp_copy_remote_sockaddr
import com.ditchoom.socket.udp.nw.nw_udp_create_dont_fragment
import com.ditchoom.socket.udp.nw.nw_udp_create_dont_fragment_requiring
import com.ditchoom.socket.udp.nw.nw_udp_receive
import com.ditchoom.socket.udp.nw.nw_udp_send
import com.ditchoom.socket.udp.nw.nw_udp_set_state_handler
import com.ditchoom.socket.udp.nw.nw_udp_start
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toCPointer
import platform.Foundation.NSData
import platform.Network.nw_connection_batch
import platform.Network.nw_connection_t
import platform.posix.memcpy
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** One state change of a Network.framework connection, as its state handler reports it. */
internal class NwChange(
    /** `nw_connection_state_t`. */
    val state: Int,
    /** Network.framework's error domain of the change's error, none when it carries none. */
    val domain: Int,
    /** The error's code in [domain]. */
    val code: Int,
    /** `nw_path_status_t` of the connection's current path. */
    val pathStatus: Int,
    /** `nw_path_unsatisfied_reason_t` of that path. */
    val unsatisfied: Int,
)

/**
 * A client's Network.framework UDP connection through the `NwUdp` helpers of `:socket-udp`: plain UDP, no DTLS, on
 * Network.framework's own queue. The C surface's absent values end here; what leaves is typed.
 */
internal class NwConnection private constructor(
    private val conn: nw_connection_t,
) {
    private val teardown = AtomicReference<NwTeardown>(NwTeardown.Running)

    /** Whether Network.framework reported the connection cancelled, as its state handler last said. */
    fun teardown(): NwTeardown = teardown.load()

    /** Starts it; [changed] is told every state change. */
    fun start(changed: (NwChange) -> Unit) {
        nw_udp_set_state_handler(conn) { state, domain, code, _, path, reason, _ ->
            if (state == NW_CANCELLED) teardown.store(NwTeardown.Cancelled)
            changed(NwChange(state, domain, code, path, reason))
        }
        nw_udp_start(conn)
    }

    fun cancel() = nw_udp_cancel(conn)

    /** What arms one receive; each completed receive is handed to [arrived] as one [Arrival], on Network.framework's queue. */
    fun receiver(arrived: (Arrival) -> Unit): () -> Unit {
        val handler: (NSData?, Int, Int) -> Unit = { content, _, code ->
            arrived(if (content == null || code != 0) Arrival.Ended else Arrival.Datagram(content))
        }
        return { nw_udp_receive(conn, handler) }
    }

    /** What sends one datagram of `length` bytes at an address; [completed] runs when Network.framework is done with it. */
    fun sender(completed: () -> Unit): (Long, Int) -> Unit {
        val handler: (Int, Int) -> Unit = { _, _ -> completed() }
        return { address, length ->
            when (val at = address.toCPointer<ByteVar>()) {
                null -> completed()
                else -> nw_udp_send(conn, at, length, handler)
            }
        }
    }

    /** Runs [block] at once, with its sends handed to the network together. */
    fun batch(block: () -> Unit) = nw_connection_batch(conn, block)

    /** The address the connection's path leaves from; the wildcard of the peer's family while none is known. */
    fun local(peer: PathKey): PathKey = addressOf(peer, local = true)

    fun remote(peer: PathKey): PathKey = addressOf(peer, local = false)

    private fun addressOf(
        peer: PathKey,
        local: Boolean,
    ): PathKey =
        memScoped {
            val storage = allocArray<ByteVar>(SOCKADDR_STORAGE)
            val length =
                if (local) {
                    nw_udp_copy_local_sockaddr(
                        conn,
                        storage,
                        SOCKADDR_STORAGE,
                    )
                } else {
                    nw_udp_copy_remote_sockaddr(conn, storage, SOCKADDR_STORAGE)
                }
            val port = ((storage[2].toInt() and 0xFF) shl 8) or (storage[3].toInt() and 0xFF)
            when {
                length <= 0 -> PathKey(peer.family, 0, 0L, 0L)
                storage[1].toInt() == AF_INET6_DARWIN -> PathKey(6, port, bigEndian(storage, V6_AT), bigEndian(storage, V6_AT + 8))
                else -> {
                    var v4 = 0L
                    for (i in V4_AT until V4_AT + 4) v4 = (v4 shl 8) or (storage[i].toLong() and 0xFF)
                    PathKey(4, port, 0L, v4)
                }
            }
        }

    private fun bigEndian(
        storage: kotlinx.cinterop.CPointer<ByteVar>,
        from: Int,
    ): Long {
        var value = 0L
        for (i in from until from + 8) value = (value shl 8) or (storage[i].toLong() and 0xFF)
        return value
    }

    companion object {
        /**
         * A connection to [host]:[port] whose datagrams carry DF (RFC 9000 §14), on [over], not started;
         * [NwCreated.Refused] when Network.framework would not make one.
         */
        fun create(
            host: String,
            port: Int,
            over: NwInterface = NwInterface.AnyPath,
        ): NwCreated =
            when (
                val conn =
                    when (over) {
                        is NwInterface.AnyPath -> nw_udp_create_dont_fragment(host, port.toString())
                        is NwInterface.Cellular -> nw_udp_create_dont_fragment_requiring(host, port.toString(), NW_INTERFACE_CELLULAR)
                        is NwInterface.Wifi -> nw_udp_create_dont_fragment_requiring(host, port.toString(), NW_INTERFACE_WIFI)
                    }
            ) {
                null -> NwCreated.Refused
                else -> NwCreated.Created(NwConnection(conn))
            }

        /** `nw_connection_state_cancelled`. */
        private const val NW_CANCELLED = 5

        /** `nw_interface_type_wifi`. */
        private const val NW_INTERFACE_WIFI = 1

        /** `nw_interface_type_cellular`. */
        private const val NW_INTERFACE_CELLULAR = 2

        private const val SOCKADDR_STORAGE = 128
        private const val AF_INET6_DARWIN = 30
        private const val V4_AT = 4
        private const val V6_AT = 8
    }
}

/** Which interfaces a [NwConnection] may use. */
internal sealed interface NwInterface {
    /** Whichever path leads to the peer. */
    data object AnyPath : NwInterface

    /**
     * Only a cellular interface (`nw_parameters_set_required_interface_type`): with none, Network.framework parks the
     * connection waiting on an unsatisfied path, which [com.ditchoom.socket.quic.core.udp.NwLife] reads as refused.
     */
    data object Cellular : NwInterface

    /** Only a Wi-Fi interface, as [Cellular] requires a cellular one. */
    data object Wifi : NwInterface
}

/** Whether a [NwConnection] was cancelled, as Network.framework reported it: its last state, after which it holds nothing. */
internal sealed interface NwTeardown {
    data object Running : NwTeardown

    data object Cancelled : NwTeardown
}

/** What [NwConnection.create] answered. */
internal sealed interface NwCreated {
    class Created(
        val connection: NwConnection,
    ) : NwCreated

    data object Refused : NwCreated
}

/** Copies [content] into native memory at [address], at most [capacity] bytes; returns how many it copied. */
internal fun copyOut(
    content: NSData,
    address: Long,
    capacity: Int,
): Int {
    val length = minOf(content.length.toInt(), capacity)
    memcpy(address.toCPointer<ByteVar>(), content.bytes, length.convert())
    return length
}
