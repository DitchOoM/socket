package com.ditchoom.quic.quiche

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.pinRefusalOf
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.udp.UdpBatching as EngineBatching

/*
 * The edge between QUIC's words and the datagram engine's. QUIC keeps SocketRefusal and its tuning enum; an engine
 * speaks DatagramRefusal and its own batching setting. Each mapping is one exhaustive `when`, so a new
 * case on either side does not compile until it is placed.
 */

/** The engine's refusal for what `qnet` refused. A pin refused carries the platform's own reason as its cause. */
internal fun NativeSocketRefusal.toDatagramRefusal(): DatagramRefusal =
    when (refusal) {
        SocketRefusal.EPinRefused ->
            // The refusal itself as its own reason: the platform gave none.
            if (reason == refusal) refusal.toDatagramRefusal() else pinRefusalOf(reason.toDatagramRefusal())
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
        SocketRefusal.EPinRefused -> DatagramRefusal.Pin.Refused(DatagramRefusal.LinkRefusal.Broken.Unnamed)
        SocketRefusal.EMFile -> DatagramRefusal.Descriptors.Process
        SocketRefusal.ENFile -> DatagramRefusal.Descriptors.System
        SocketRefusal.Unmapped -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }

/** The engine's batching setting for QUIC's. */
internal fun UdpBatching.toEngine(): EngineBatching =
    when (this) {
        UdpBatching.Newest -> EngineBatching.Newest
        UdpBatching.PublicCallsOnly -> EngineBatching.PublicCallsOnly
        UdpBatching.WithoutSegments -> EngineBatching.WithoutSegments
        UdpBatching.OneDatagramPerCall -> EngineBatching.OneDatagramPerCall
    }
