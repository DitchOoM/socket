package com.ditchoom.quic

import com.ditchoom.network.NetworkKind
import com.ditchoom.outcome.Value
import com.ditchoom.transport.DeviceNetwork
import kotlin.time.Duration

/** Why a [MigrationPolicy.Pinned] connect was refused before any socket opened; [QuicRefusal.Platform.RadioNotPinnable] carries it. */
sealed interface PinnedRadioRefusal {
    /** This platform cannot pin a socket to the radio. */
    data object EngineCannotPin : PinnedRadioRefusal

    /** The connection rides a socket someone else owns; it is not this connection's to pin. */
    data object SharedPort : PinnedRadioRefusal
}

/** Why a [MigrationPolicy.Pinned] connection could not open its path on its radio. */
@InternalQuicApi
sealed interface PinnedRadioUnavailable {
    /** The platform produced no network on the radio within [bound]: it is off, or out of range. Android. */
    @Value
    class NotAttached(
        val bound: Duration,
    ) : PinnedRadioUnavailable

    /**
     * The platform refused to request the radio's network; [cause] is its exception. Android, when the
     * merged manifest lacks `android.permission.CHANGE_NETWORK_STATE`, or the app already holds the 100
     * network requests Android allows it; Apple's 4.x engine, when the user turned the radio's data off
     * for this app (the core ends that connect as [QuicConnectionEnd.Refused.BySystem.NoPermission], naming the access).
     */
    @Value
    class NotPermitted(
        val cause: Throwable,
    ) : PinnedRadioUnavailable

    /** No application `Context` was captured, so there is no `ConnectivityManager` to ask. Android. */
    data object NoPlatformContext : PinnedRadioUnavailable

    /**
     * No interface of the radio offers a path to the peer: the radio is not up, or it does not carry the
     * peer's address family. [cause] is the socket's typed refusal. Apple, where Network.framework
     * reports the path unsatisfied at once.
     */
    @Value
    class NoPath(
        val cause: Throwable,
    ) : PinnedRadioUnavailable
}

/**
 * What there is of a network for a connect that may use one radio only: none, while the radio is off or leads nowhere, whatever the device's other
 * networks are. A request that the platform refused says nothing of the network.
 */
@InternalQuicApi
val PinnedRadioUnavailable.network: DeviceNetwork
    get() =
        when (this) {
            is PinnedRadioUnavailable.NotAttached, is PinnedRadioUnavailable.NoPath -> DeviceNetwork.None
            is PinnedRadioUnavailable.NotPermitted, PinnedRadioUnavailable.NoPlatformContext -> DeviceNetwork.Unsaid
        }

/** A connect pinned to [radio] that found no path on it, for [reason]. */
@InternalQuicApi
class PinnedRadioUnavailableException(
    val radio: NetworkKind.Radio,
    val reason: PinnedRadioUnavailable,
) : RuntimeException(
        "no path on $radio: $reason",
        when (reason) {
            is PinnedRadioUnavailable.NoPath -> reason.cause
            is PinnedRadioUnavailable.NotPermitted -> reason.cause
            is PinnedRadioUnavailable.NotAttached, PinnedRadioUnavailable.NoPlatformContext -> null
        },
    )
