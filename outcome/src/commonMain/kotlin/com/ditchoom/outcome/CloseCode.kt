package com.ditchoom.outcome

/**
 * The code an application closes a connection or a session with, and reads the peer's with: its own type, so the meaning is a name and never a
 * bare number or a text. An app writes an enum, and the number is what the peer sees on the wire.
 *
 * ```kotlin skip="ChatClose is declared by the samples' own fixtures"
 * enum class ChatClose(override val code: Long) : CloseCode { UserLeft(1), TooManyMessages(2) }
 * ```
 *
 * ```kotlin given="connection: QuicConnection, end: End"
 * connection.close(ChatClose.TooManyMessages)
 *
 * when (val said = end.closedWith<ChatClose>()) {
 *     is PeerSaid.Known -> react(said.code)   // a ChatClose: a `when` over it needs no else
 *     is PeerSaid.Unknown -> log(said.wire)   // a number this app does not have
 *     PeerSaid.NoClose -> reconnect()         // it did not end by a close of the peer's app
 * }
 * ```
 *
 * The number must be one the protocol can carry: `0` to 2^62 - 1 on QUIC, `0` to 2^32 - 1 on WebTransport. The compiler cannot see it, nor that
 * two entries share a number, so a close checks the number when it is used, and a number outside the range is refused with [CodeOutOfRange]
 * before anything is sent.
 */
public interface CloseCode : WireCode {
    /** The number the peer sees. */
    public val code: Long

    override val wire: Long get() = code
}

/**
 * A code of the peer's protocol stack (a QUIC transport error), not one its application chose. A close with such a code is never what
 * [closedWith] answers [PeerSaid.Known] or [PeerSaid.Unknown] for.
 */
public interface StackCode : WireCode

/** What a peer's end says of the code its application closed with, as [closedWith] reads it. */
public sealed interface PeerSaid<out C : CloseCode> {
    /** The peer's application closed with [code], one of this app's own. */
    @Value
    public class Known<out C : CloseCode>(
        public val code: C,
    ) : PeerSaid<C>

    /** The peer's application closed with [wire], a number none of this app's codes has. */
    @Value
    public class Unknown(
        public val wire: Long,
    ) : PeerSaid<Nothing>

    /** The end was not a close by the peer's application: a finish, a reset, a loss, or its protocol stack's own error. */
    public object NoClose : PeerSaid<Nothing> {
        override fun toString(): String = "PeerSaid.NoClose"
    }
}

/**
 * Reads how the peer's application closed, in the code type [C] of this app.
 *
 * ```kotlin given="end: End"
 * when (val said = end.closedWith<ChatClose>()) {
 *     is PeerSaid.Known -> when (said.code) { ChatClose.UserLeft -> forget(); ChatClose.TooManyMessages -> slowDown() }
 *     is PeerSaid.Unknown -> log(said.wire)
 *     PeerSaid.NoClose -> reconnect()
 * }
 * ```
 */
public inline fun <reified C> End.closedWith(): PeerSaid<C> where C : Enum<C>, C : CloseCode =
    closedWith { wire -> enumValues<C>().firstOrNull { it.code == wire } }

/** [closedWith] for a code type that is no enum: [decode] answers the code of a number, or nothing when it is none of them. */
public inline fun <C : CloseCode> End.closedWith(decode: (Long) -> C?): PeerSaid<C> {
    if (this !is End.PeerClosed) return PeerSaid.NoClose
    val code = code
    if (code !is WireCode || code is StackCode) return PeerSaid.NoClose
    val known = decode(code.wire)
    return if (known != null) PeerSaid.Known(known) else PeerSaid.Unknown(code.wire)
}

/** [code] as a number a protocol carries from 0 to [most]; [CodeOutOfRange] for one outside it, before anything is sent. */
public fun CloseCode.checkedTo(most: Long): Long {
    val number = code
    if (number < 0 || number > most) throw CodeOutOfRange(number)
    return number
}

/**
 * Why a text for a standard's text field was refused, before anything was closed or sent. [Empty] and [Malformed] are about the text, [TooLong]
 * about the standard's limit; to cut on purpose, a text type's `cut`.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface TextRefused : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    /** There was no text: send none by the call that takes no text. */
    public object Empty : TextRefused {
        override fun toString(): String = "TextRefused.Empty"
    }

    /** The text is not well-formed UTF-8 (a String with half a character, or bytes): the first bad sequence starts [at] bytes (or characters, in a String) in. */
    @Value
    public class Malformed(
        public val at: Int,
    ) : TextRefused

    /** The text is [bytes] bytes of UTF-8 and the standard's field takes [most]. */
    @Value
    public class TooLong(
        public val bytes: Int,
        public val most: Int,
    ) : TextRefused
}
