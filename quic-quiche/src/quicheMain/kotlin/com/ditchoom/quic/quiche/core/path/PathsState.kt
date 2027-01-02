@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: where a client's paths stand is held here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.anyOfItsFamily
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin

/** Whether the socket a client's path leaves from is open, as its loop last said. */
internal sealed interface CarryingSocket {
    data object Open : CarryingSocket

    /** It failed for good, as [fault] says: the connection has no path until another socket carries. */
    class Gone(
        val fault: SocketFault,
    ) : CarryingSocket
}

/**
 * Who asked for the move that is open. One that a silence or a late answer asked for is given up once the path answers: it was loss, not a
 * dead path.
 */
internal sealed interface Asker {
    /** The route, the system or the app; and nobody, while no move is open. */
    data object Monitor : Asker

    /** The rebind ladder of a silent path, before whose packet [next] it asked: only an answer to that one or a later one says the path answers now. */
    class Rebind(
        val next: Long,
    ) : Asker

    /** An answer that was only late asked another network, [toward]. */
    class Early(
        val toward: MoveWanted,
    ) : Asker
}

/**
 * Whether a client has a move open: a second socket asked of the loop and not answered, being probed or stranded, or a
 * socket waiting for a spare id; or landing, quiche migrated and the loop's promotion awaited, which is past giving up.
 */
internal enum class Moving { Settled, Open, Landing }

/**
 * Where a client's paths stand, each fact held once: the move, a want that waits to become one, who asked for them, whether the carrying
 * socket is open, and whether its path answered since the last validation began. Inside the connection only.
 */
@Confined
internal class PathState(
    first: Move,
    private var home: SocketPin,
) {
    var move: Move = first
        private set
    var held: HeldMove = HeldMove.None
        private set
    var asker: Asker = Asker.Monitor
        private set
    var socket: CarryingSocket = CarryingSocket.Open
        private set
    var carryingHeard = Answered.Not
        private set

    /** What is held beside the path that carries. */
    var several: Several = Several.Off
        private set

    /** The move stands at [next] from now on. */
    fun stands(next: Move) {
        move = next
    }

    /** What waits to move is [next] from now on. */
    fun holds(next: HeldMove) {
        held = next
    }

    /** Both ends hold several paths: [paths] says what is beside the one that carries. */
    fun holds(paths: SeveralPaths) {
        several = Several.On(paths)
    }

    fun askedBy(who: Asker) {
        asker = who
    }

    fun carriedBy(now: CarryingSocket) {
        socket = now
    }

    /** The carrying path answered. */
    fun heard() {
        carryingHeard = Answered.Yes
    }

    /** A validation begins: the carrying path has not answered through it yet. */
    fun validating() {
        carryingHeard = Answered.Not
    }

    /** Whether a move is open; without a carrying socket a landing that is not proven can still be given up. */
    fun moving(): Moving =
        when (val now = move) {
            is Move.Landing -> if (now.promotion is Promotion.Validating && socket is CarryingSocket.Gone) Moving.Open else Moving.Landing
            is Move.Settled, is Move.Unfinished -> now.moving(held)
        }

    /**
     * Wherever the network this connection was opened on leaves from, in the family of the socket it carries on: the default route, or the
     * radio it was put on beside that one, which is all it may use.
     */
    fun anywhere(): MoveWanted {
        val bind = move.carrying().key.anyOfItsFamily()
        return when (val on = home) {
            is SocketPin.Default -> MoveWanted(bind, RttPrior.CONFIGURED)
            is SocketPin.Network -> MoveWanted(bind, RttPrior.CONFIGURED, on.id, pin = on)
        }
    }

    /** The radio this connection was put on is on the network [pin] names now. One on the default route stays there, wherever it is asked for. */
    fun radioIsOn(pin: SocketPin) {
        if (home is SocketPin.Network && pin is SocketPin.Network) home = pin
    }

    /** After each event: a move that ended belongs to nobody, and the next one is the monitor's until a silence asks. */
    fun rest() {
        if (asker !is Asker.Monitor && moving() == Moving.Settled) asker = Asker.Monitor
    }
}
