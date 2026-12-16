package com.ditchoom.sansio

/**
 * What a replay needs to know about a protocol, to play a recording of its sessions on the test kit
 * (`sans-io-testkit`: `replayTest`, `play`). A player is made for one replay: it may keep what the calls it repeats were
 * answered, and [answers] tells it.
 *
 * ```
 * class ChatPlayer : Player {
 *     override val machine = "chat/1"                               // changes when the recorded bytes would mean something else
 *     override fun session(at: Where.Session): Session = chatSession()
 *     override fun again(session: Session, call: RecordedCall): Op = Say(call.parts.textOf(0))
 * }
 * ```
 */
@ExperimentalSansIoApi
public interface Player {
    /**
     * The machine this plays and its revision, one line (`http1-client/1`). A recording says which machine made it, and is
     * refused by a player of another: its bytes would be read as something they were not.
     */
    public val machine: String

    /** A fresh session with a fresh machine for the recorded session [at]: the same plan, limits and settings that session had. */
    public fun session(at: Where.Session): Session

    /**
     * An operation that does to [session]'s machine what the recorded [call] did, and touches the session through nothing but
     * its machine. It is placed and submitted where the recording placed and submitted the call.
     */
    public fun again(
        session: Session,
        call: RecordedCall,
    ): Op

    /**
     * Which byte parts of [call] are its contents (a request's body), as indexes into [CallParts]: what a scrub overwrites when
     * it is asked to scrub contents. None by default: a player that does not say keeps every part, so a scrub never guesses.
     */
    public fun contentParts(call: RecordedCall): IntRange = IntRange.EMPTY

    /** What the repeated calls were answered so far, in the order they were repeated; empty for a player that keeps none. */
    public fun answers(): List<PlayedCall> = emptyList()
}

/** A call the app made to a session, as the recording kept it: place [seq] of [session], [parts] what it asked. */
@ExperimentalSansIoApi
public class RecordedCall(
    public val session: Where.Session,
    public val seq: Seq,
    public val parts: CallParts,
) {
    override fun toString(): String = "RecordedCall($session #${seq.raw}, $parts)"
}

/** What a repeated call was answered by the new code: the [answer] its [session] gave place [seq] (a player's own type). */
@ExperimentalSansIoApi
public class PlayedCall(
    public val session: Where.Session,
    public val seq: Long,
    public val answer: Any,
) {
    override fun toString(): String = "PlayedCall($session #$seq: $answer)"
}
