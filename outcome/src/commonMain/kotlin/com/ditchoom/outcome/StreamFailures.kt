package com.ditchoom.outcome

/**
 * What a call on a stream of bytes can answer, one type for each family of calls. A call names only the failures it can really have, so
 * a `when` over its answer needs no `else`; whoever does not care keeps the wide `Failure`.
 *
 * ```text
 * call                                                   answers
 * read { }, read(atLeast = n) { }                        ReadAtLeastFailed  = TransferFailed | LimitExceeded
 * read(decoder) { }                                      ReadFailed         = TransferFailed | NotDecoded
 * readEach(decoder) { }                                  ReadEachStopped    = End | NotDecoded
 * awaitRoom                                              TransferFailed     = End | DeadlinePassed
 * write(bytes), flush                                    SendFailed         = TransferFailed | Busy | TooLarge | LengthMismatch
 * write { }, write(value, encoder), queue(value, codec)  WriteFailed        = SendFailed | NotEncoded
 * closeWrite()                                           CloseWriteFailed   = TransferFailed | HalfCloseNotOnTheWire
 * readAll, retainAll                                     ReadAllFailed      = End | PartAlreadyRead
 * trySend, tryFinish                                     TrySendFailed      = End | Busy | TooLarge
 * MessageOut.send                                        MessageNotSent     = TransferFailed | TooLarge
 * ReceivedMessage.readAll                                MessageNotRead     = TransferFailed | PartAlreadyRead
 * ```
 *
 * `copy` and `forwardTo` read from one stream and write to another and answer `Failure`: what they answer does not say which side failed.
 *
 * None of these families grows: a new case would be a new major version, so nobody has to guess at a `when`.
 *
 * What the plain calls of the bytes of a stream answer: it ended ([End]), or the wait was longer than the call allowed ([DeadlinePassed]).
 * A write that ended or passed its deadline with part of it out says how much in [DeadlinePassed.bytesTaken]. Every other family below
 * contains this one, so what handles a [TransferFailed] handles those too.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface TransferFailed :
    ReadFailed,
    ReadAtLeastFailed,
    SendFailed,
    CloseWriteFailed,
    MessageNotSent,
    MessageNotRead

/**
 * What a `read` answers: the stream [End]ed, the wait passed ([DeadlinePassed]), or the stream cannot
 * hold what the reader's block left unread and still ask for more ([LimitExceeded]; QUIC and WebTransport streams read in place). Nothing was
 * taken from the stream that the block did not read; after a [DeadlinePassed] or a [LimitExceeded] the stream is open and can be read again.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface ReadAtLeastFailed : Failure

/**
 * What `read(decoder)` answers: the stream [End]ed, the wait passed ([DeadlinePassed]), or the decoder would not have the message
 * ([NotDecoded]), which is skipped so that the next read goes on after it.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface ReadFailed : Failure

/**
 * What a write that builds or encodes answers: the stream [End]ed, the wait passed ([DeadlinePassed]), the encoder or builder threw
 * ([NotEncoded]: nothing was sent, and the stream goes on), or the value is more than the stream takes in one piece ([TooLarge]: QUIC and
 * WebTransport streams; nothing was sent).
 */
@OptIn(ProtocolAuthor::class)
public sealed interface WriteFailed : Failure

/**
 * What `closeWrite()` answers: the stream [End]ed another way first, the wait passed ([DeadlinePassed]), or this platform cannot half-close
 * ([HalfCloseNotOnTheWire]: nothing was sent and the direction is still open).
 */
@OptIn(ProtocolAuthor::class)
public sealed interface CloseWriteFailed : Failure

/**
 * What `readAll` and `retainAll` answer: the stream [End]ed any way but in order, or an earlier read took a part of it, so what is left would
 * not be the whole ([PartAlreadyRead]).
 */
@OptIn(ProtocolAuthor::class)
public sealed interface ReadAllFailed : Failure

/**
 * What `trySend` and `tryFinish` answer, which never wait: the stream [End]ed, something is full right now ([Busy]), or the value does not fit
 * ([TooLarge]). Nothing was sent. What the encoder throws is thrown, as the call says; it is not an answer.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface TrySendFailed : Failure

/**
 * What the sending of a message answers: the channel [End]ed, the wait passed ([DeadlinePassed]), or the message is over what the peer takes
 * ([TooLarge]). A message is sent whole or not at all as far as the sender can tell; [DeadlinePassed.bytesTaken] and the [End] say where it stopped.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface MessageNotSent : Failure

/**
 * What `ReceivedMessage.readAll` answers: the channel [End]ed, the wait of the receive passed ([DeadlinePassed]; the channel keeps what came
 * for the next one), or a block was lent a piece of the message before, so what is left would not be the whole ([PartAlreadyRead]).
 */
@OptIn(ProtocolAuthor::class)
public sealed interface MessageNotRead : Failure

/**
 * The decoder of a `read` would not have a message, and threw [cause]. The message was skipped, the link is open, and the next read goes on
 * after it. (A message whose end cannot be found answers an [End] instead.) The text names no cause: read [cause].
 */
@OptIn(ProtocolAuthor::class)
public class NotDecoded
    @InternalOutcomeApi
    constructor(
        public val cause: Exception,
    ) : ReadFailed,
        ReadEachStopped {
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/NotDecoded"
    }

/**
 * The whole of a message or of a stream was asked for, but an earlier read had taken a part of it, which its caller has or let go. What is
 * left alone is never answered as the whole. Nothing was read: go on piece by piece (`readEach`), or leave the rest.
 */
@OptIn(ProtocolAuthor::class)
public object PartAlreadyRead :
    ReadAllFailed,
    MessageNotRead {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/PartAlreadyRead"
}

/**
 * `closeWrite()` on a connection whose platform cannot put a FIN on the wire while reads stay open: Network.framework under
 * TLS completes the final send and sends nothing, neither close_notify nor a FIN. Nothing was sent; the direction is still open, and ends
 * only when the connection does (`close` or `abort`).
 */
@OptIn(ProtocolAuthor::class)
public object HalfCloseNotOnTheWire : CloseWriteFailed {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Tcp/HalfCloseNotOnTheWire"
}

/**
 * A stream with a declared length was given [sent] bytes of content where it declared [declared] (an HTTP request or answer with a
 * `Content-Length`, or none at all for a status that has no content). Nothing of the refused bytes was sent; the stream is as it was.
 */
@OptIn(ProtocolAuthor::class)
public class LengthMismatch(
    public val declared: Long,
    public val sent: Long,
) : SendFailed {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/LengthMismatch(declared=$declared, sent=$sent)"
}

/**
 * What a send of bytes answers (`write` of bytes, `flush`): the stream [End]ed, the wait passed ([DeadlinePassed]), another call holds the
 * sender ([Busy]; a WebTransport stream whose first write is placing its header), the bytes are more than the stream takes ([TooLarge]), or
 * the stream's declared length would be broken ([LengthMismatch]). `flush` answers what a send queued before it met.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface SendFailed : WriteFailed

/**
 * How a loop of reads with a decoder (`readEach(decoder)`) stopped: the [End] of the link, or a message the decoder would not have
 * ([NotDecoded]), after which reading can go on.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface ReadEachStopped : Failure
