package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.PinnedRadioRefusal
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.SocketRefusal
import com.ditchoom.socket.quic.core.udp.NativeNetwork
import com.ditchoom.socket.quic.core.udp.NativePin
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.nativePin
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlin.time.Duration

/** Where a connection pinned to a radio gets that radio's network on this runtime. */
internal sealed interface RadioSource {
    /** No socket can be pinned to a radio here: [MigrationPolicy.Pinned] is refused typed. */
    data object None : RadioSource

    /** A socket can be pinned to each of [radios]; [take] waits up to its bound for one's network and holds it until released. */
    class Pinnable(
        val radios: Set<NetworkKind.Radio>,
        val take: suspend (NetworkKind.Radio, Duration) -> RadioTaken,
    ) : RadioSource
}

/** What asking for a radio's network answered. */
internal sealed interface RadioTaken {
    /** The radio's network, which [pin] pins a socket to, held until [release] runs (once). */
    class Attached(
        val pin: SocketPin.Network,
        val release: () -> Unit,
    ) : RadioTaken

    class Unavailable(
        val reason: PinnedRadioUnavailable,
    ) : RadioTaken
}

/** Android requests either radio's network; Apple requires either interface type; a desktop JVM and Linux pin none. */
internal expect val radioSourceOfThisRuntime: RadioSource

/** How a client's first socket opens: on the default route, or pinned to [radio]'s network. */
internal sealed interface FirstPin {
    data object Default : FirstPin

    class Radio(
        val radio: NetworkKind.Radio,
        val pin: SocketPin.Network,
    ) : FirstPin
}

/** The network the first socket opens on: the pinned radio's, or [named], the one the monitor names. */
internal fun FirstPin.networkOr(named: NetworkId): NetworkId =
    when (this) {
        is FirstPin.Default -> named
        is FirstPin.Radio -> pin.id
    }

internal fun FirstPin.socketPin(): SocketPin =
    when (this) {
        is FirstPin.Default -> SocketPin.Default
        is FirstPin.Radio -> pin
    }

/** [MigrationPolicy.Pinned] is honoured where [source] pins its radio, refused typed where it cannot. */
internal fun migrationVerdict(
    policy: MigrationPolicy,
    source: RadioSource,
): OptionVerdict =
    when (policy) {
        is MigrationPolicy.Forbidden, is MigrationPolicy.Manual, is MigrationPolicy.Automatic -> OptionVerdict.Honoured
        is MigrationPolicy.Pinned ->
            when (source) {
                is RadioSource.None -> notPinnable(policy.radio, PinnedRadioRefusal.EngineCannotPin)
                is RadioSource.Pinnable ->
                    if (policy.radio in source.radios) {
                        OptionVerdict.Honoured
                    } else {
                        notPinnable(policy.radio, PinnedRadioRefusal.EngineCannotPin)
                    }
            }
    }

/** A connection on a channel the caller lent cannot pin it: [MigrationPolicy.Pinned] there is refused typed. */
internal fun ClientRide.pinVerdict(policy: MigrationPolicy): OptionVerdict =
    when (this) {
        is ClientRide.OwnSocket, is ClientRide.NetworkFramework -> OptionVerdict.Honoured
        is ClientRide.Lent ->
            when (policy) {
                is MigrationPolicy.Forbidden, is MigrationPolicy.Manual, is MigrationPolicy.Automatic -> OptionVerdict.Honoured
                is MigrationPolicy.Pinned -> notPinnable(policy.radio, PinnedRadioRefusal.SharedPort)
            }
    }

private fun notPinnable(
    radio: NetworkKind.Radio,
    reason: PinnedRadioRefusal,
) = OptionVerdict.Refused(QuicRefusal.RadioNotPinnable(radio, reason))

/**
 * The first socket's pin under [policy]: none, or the network of the pinned radio, taken from [source] within [bound] and
 * released with [memory]. A radio with no network raises [Raised.RadioUnavailable]. [verdictOn] refused every radio
 * [source] cannot pin, so one that is not pinnable here is not asked.
 */
internal suspend fun firstPinOf(
    policy: MigrationPolicy,
    source: RadioSource,
    bound: Duration,
    memory: EdgeMemory,
): FirstPin =
    when (policy) {
        is MigrationPolicy.Forbidden, is MigrationPolicy.Manual, is MigrationPolicy.Automatic -> FirstPin.Default
        is MigrationPolicy.Pinned ->
            when (source) {
                is RadioSource.None -> FirstPin.Default
                is RadioSource.Pinnable ->
                    when (val taken = source.take(policy.radio, bound)) {
                        is RadioTaken.Attached -> FirstPin.Radio(policy.radio, taken.pin).also { memory.alsoReleases(taken.release) }
                        is RadioTaken.Unavailable ->
                            raise(Raised.RadioUnavailable(policy.radio, taken.reason), QuicCloseCircumstance.HandshakeFailed)
                    }
            }
    }

/**
 * The `qnet` network the first socket is pinned to: the default route, or the radio's network handle; a handle `qnet`
 * cannot pin raises the radio offering no path, as `qnet` refusing the pin does.
 */
internal fun FirstPin.nativeNetwork(): NativeNetwork =
    when (this) {
        is FirstPin.Default -> NativeNetwork.Default
        is FirstPin.Radio ->
            when (val native = pin.handle.nativePin()) {
                is NativePin.Pins -> native.network
                is NativePin.Unpinnable ->
                    raise(noPath(NativeSocketRefusal(SocketRefusal.EUnpinnable)), QuicCloseCircumstance.HandshakeFailed)
            }
    }

/** A native first socket [refusal] refused: under a pin, a pin the platform refused is the radio offering no path. */
internal fun FirstPin.nativeRefused(refusal: NativeSocketRefusal): Raised =
    when (this) {
        is FirstPin.Default -> Raised.SocketRefused(refusal)
        is FirstPin.Radio ->
            if (refusal.refusal == SocketRefusal.EPinRefused || refusal.refusal == SocketRefusal.EUnpinnable) {
                noPath(refusal)
            } else {
                Raised.SocketRefused(refusal)
            }
    }

/** A pin the platform refused on the first socket, for [cause]: the radio offers no path. */
internal fun FirstPin.Radio.noPath(cause: Throwable): Raised = Raised.RadioUnavailable(radio, PinnedRadioUnavailable.NoPath(cause))
