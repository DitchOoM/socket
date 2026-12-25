package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * What one protocol's bytes look like, as numbers 0..255, for the scenarios to cut and time.
 *
 * @property answer the bytes whose arrival, the last one included, answers the read; a read is answered by nothing less.
 * @property content what the read answers with when [answer] was whole.
 * @property contentFrom the first index of [answer] that is what the read is for (a part of the head, before it, is not).
 * @property lead how many bytes at the start of [answer] begin the wait, for a read whose wait runs from a first byte (a head's wait begins at the
 *   head's first byte, not at the connection's opening): every scenario sends them at once, and the scenario begins with them there. Zero for a wait
 *   that runs from the call.
 * @property nothing pieces that are whole, are valid and carry nothing the read is for, by name: an empty frame, an unknown frame, a ping,
 *   a keep-alive, a comment, an interim head. A protocol lists the ones it has; one with none lists none.
 */
@ExperimentalIoApi
public class WaitWire(
    public val answer: List<Int>,
    public val content: List<Int> = answer,
    public val contentFrom: Int = answer.size,
    public val lead: Int = 0,
    public val nothing: Map<String, List<Int>> = emptyMap(),
) {
    init {
        require(answer.isNotEmpty()) { "an answer is at least one byte" }
        require(lead in 0 until answer.size) { "lead $lead leaves nothing of the answer of ${answer.size} bytes" }
        require(contentFrom in 0..answer.size) { "contentFrom $contentFrom is outside the answer of ${answer.size} bytes" }
        require((answer + nothing.values.flatten() + content).all { it in 0..255 }) { "bytes are 0..255" }
    }
}

/** What an arrival is, as a rule counts it. */
@ExperimentalIoApi
public sealed interface PieceKind {
    /** A part of the answer that does not complete it and carries none of what the read is for (a part of a head). */
    public data object Head : PieceKind

    /** A part of the answer that does not complete it and carries bytes of what the read is for. */
    public data object Content : PieceKind

    /** A whole piece that carries nothing. */
    @Value
    public class Nothing(
        public val name: String,
    ) : PieceKind

    /** The bytes that complete the answer. */
    public data object Last : PieceKind
}

/** The peer's [bytes] arrive [at] after the script began. */
@ExperimentalIoApi
public class TimedPiece(
    public val at: Duration,
    public val bytes: List<Int>,
    public val kind: PieceKind,
)

/**
 * What the peer sends and when, on the test's hand clock (the virtual time of its scheduler). Nothing arrives that is not here, and the
 * stream is then silent and open.
 */
@ExperimentalIoApi
public class PeerScript(
    /** In the order of [TimedPiece.at]. */
    public val pieces: List<TimedPiece>,
    /** The spans in which our own side reads nothing, in the order of [ReadsStopped.from]; only a subject that [ReadsStop.Played] has any. */
    public val stops: List<ReadsStopped> = emptyList(),
) {
    /** Starts the script: [deliver] is called with each piece's bytes at its time, in [scope]. Nothing is delivered before the time is up. */
    public fun playInto(
        scope: CoroutineScope,
        deliver: (List<Int>) -> Unit,
    ) {
        scope.launch {
            var last = Duration.ZERO
            for (piece in pieces) {
                delay(piece.at - last)
                last = piece.at
                deliver(piece.bytes)
            }
        }
    }
}

/**
 * Our own side stops reading at [from] (every receive chunk is held, as a lane tells its machine with `Outlet.readsStarved`) and goes on
 * at [until]. The peer is not slow in it: a wait for the peer's bytes does not run meanwhile.
 */
@ExperimentalIoApi
public class ReadsStopped(
    public val from: Duration,
    public val until: Duration,
) {
    override fun toString(): String = "reads stopped $from..$until"
}

/**
 * What a subject does with the scenario [WaitScenario.OurSideStops]. A subject must say: a protocol that has a wait for the peer's bytes and
 * a side that can stop reading must not count the time in which only this side was at fault.
 */
@ExperimentalIoApi
public sealed interface ReadsStop {
    /** The subject's reader follows [PeerScript.stops]: it stops and starts the reads of its own side as the script says. */
    public data object Played : ReadsStop

    /** The subject cannot be asked, and why (its wait is a caller's own call, or its rig has no lane that holds chunks). */
    @Value
    public class Cannot(
        public val why: String,
    ) : ReadsStop
}
