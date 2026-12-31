@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h1.server

import com.ditchoom.http.AbsoluteTarget
import com.ditchoom.http.ContentLength
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.TargetForm
import com.ditchoom.http.TrailersNotSent
import com.ditchoom.http.UnreadableContentLength
import com.ditchoom.http.Unsupported
import com.ditchoom.http.checkField
import com.ditchoom.http.first
import com.ditchoom.http.h1.Answered
import com.ditchoom.http.h1.ContentFramingMismatch
import com.ditchoom.http.h1.FramingConflict
import com.ditchoom.http.h1.H1AnswerEvents
import com.ditchoom.http.h1.H1Exchange
import com.ditchoom.http.h1.H1InterimAnswer
import com.ditchoom.http.h1.H1Server
import com.ditchoom.http.h1.NotAFinalStatus
import com.ditchoom.http.h1.UpgradeMismatch
import com.ditchoom.http.nameIs
import com.ditchoom.http.server.ContentClip
import com.ditchoom.http.serving.HeadAnswer
import com.ditchoom.http.serving.RespondAsk
import com.ditchoom.http.serving.ServingLane
import com.ditchoom.http.valueBytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Machine

/** The answer to a request that switches protocols has no content of its own: [then] is the machine of what follows it. */
internal class SwitchTo(
    val then: Machine,
) : MessageContent {
    override fun writeTo(out: ContentOutlet) = Unit
}

/** One request of an HTTP/1.1 server: the [ServingLane] of every version, on [H1Server]. An exchange has no code of its own to be cut with. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http1Lane(
    private val served: Http1ServedCore,
    val exchange: H1Exchange,
    head: RequestHead,
) : ServingLane<H1Server, EndCode>(served, head, PIECE_BYTES),
    H1AnswerEvents {
    /** How the answer's content is framed, as far as trailers go: the handler's own coroutine writes and reads it. */
    private sealed interface Trailing {
        object Chunks : Trailing

        object Length : Trailing
    }

    private var trailing: Trailing = Trailing.Chunks

    override val number: Long get() = exchange.sequence

    override val cancelCode: EndCode get() = EndCode.None

    override val internalErrorCode: EndCode get() = EndCode.None

    // RFC 9112 section 3.2.2: a target that is a URL, or a CONNECT's, names it, whatever Host says.
    override val authority: RequestAuthority
        get() =
            when {
                head.method == Method.Connect -> RequestAuthority.of(head.target.text)
                head.targetForm == TargetForm.Absolute -> AbsoluteTarget.of(head.method, head.target).authority
                else -> super.authority
            }

    // ── the handler's side ───────────────────────────────────────────────────────────────────────────────────────────

    override fun answer(
        with: ResponseHead,
        content: MessageContent,
        length: Long,
    ): Boolean {
        if (with.fields.first(FieldNames.ContentLength, { true }, { false })) trailing = Trailing.Length
        return super.answer(with, content, length)
    }

    // Trailers go behind chunks alone (RFC 9112 section 7.1.2), and never say how a message is framed (RFC 9110 section 6.5.1).
    override suspend fun closeWrite(fields: Fields): Outcome<Unit, TrailersNotSent> {
        if (fields.size > 0) {
            for (i in 0 until fields.size) {
                if (fields.nameIs(i, FieldNames.ContentLength) ||
                    !isWellFormed(fields, i)
                ) {
                    return Outcome.failed(FieldNotAllowed(fields.name(i)))
                }
            }
            if (head.version == HttpVersion.Http10) return Outcome.failed(Unsupported(HttpVersion.Http10))
            if (trailing == Trailing.Length) return Outcome.failed(FieldNotAllowed(fields.name(0)))
        }
        return super.closeWrite(fields)
    }

    // ── the lane's side ──────────────────────────────────────────────────────────────────────────────────────────────

    override fun handlerReturnedOn(server: H1Server) {
        server.handlerReturned(exchange)
        served.handlerReturned()
    }

    override fun cutOn(
        server: H1Server,
        code: EndCode,
    ) = server.handlerLeft(exchange)

    override fun handlerThrewOn(
        server: H1Server,
        cause: Throwable,
    ) = server.handlerThrew(exchange, cause)

    override fun respondOn(
        server: H1Server,
        ask: RespondAsk.Head,
    ): HeadAnswer {
        val with = spoken(ask.head)
        val content = if (ContentClip.of(head.method, with) === ContentClip.Pass) ask.content else MessageContent.None
        return given(with) {
            val answered =
                if (ask.content is SwitchTo) {
                    server.switchTo(exchange, with, ask.content.then)
                } else {
                    server.respond(exchange, with, content, ask.length)
                }
            // An exchange that takes no answer has an end of its own, which says why.
            if (answered == Answered.Taken) HeadAnswer.Taken else HeadAnswer.Gone
        }
    }

    override fun interimOn(
        server: H1Server,
        with: ResponseHead,
    ): HeadAnswer =
        given(with) {
            when (server.interim(exchange, spoken(with))) {
                H1InterimAnswer.Taken -> HeadAnswer.Taken
                H1InterimAnswer.Busy -> HeadAnswer.Busy
                H1InterimAnswer.Gone -> HeadAnswer.Gone
                H1InterimAnswer.Closed -> HeadAnswer.Closed
                H1InterimAnswer.WrongStatus -> HeadAnswer.Refused(StatusNotAllowedHere(with.status))
            }
        }

    override fun continueOn(server: H1Server): HeadAnswer {
        server.contentWanted(exchange)
        return HeadAnswer.Taken
    }

    override fun answerWritten() = answerOver(End.WeFinished)

    // The end of the exchange comes with that of the request's content; the answer may have been over long before.
    override fun ended(end: End) {
        if (!isOver()) super.ended(end)
    }

    // A handler that serves every version may name another one: the connection has the word.
    private fun spoken(head: ResponseHead): ResponseHead =
        if (head.version.major == 1) head else ResponseHead(head.status, HttpVersion.Http11, head.fields)

    private inline fun given(
        head: ResponseHead,
        give: () -> HeadAnswer,
    ): HeadAnswer =
        try {
            give()
        } catch (_: ContentFramingMismatch) {
            HeadAnswer.Refused(framingRefused(head))
        } catch (_: FramingConflict) {
            HeadAnswer.Refused(FieldNotAllowed(FieldNames.TransferEncoding))
        } catch (_: UpgradeMismatch) {
            HeadAnswer.Refused(StatusNotAllowedHere(head.status))
        } catch (_: NotAFinalStatus) {
            HeadAnswer.Refused(StatusNotAllowedHere(head.status))
        } catch (_: InvalidSyntax) {
            HeadAnswer.Refused(syntaxRefused(head))
        }

    /** Why a head whose framing its content, its status or the client's version does not allow cannot go. */
    private fun framingRefused(head: ResponseHead): Failure {
        val fields = head.fields
        if (fields.first(FieldNames.TransferEncoding, { true }, { false })) return FieldNotAllowed(FieldNames.TransferEncoding)
        if (head.status.forbidsContent) return FieldNotAllowed(FieldNames.ContentLength)
        return fields.first(
            FieldNames.ContentLength,
            { at ->
                fields.valueBytes(at) { octets, from, to ->
                    ContentLength.read(octets, from, to).fold({ LengthMismatch(it, 0L) }, { UnreadableContentLength })
                }
            },
            { UnreadableContentLength },
        )
    }

    /** The field that would break the head's lines (RFC 9112 section 11.1: response splitting). */
    private fun syntaxRefused(head: ResponseHead): Failure {
        for (i in 0 until head.fields.size) if (!isWellFormed(head.fields, i)) return FieldNotAllowed(head.fields.name(i))
        return StatusNotAllowedHere(head.status)
    }

    private fun isWellFormed(
        fields: Fields,
        at: Int,
    ): Boolean =
        try {
            fields.valueBytes(at) { octets, from, to -> checkField(fields.name(at), octets, from, to) }
            true
        } catch (_: InvalidSyntax) {
            false
        }

    private companion object {
        /** One handover of content: a chunk of the wire, and what the client's silence is counted by. */
        const val PIECE_BYTES = 64 * 1024
    }
}
