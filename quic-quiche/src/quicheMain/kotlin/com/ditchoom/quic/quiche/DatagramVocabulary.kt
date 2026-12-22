package com.ditchoom.quic.quiche

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.udp.UdpBatching as EngineBatching

/*
 * The edge between QUIC's words and the datagram engine's. QUIC keeps PathKey, SocketRefusal and its tuning enum; an
 * engine speaks PeerKey, DatagramRefusal and its own batching setting. Each mapping is one exhaustive `when`, so a new
 * case on either side does not compile until it is placed.
 */

/** This path end as the engine's [PeerKey]. */
internal fun PathKey.toPeerKey(): PeerKey =
    when (family) {
        4 -> PeerKey.v4(port, lo)
        6 -> PeerKey.v6(port, hi, lo)
        else -> PeerKey.Unknown
    }

/** The engine's [PeerKey] as QUIC's path end. */
internal fun PeerKey.toPathKey(): PathKey =
    when (family) {
        PeerFamily.V4 -> PathKey(family = 4, port = port, hi = 0L, lo = lo)
        PeerFamily.V6 -> PathKey(family = 6, port = port, hi = hi, lo = lo)
        PeerFamily.Unknown -> PathKey(family = 0, port = 0, hi = 0L, lo = 0L)
    }

/** The engine's refusal for what `qnet` refused. A pin refused carries the platform's own reason as its cause. */
internal fun NativeSocketRefusal.toDatagramRefusal(): DatagramRefusal =
    when (refusal) {
        SocketRefusal.EPinRefused ->
            DatagramRefusal.Pin.Refused(
                if (reason ==
                    refusal
                ) {
                    DatagramRefusal.LinkRefusal.Broken.Os(-1)
                } else {
                    reason.toDatagramRefusal()
                },
            )
        else -> refusal.toDatagramRefusal()
    }

/** The engine's refusal for `qnet`'s code. */
internal fun SocketRefusal.toDatagramRefusal(): DatagramRefusal =
    when (this) {
        SocketRefusal.EAgain -> DatagramRefusal.NotNow.WouldBlock
        SocketRefusal.EMsgSize -> DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
        SocketRefusal.ENetUnreach -> DatagramRefusal.LinkRefusal.NetworkGone
        SocketRefusal.EHostUnreach -> DatagramRefusal.PeerRefusal.Unreachable.Host
        SocketRefusal.EConnRefused -> DatagramRefusal.PeerRefusal.Unreachable.Port
        SocketRefusal.ENoBufs -> DatagramRefusal.NotNow.NoBuffers
        SocketRefusal.EAcces, SocketRefusal.EPerm -> DatagramRefusal.PeerRefusal.NotPermitted
        SocketRefusal.EBadF, SocketRefusal.EPipe -> DatagramRefusal.LinkRefusal.Closed
        SocketRefusal.EIo -> DatagramRefusal.LinkRefusal.Broken.Io
        SocketRefusal.EAddrInUse -> DatagramRefusal.Address.InUse
        SocketRefusal.EAddrNotAvail -> DatagramRefusal.Address.Unavailable
        SocketRefusal.EAfNoSupport -> DatagramRefusal.Address.FamilyUnsupported
        SocketRefusal.ENoMem -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
        SocketRefusal.EInval -> DatagramRefusal.LinkRefusal.Broken.Invalid
        SocketRefusal.ENoProtoOpt, SocketRefusal.ENoSys -> DatagramRefusal.LinkRefusal.Broken.Unsupported
        SocketRefusal.EUnpinnable -> DatagramRefusal.Pin.Unpinnable
        SocketRefusal.EPinRefused -> DatagramRefusal.Pin.Refused(DatagramRefusal.LinkRefusal.Broken.Os(-1))
        SocketRefusal.EMFile -> DatagramRefusal.Descriptors.Process
        SocketRefusal.ENFile -> DatagramRefusal.Descriptors.System
        SocketRefusal.Unmapped -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }

/** The engine's batching setting for QUIC's. */
internal fun UdpBatching.toEngine(): EngineBatching =
    when (this) {
        UdpBatching.Newest -> EngineBatching.Newest
        UdpBatching.PublicCallsOnly -> EngineBatching.PublicCallsOnly
        UdpBatching.WithoutSegments -> EngineBatching.WithoutSegments
        UdpBatching.OneDatagramPerCall -> EngineBatching.OneDatagramPerCall
    }
