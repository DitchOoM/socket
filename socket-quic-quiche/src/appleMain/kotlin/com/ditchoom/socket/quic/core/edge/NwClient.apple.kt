package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.NetworkErrorDomain
import com.ditchoom.socket.quic.NetworkRefusal
import com.ditchoom.socket.quic.NwConnection
import com.ditchoom.socket.quic.NwCreated
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicAccessDenial
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.core.ready.PollHandle
import com.ditchoom.socket.quic.core.ready.SocketRef
import com.ditchoom.socket.quic.core.ready.SocketRefs
import com.ditchoom.socket.quic.core.udp.NwIo
import com.ditchoom.socket.quic.core.udp.NwLife
import com.ditchoom.socket.quic.core.udp.NwSettled
import com.ditchoom.socket.quic.core.udp.NwVerdict
import com.ditchoom.socket.quic.core.udp.NwWithheld
import com.ditchoom.socket.quic.core.udp.nwInterface
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** On Apple a client's datagrams ride Network.framework: no POSIX client socket, so the radio it needs comes up. */
internal actual val clientRideOfThisPlatform: ClientRide = ClientRide.NetworkFramework(NwConnector())

internal actual class NwConnector

/** A ready Network.framework connection and its state. */
internal actual class NwSocket(
    val connection: NwConnection,
    val life: NwLife,
    val peer: PathKey,
    /** What a connection to the same peer is made from, for a move. */
    val host: String,
    val port: Int,
)

/**
 * Starts a connection to [host]:[port] and suspends until Network.framework says it is ready or refuses it. A caller's
 * cancellation, its timeout included, cancels the connection.
 */
internal actual suspend fun NwConnector.connect(
    host: String,
    port: Int,
    pin: FirstPin,
): StackSocket.Network {
    val connection =
        when (val created = NwConnection.create(host, port, pin.socketPin().nwInterface())) {
            is NwCreated.Created -> created.connection
            is NwCreated.Refused ->
                raise(Raised.NetworkRefused(NetworkRefusal(NetworkErrorDomain.Unreported, 0)), QuicCloseCircumstance.HandshakeFailed)
        }
    val life = NwLife()
    return when (val verdict = connection.verdict(life)) {
        is NwVerdict.Ready -> {
            val wildcard = PathKey(4, 0, 0L, 0L)
            val peer = connection.remote(wildcard)
            StackSocket.Network(NwSocket(connection, life, peer, host, port), connection.local(peer))
        }
        is NwVerdict.Refused -> {
            connection.cancel()
            when (val withheld = verdict.withheld) {
                is NwWithheld.Access ->
                    raise(Raised.AccessDenied(QuicAccessDenial.AppleSettings(withheld.access)), QuicCloseCircumstance.HandshakeFailed)
                is NwWithheld.None -> raise(pin.nwRefused(verdict.refusal), QuicCloseCircumstance.HandshakeFailed)
            }
        }
    }
}

/**
 * Starts this connection and suspends until Network.framework says it is ready or refuses it, as [life] records. A
 * caller's cancellation cancels the connection.
 */
internal suspend fun NwConnection.verdict(life: NwLife): NwVerdict =
    suspendCancellableCoroutine { waiting ->
        start { change ->
            when (val settled = life.changed(change)) {
                is NwSettled.First -> waiting.resume(settled.verdict)
                is NwSettled.Not -> Unit
            }
        }
        waiting.invokeOnCancellation {
            life.cancelled()
            cancel()
        }
    }

/** A connection Network.framework refused for [refusal]: under a pin, the radio offering no path. */
private fun FirstPin.nwRefused(refusal: NetworkRefusal): Raised =
    when (this) {
        is FirstPin.Default -> Raised.NetworkRefused(refusal)
        is FirstPin.Radio -> noPath(refusal)
    }

internal actual fun closeNwSocket(socket: NwSocket) {
    socket.life.cancelled()
    socket.connection.cancel()
}

internal actual fun nwSocketIo(
    socket: StackSocket.Network,
    wake: () -> Unit,
): SocketIo {
    val io = with(socket.socket) { NwIo(connection, life, peer, host, port, wake) }
    io.start()
    return SocketIo(io, SocketRefs(SocketRef { PollHandle.NotPolled }, SocketRef { PollHandle.NotPolled }))
}
