package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey

/**
 * Where each field of the socket spec block sits, as `qnet.h` lays it out. [FINGERPRINT] is compared with the one the
 * loaded `qnet` reports before any socket is opened, so a renumbering on either side fails loudly instead of reading
 * another field's bytes. Socket options are not fields: each is a call on the open descriptor.
 */
internal object SpecLayout {
    const val BIND = 0
    const val PEER = 24
    const val RCVBUF = 48
    const val SNDBUF = 52
    const val GRANTED_RCV = 56
    const val GRANTED_SND = 60
    const val LOCAL = 64

    /** The network handle the socket is pinned to, 0 for the default route. */
    const val NET = 88

    /** How the socket shares its port ([PortShare]). */
    const val SHARE = 96

    /** The descriptor plus one of the socket a new one may share its address and port with while it binds, 0 for none. */
    const val ALONGSIDE = 100
    const val BYTES = 104

    /**
     * `QN_SPEC_LAYOUT`: the block's size and offsets folded as `h * 31 + offset`, in the order above, then the send and
     * receive records' sizes and local-address offsets, then the receive record's outcome ([NativeIo]).
     */
    val FINGERPRINT: Int =
        intArrayOf(
            BYTES,
            BIND,
            PEER,
            RCVBUF,
            SNDBUF,
            GRANTED_RCV,
            GRANTED_SND,
            LOCAL,
            NET,
            SHARE,
            ALONGSIDE,
            NativeIo.SEND_RECORD,
            NativeIo.SEND_SOURCE,
            NativeIo.RECV_RECORD,
            NativeIo.RECV_DEST,
            NativeIo.RECV_OUTCOME,
        ).fold(0) { h, v -> h * 31 + v }
}

/** How a socket shares its port, as `QN_SPEC_SHARE` codes it. */
internal enum class PortShare(
    val code: Int,
) {
    /** Alone on its port: a client's, or a listener's. */
    Alone(0),

    /** Bound to one address of a port a wildcard listener holds, beside it: that address's datagrams are its own. */
    Address(1),
}

/** The loaded `qnet`'s [reported] fingerprint is not the [expected] one: a stale or mismatched native library. */
internal class SpecLayoutMismatch(
    val expected: Int,
    val reported: Int,
)

/** Writes [key] as a `qnet` address record (family, port, hi, lo) at [offset]. */
internal fun putRecord(
    bytes: NativeBytes,
    offset: Int,
    key: PathKey,
) {
    bytes.putInt(offset, key.family)
    bytes.putInt(offset + 4, key.port)
    bytes.putLong(offset + 8, key.hi)
    bytes.putLong(offset + 16, key.lo)
}

/** Reads the `qnet` address record at [offset]. */
internal fun recordAt(
    bytes: NativeBytes,
    offset: Int,
): PathKey = PathKey(bytes.intAt(offset), bytes.intAt(offset + 4), bytes.longAt(offset + 8), bytes.longAt(offset + 16))

/** Writes [network] as the spec's network: 0 for the default route, else the platform's handle. */
internal fun putNetwork(
    bytes: NativeBytes,
    network: NativeNetwork,
) = bytes.putLong(
    SpecLayout.NET,
    when (network) {
        is NativeNetwork.Default -> 0L
        is NativeNetwork.Pinned -> network.handle
    },
)

internal fun copyRecord(
    bytes: NativeBytes,
    from: Int,
    to: Int,
) = bytes.copyFrom(bytes, from, to, RECORD_BYTES)

private const val RECORD_BYTES = 24
