@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.life

import com.ditchoom.io.loop.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Who checks a client's server, as the client's options ask. */
internal enum class ServerCheckedBy {
    /** Nobody: the options ask for no check, or this end is a server. */
    Nobody,

    /** TLS, inside the handshake: a server whose handshake completed passed. */
    Tls,

    /** The connect, on its caller's context, once the handshake completed: a pin, a verifier or the platform's store. */
    TheConnect,
}

/** Whether the client's check of its server had passed. */
internal enum class PeerKnown {
    /** The check had not passed, the client asked for none, or this end is a server. */
    NotChecked,

    /** The handshake completed and the server passed the check the client asked for. */
    ServerChecked,
}

/**
 * Whether one connection's server passed the check its client asked for, written once, by the one who made the check. The server's close
 * reads it when it is told, not when it arrived: a completed handshake binds every packet under its keys to the certificate the server
 * showed, so a check of that certificate says who sent what came before the check as well.
 */
@Published
internal class ServerProof(
    private val by: ServerCheckedBy,
) {
    private val known = AtomicReference(PeerKnown.NotChecked)

    /** Inside: the handshake completed. */
    fun handshakeCompleted() = passed(ServerCheckedBy.Tls)

    /** Any thread: the connect's own check passed. */
    fun connectChecked() = passed(ServerCheckedBy.TheConnect)

    /** Any thread. */
    fun known(): PeerKnown = known.load()

    private fun passed(check: ServerCheckedBy) {
        if (by == check) known.store(PeerKnown.ServerChecked)
    }
}
