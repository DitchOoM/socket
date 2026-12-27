package com.ditchoom.sansio

import com.ditchoom.outcome.Failure

/**
 * What a protocol says about itself, once: enough to record, play and scrub its sessions. [name] is written in every
 * recording file (`http1-client/1`) and changes when the recorded bytes would mean something else.
 *
 * ```
 * class ChatProtocol : Protocol("chat/1") {
 *     override val bytesEncoding get() = BytesEncoding.Plain
 *     override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = ChatSession()
 * }
 * ```
 */
@ExperimentalSansIoApi
public abstract class Protocol(
    public val name: String,
) {
    /**
     * How the bytes the peer sends are written: [BytesEncoding.Plain], or [BytesEncoding.Layer] naming the layer that compresses
     * or encrypts them. A scrub searches those bytes as they are in the file, so it says it could not check where a layer is
     * named. There is no default: a protocol must answer.
     */
    public abstract val bytesEncoding: BytesEncoding

    /** A new session of this protocol. [onMessage] gets each message the peer sent that nobody asked for. */
    public abstract fun newSession(onMessage: (Any) -> Unit): ProtocolSession

    /**
     * Which byte parts of [call] are its contents (a request's body), as indexes into [CallParts]: what a scrub overwrites when
     * it is asked to scrub contents. None by default, so a scrub never guesses.
     */
    public open fun contentParts(call: CallParts): IntRange = IntRange.EMPTY
}

/**
 * One session of a [Protocol]: makes its machines, and makes a recorded call again.
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol's session), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface ProtocolSession : MachineFactory {
    /** The session's limits; [Limits.Default] unless it says more. */
    public val limits: Limits get() = Limits.Default

    /** What the session does after a link ends; [Reconnect.Never] unless it says more. */
    public val reconnect: Reconnect get() = Reconnect.Never

    /**
     * An operation that does to this session's machine what the recorded [call] did. It is placed and submitted where the
     * recording placed and submitted the call, and answers through [reply].
     */
    public fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op

    /** A replay made [session] for these machines, and has not played anything yet: for a protocol whose calls need the session they are placed in. */
    public fun replayedIn(session: Session) {
    }

    /**
     * An event this protocol told its own recording ([Replaying.On.lane] for the session), given back where the recording has it: what
     * another thread made the lane do and no fact of a session says. One told while the lane was reading, writing or ending is given
     * before that call is made again, so its machine knows it in time.
     */
    public fun told(event: CallParts) {
    }

    /**
     * The app gave a received message back: place [seq] of the session's ring numbered [ring], as [how]. A protocol that looks after places
     * a ring no longer holds answers for them here; the others settle the ring.
     */
    public fun handled(
        session: Session,
        ring: Int,
        seq: Seq,
        how: Settlement,
    ): Settle = session.settleRing(ring, seq, how)
}

/** How a machine answers a call. The first answer counts; a later one gets [Settle.AlreadySettled]. */
@ExperimentalSansIoApi
@SubclassOptInRequired(InternalSansIoApi::class)
public interface Reply<in A : Any> {
    /** The call succeeded with [value]. */
    public fun ok(value: A): Settle

    /** The call failed, for [why]. */
    public fun failed(why: Failure): Settle

    /**
     * The call is about to hand its store a record, as [Session.storing]: for a repeated call, which knows no session. In a replay the
     * recording holds the store's answer, so a store that a replay plays with never settles.
     *
     * @throws NothingStored unless the one who made this reply keeps the call's appends, as a replay does.
     */
    public fun storing(): StorePlace = throw NothingStored()
}

/** [Reply.storing] was asked of a reply that keeps no appends. */
@ExperimentalSansIoApi
public class NothingStored : IllegalStateException()

/** How the bytes a peer sends are written, as a [Protocol] says. */
@ExperimentalSansIoApi
public sealed interface BytesEncoding {
    /** The bytes are the protocol's own text or framing, with nothing compressed or encrypted in them. */
    public object Plain : BytesEncoding {
        override fun toString(): String = "BytesEncoding.Plain"
    }

    /** A layer named [name] (`HPACK`, `permessage-deflate`) compresses or encrypts what the peer sends: a secret is not in the file as plain bytes. */
    public class Layer(
        public val name: String,
    ) : BytesEncoding {
        override fun toString(): String = "BytesEncoding.Layer($name)"
    }
}

/** What a repeated call was answered by the new code: the [answer] its [session] gave place [seq] (a protocol's own type). */
@ExperimentalSansIoApi
public class PlayedCall(
    public val session: Where.Session,
    public val seq: Long,
    public val answer: Any,
) {
    override fun toString(): String = "PlayedCall($session #$seq: $answer)"
}
