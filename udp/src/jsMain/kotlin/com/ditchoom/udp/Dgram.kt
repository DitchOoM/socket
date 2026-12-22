@file:OptIn(InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.InternalSocketApi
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

    /** Associate a fixed remote peer; [callback] fires on the `connect` event. */
    fun connect(
        port: Int,
        address: String,
        callback: () -> Unit,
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

/**
 * Create a `dgram` socket of [type] (`"udp4"` / `"udp6"`) through nodeModule, loaded on first use.
 *
 * `sendBufferSize` is set explicitly to the UDP payload ceiling so the socket can actually transmit a
 * datagram of the `maxWritableSize` this module advertises. Node otherwise inherits the OS default
 * `SO_SNDBUF` — 9216 on Darwin — and a send at the advertised size fails `EMSGSIZE`. The JVM backend
 * gets the same widening from the JDK internally; this is what puts Node at parity.
 */
internal fun createDgramSocket(type: String): DgramSocket =
    nodeModule("dgram").createSocket(js("({ type: type, sendBufferSize: 65507 })")).unsafeCast<DgramSocket>()

/**
 * Create a `dgram` socket of [type] with `reuseAddr: true` — the multicast-listener arrangement so several
 * receivers on one host can bind the same group port (`SO_REUSEADDR`, and `SO_REUSEPORT` where the OS has
 * it). Loaded like [createDgramSocket]'s.
 */
internal fun createDgramMulticastSocket(type: String): DgramSocket =
    nodeModule("dgram").createSocket(js("({ type: type, reuseAddr: true, sendBufferSize: 65507 })")).unsafeCast<DgramSocket>()

/**
 * The first address of interface [name] in [os.networkInterfaces()] matching the wanted family
 * (`"IPv6"` when [wantV6], else `"IPv4"`), or `null` if the interface or a matching address is absent —
 * Node names a multicast interface by its address string, not by OS name/index.
 */
internal fun nodeInterfaceAddress(
    name: String,
    wantV6: Boolean,
): String? {
    val family = if (wantV6) "IPv6" else "IPv4"
    val ifaces = nodeModule("os").networkInterfaces()
    return js(
        """
        (function(n, fam, ifaces) {
            var list = ifaces[n];
            if (!list) return null;
            for (var i = 0; i < list.length; i++) {
                if (list[i].family === fam) return list[i].address;
            }
            return null;
        })(name, family, ifaces)
        """,
    ) as String?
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
