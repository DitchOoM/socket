@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.PinnedRadioRefusal
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicPreSendHold
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.SocketRefusal
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.udp.NativeNetwork
import com.ditchoom.socket.quic.core.udp.NativePin
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.nativePin
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.TimeSource

/** How a client's first socket opens: on the default route, or pinned to [radio]'s network. */
internal sealed interface FirstPin {
    data object Default : FirstPin

    /** Pinned to [radio]'s network, which [pin] names; [states] says each time it is still attached or lost. */
    class Radio(
        val radio: NetworkKind.Radio,
        val pin: SocketPin.Network,
        val states: Flow<RadioNow>,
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
) = OptionVerdict.Refused(QuicRefusal.Platform.RadioNotPinnable(radio, reason))

/**
 * The first socket's pin under [policy]: none, or the network of the pinned radio, asked of [source]. The wait for the
 * answer keeps no timer of its own: the connect's one deadline ends it, and [wait] says it was waiting, so a radio still
 * unanswered when the deadline passes ends the connect as not attached, every time. The request is handed to [memory] before the
 * wait, so a connect cancelled or past its deadline while it waits lets it go with the rest of its setup, and a failed or
 * ended one with its memory. A radio the platform answers as unavailable raises [Raised.RadioUnavailable]. [verdictOn]
 * refused every radio [source] cannot pin, so one that is not pinnable here is not asked.
 */
internal suspend fun firstPinOf(
    policy: MigrationPolicy,
    source: RadioSource,
    memory: EdgeMemory,
    wait: RadioWait,
): FirstPin =
    when (policy) {
        is MigrationPolicy.Forbidden, is MigrationPolicy.Manual, is MigrationPolicy.Automatic -> FirstPin.Default
        is MigrationPolicy.Pinned ->
            when (source) {
                is RadioSource.None -> FirstPin.Default
                is RadioSource.Pinnable -> {
                    val request = source.open(policy.radio)
                    memory.alsoReleases(request.release)
                    wait.began(policy.radio)
                    val answer = request.answer(Duration.INFINITE)
                    wait.answered()
                    when (answer) {
                        is RadioAnswer.Attached -> FirstPin.Radio(policy.radio, answer.pin, answer.states)
                        is RadioAnswer.Unavailable ->
                            raise(Raised.RadioUnavailable(policy.radio, answer.reason), QuicCloseCircumstance.HandshakeFailed)
                    }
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

/**
 * A native first socket [refusal] refused: under a pin, a pin the platform refused, or no route to the peer from the
 * radio's network (its address family, say), is the radio offering no path.
 */
internal fun FirstPin.nativeRefused(refusal: NativeSocketRefusal): Raised =
    when (this) {
        is FirstPin.Default -> Raised.SocketRefused(refusal)
        is FirstPin.Radio ->
            when (refusal.refusal) {
                SocketRefusal.EPinRefused, SocketRefusal.EUnpinnable, SocketRefusal.ENetUnreach, SocketRefusal.EHostUnreach ->
                    noPath(refusal)
                SocketRefusal.EAgain, SocketRefusal.EMsgSize, SocketRefusal.EConnRefused, SocketRefusal.ENoBufs, SocketRefusal.EAcces,
                SocketRefusal.EBadF, SocketRefusal.EIo, SocketRefusal.EAddrInUse, SocketRefusal.EAddrNotAvail, SocketRefusal.EAfNoSupport,
                SocketRefusal.ENoMem, SocketRefusal.EInval, SocketRefusal.ENoProtoOpt, SocketRefusal.ENoSys, SocketRefusal.EPerm,
                SocketRefusal.EPipe, SocketRefusal.EMFile, SocketRefusal.ENFile, SocketRefusal.Unmapped,
                -> Raised.SocketRefused(refusal)
            }
    }

/** A JDK first socket whose bind or connect [failed]: under a pin, the radio offering no path to the peer. */
internal fun FirstPin.jdkOpenFailed(failed: Exception): Raised =
    when (this) {
        is FirstPin.Default -> Raised.Thrown(failed)
        is FirstPin.Radio -> noPath(failed)
    }

/** A pin the platform refused on the first socket, for [cause]: the radio offers no path. */
internal fun FirstPin.Radio.noPath(cause: Throwable): Raised = Raised.RadioUnavailable(radio, PinnedRadioUnavailable.NoPath(cause))

/**
 * Whether a connect's setup waits for its pinned radio's network: what the connect reads when its deadline passes while
 * the setup lane still holds it. Written on the lane, read by the connect.
 */
@Published
internal class RadioWait {
    private val state = AtomicReference<RadioWaiting>(RadioWaiting.No)

    /** The setup waits for [radio]'s network from now. */
    fun began(radio: NetworkKind.Radio) = state.store(RadioWaiting.Since(radio, TimeSource.Monotonic.markNow()))

    /** The radio answered. */
    fun answered() = state.store(RadioWaiting.No)

    /**
     * The end of a connect whose deadline passed with the lane still holding its setup as [held] says: its radio not
     * attached, if it waited for one, else never sent.
     */
    fun lateEnd(
        deadline: ConnectDeadline,
        held: QuicPreSendHold.SetupLane,
    ): Raised =
        when (val now = state.load()) {
            is RadioWaiting.No -> Raised.ConnEnded(deadline.passedBeforeAnySend(held))
            is RadioWaiting.Since -> Raised.RadioUnavailable(now.radio, PinnedRadioUnavailable.NotAttached(now.at.elapsedNow()))
        }
}

/** Whether a setup waits for a radio, and since when. */
private sealed interface RadioWaiting {
    data object No : RadioWaiting

    class Since(
        val radio: NetworkKind.Radio,
        val at: TimeSource.Monotonic.ValueTimeMark,
    ) : RadioWaiting
}
