@file:OptIn(InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.nodeModule
import org.khronos.webgl.Uint8Array

/*
 * External bindings for Node's `dgram` UDP socket and the `Buffer` <-> ReadBuffer bridge (RFC Phase 4).
 *
 * `dgram` is loaded through `nodeModule` (see createDgramSocket) rather than `@JsModule`, matching
 * the root `:socket` convention for Node-only modules: a module read at call time is never pulled into a
 * browser bundle, and works from an ES module, which has no `require`, so the JS target still compiles for the browser (where UdpSocket throws) without
 * dragging `dgram` in.
 */

/** The subset of Node's `dgram.Socket` this module drives. Objects Node hands back, never constructed. */
internal external interface DgramSocket {
    /** Bind to all interfaces on [port] (`0` = ephemeral); [callback] fires on the `listening` event. */
    fun bind(
        port: Int,
        callback: () -> Unit,
    )

    /** Bind [address]:[port] (`0` = ephemeral); [callback] fires on the `listening` event. */
    fun bind(
        port: Int,
        address: String,
        callback: () -> Unit,
    )

    /** Associate a fixed remote peer; [callback] is called once it is, or with the error, which no `error` event tells then. */
    fun connect(
        port: Int,
        address: String,
        callback: (error: Any?) -> Unit,
    )

    /** Unconnected send: [msg]`[offset, offset+length)` to [address]:[port]; [callback]`(err)`. */
    fun send(
        msg: Uint8Array,
        offset: Int,
        length: Int,
        port: Int,
        address: String,
        callback: (error: Any?) -> Unit,
    )

    /** Connected send: [msg]`[offset, offset+length)` to the connected peer; [callback]`(err)`. */
    fun send(
        msg: Uint8Array,
        offset: Int,
        length: Int,
        callback: (error: Any?) -> Unit,
    )

    /** The local endpoint this socket is bound to. */
    fun address(): RInfo

    /** Set the outgoing IP TTL / hop limit (the one control-plane knob Node `dgram` exposes). */
    fun setTTL(ttl: Int)

    /** The kernel's send buffer (`SO_SNDBUF`), once bound. */
    fun getSendBufferSize(): Int

    fun setSendBufferSize(size: Int)

    /** The kernel's receive buffer (`SO_RCVBUF`), once bound. */
    fun getRecvBufferSize(): Int

    /** Join a multicast group; [multicastInterface] is an interface *address* (undefined = kernel default). */
    fun addMembership(
        multicastAddress: String,
        multicastInterface: String?,
    )

    /** Leave a multicast group joined via [addMembership]. */
    fun dropMembership(
        multicastAddress: String,
        multicastInterface: String?,
    )

    /** Set the outbound multicast hop limit (`IP_MULTICAST_TTL`). */
    fun setMulticastTTL(ttl: Int)

    /** Enable/disable loopback of this socket's own outbound multicast (`IP_MULTICAST_LOOP`). */
    fun setMulticastLoopback(flag: Boolean)

    /** Select the outbound multicast interface by its address string (`IP_MULTICAST_IF`). */
    fun setMulticastInterface(multicastInterface: String)

    /** Register a single-argument event listener (`error`, `close`). */
    fun on(
        event: String,
        listener: (arg: Any?) -> Unit,
    )

    /** Register the two-argument `message` listener: `(msg: Buffer, rinfo)`. */
    fun on(
        event: String,
        listener: (
            msg: Uint8Array,
            rinfo: RInfo,
        ) -> Unit,
    )

    fun removeAllListeners()

    fun close(callback: () -> Unit)

    fun unref()
}

/** Node's address record: a **numeric** IP, its family string (`"IPv4"`/`"IPv6"`), and the port. */
internal external interface RInfo {
    val address: String
    val family: String
    val port: Int
}

/** What a `dgram` socket is opened for. */
internal enum class DgramKind(
    val type: String,
) {
    V4("udp4"),

    /** IPv6 alone: the port's IPv4 half stays free. */
    V6("udp6"),

    /** Both families, on one IPv6 socket. */
    Dual("udp6"),
}

/**
 * Create a `dgram` socket of [kind] through nodeModule, loaded on first use. With [shared], `reuseAddr: true`: the multicast-listener
 * arrangement so several receivers on one host can bind the same group port (`SO_REUSEADDR`, and `SO_REUSEPORT` where the OS has it).
 */
internal fun createDgramSocket(
    kind: DgramKind,
    shared: Boolean = false,
): DgramSocket {
    val options: dynamic = js("({})")
    options.type = kind.type
    // Node's IPV6_V6ONLY, without which a `udp6` wildcard takes IPv4 datagrams too.
    options.ipv6Only = kind == DgramKind.V6
    options.reuseAddr = shared
    return nodeModule("dgram").createSocket(options).unsafeCast<DgramSocket>()
}

/** `process.platform`. */
internal fun nodePlatform(): String = js("process.platform") as String

/**
 * How Node names interface [name] in a multicast call, or `null` if the interface has no address of the wanted family. An IPv4 one is
 * named by its address. An IPv6 one is named by a zone alone (`::%en0`, on Windows `::%12`): libuv takes the interface from the zone, and
 * an address without one, which is all that `os.networkInterfaces()` gives, means the default interface.
 */
internal fun nodeInterfaceText(
    name: String,
    wantV6: Boolean,
): String? {
    val family = if (wantV6) "IPv6" else "IPv4"
    val addresses = nodeModule("os").networkInterfaces()[name].unsafeCast<Array<dynamic>?>() ?: return null
    val held = addresses.firstOrNull { it.family == family } ?: return null
    return when {
        !wantV6 -> held.address as String
        nodePlatform() == "win32" -> "::%${held.scopeid}"
        else -> "::%$name"
    }
}

/** Node DNS lookup (numeric result, off the event loop) through nodeModule, loaded on first use. */
internal fun dnsLookup(
    host: String,
    callback: (
        error: Any?,
        address: String?,
        family: Int,
    ) -> Unit,
) {
    nodeModule("dns").lookup(host, callback)
}
