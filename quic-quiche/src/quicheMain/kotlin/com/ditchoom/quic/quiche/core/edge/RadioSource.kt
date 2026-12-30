package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.NetworkRefusal
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/** Where a connection that may not use the default network gets that radio's network on this runtime. */
internal sealed interface RadioSource {
    /** No socket can be pinned to a radio here: every choice of networks but all of them is refused typed. */
    data object None : RadioSource

    /** A socket can be pinned to each of [radios]; [open] asks for one's network, which the request holds until released. */
    class Pinnable(
        val radios: Set<NetworkKind.Radio>,
        val open: (NetworkKind.Radio) -> RadioRequest,
    ) : RadioSource
}

/**
 * One request for a radio's network, asked as it is made: [answer] waits up to its bound for the platform's answer, and
 * [release] lets the request go, off the caller's thread where letting go blocks; a second release does nothing.
 */
internal class RadioRequest(
    val answer: suspend (Duration) -> RadioAnswer,
    val release: () -> Unit,
)

/** What a radio's request answered. */
internal sealed interface RadioAnswer {
    /** The radio's network, which [pin] pins a socket to; [states] emits each time the radio has a network, that one or another, or none. */
    class Attached(
        val pin: SocketPin.Network,
        val states: Flow<RadioNow>,
    ) : RadioAnswer

    class Unavailable(
        val why: NetworkRefusal,
    ) : RadioAnswer
}

/** Which network the platform has attached for a radio. */
internal sealed interface RadioNow {
    /** The one [pin] names: a socket pinned to another one carries nothing more. */
    class Attached(
        val pin: SocketPin.Network,
    ) : RadioNow

    data object Lost : RadioNow
}

/** Android requests either radio's network; Apple requires either interface type; a desktop JVM and Linux pin none. */
internal expect val radioSourceOfThisRuntime: RadioSource
