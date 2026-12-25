package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Origin
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectReplyBase
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Url
import com.ditchoom.http.nameIs
import com.ditchoom.sansio.Fields

/** Where a call goes: the origin of the hop under way with its connections, and the redirects behind it. One [close] ends all it holds. */
internal class RedirectJourney(
    private val sites: Sites,
    private val buffers: BufferFactory,
) {
    /** The way so far: nowhere, through redirects to [Of]'s reply, or through some to a hop that got none. */
    private sealed interface Trail {
        val chain: RedirectChain

        object None : Trail {
            override val chain: RedirectChain get() = RedirectChain.None
        }

        class Of(
            val reply: RedirectReply,
        ) : Trail {
            override val chain: RedirectChain get() = reply.chain
        }

        object Broken : Trail {
            override val chain: RedirectChain get() = RedirectChain.None
        }
    }

    private var trail: Trail = Trail.None

    /** The fields of the hop under way when it is not the first: the journey's own, given back with the next hop's. */
    private var hopFields: Fields = Fields.Empty

    /** Where the call's own request goes. */
    private lateinit var first: Origin
    lateinit var origin: Origin
        private set
    lateinit var site: Site
        private set

    val chain: RedirectChain get() = trail.chain

    /** Whether the call's first answer led on. */
    val isUnderWay: Boolean get() = trail !== Trail.None

    fun begin(to: Origin) {
        trail = Trail.None
        first = to
        goTo(to)
    }

    /** The client forgot [site] since: the origin's of now. */
    fun lookUpAgain() = goTo(origin)

    private fun goTo(to: Origin) {
        origin = to
        site = sites.at(to)
    }

    /** The call's own request, as the follower reads it. */
    fun asked(draft: RequestDraft): RedirectRequest {
        val target = draft.head.target
        val content =
            when (val content = draft.content) {
                RequestContent.None -> RedirectContent.None
                is RequestContent.Whole -> RedirectContent.Again(content.bytes)
                is RequestContent.Written -> RedirectContent.Once
            }
        val url =
            when (val at = origin) {
                is Origin.Http -> Url.Http(at, target)
                is Origin.Https -> Url.Https(at, target)
            }
        return RedirectRequest(draft.head.method, url, draft.fields, content)
    }

    /** The next hop is [request]: [draft] becomes it. */
    fun hop(
        request: RedirectRequest,
        draft: RequestDraft,
    ) {
        val before = site
        goTo(request.url.origin)
        if (site !== before) before.unused()
        val next = FieldList(buffers)
        next.add(FieldNames.Host, site.authority)
        for (i in 0 until request.fields.size) {
            if (!request.fields.nameIs(i, FieldNames.Host) &&
                !draft.withdraws(request.fields, i)
            ) {
                next.addBinary(request.fields.name(i), request.fields.value(i))
            }
        }
        releaseFields()
        hopFields = next
        draft.asksWith(next, request.fields)
        draft.becomes(RequestHead(request.method, request.url.target, HttpVersion.Http11, next), request.content === RedirectContent.None)
    }

    /** It led to [reply], held until [close]. */
    fun arrived(reply: RedirectReply) {
        trail = Trail.Of(reply)
    }

    /** It led to a hop that got no answer. */
    fun broke() {
        if (trail === Trail.None) trail = Trail.Broken
    }

    /** From the call's own origin again: another run of the call. */
    fun restart() {
        if (origin == first && !isUnderWay) return
        close()
        begin(first)
    }

    /** The fields of the hop under way are the caller's from here: an attempt that was left still has them, and releases them. */
    fun giveUpFields(): Fields = hopFields.also { hopFields = Fields.Empty }

    /** The journey is over: what its last reply and its hop's fields held goes back. */
    fun close() {
        closeReply()
        releaseFields()
    }

    private fun closeReply() {
        val went = trail
        trail = Trail.None
        if (went is Trail.Of) went.reply.close()
        site.unused()
    }

    private fun releaseFields() {
        val last = hopFields
        hopFields = Fields.Empty
        if (last is FieldList) last.release()
    }
}

/** The answer of the hop [of] an exchange made last: what the follower looks at, closed before the next hop is made. */
internal class HopReply(
    private val of: Exchange,
) : RedirectReplyBase() {
    override val head: ResponseHead = of.hopHead()

    // A redirect's content was read when it arrived, as far as the call holds content.
    override suspend fun discardContent(bound: ByteCount) = Unit

    override fun releaseResponse() = of.releaseHop()
}
