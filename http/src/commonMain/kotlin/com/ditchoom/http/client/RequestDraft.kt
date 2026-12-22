package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FieldsWriter
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Step

/** What a request sends after its head. */
internal sealed interface RequestContent {
    object None : RequestContent

    /** Bytes that are there: they are said again when the request is sent again. One per exchange, used again. */
    class Whole : RequestContent {
        var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
            private set
        private var from = 0
        private var to = 0

        fun of(bytes: ReadBuffer) {
            this.bytes = bytes
            from = bytes.position()
            to = bytes.limit()
        }

        /** From its first byte again. */
        fun rewind() = bytes.position(from)

        /** The same bytes in memory of [buffers]: for an attempt after one whose lane may still read these. */
        fun copy(buffers: BufferFactory): Whole {
            val copy = buffers.allocate((to - from).bytes)
            copy.write(bytes, from, to - from)
            copy.resetForRead()
            return Whole().also { it.of(copy) }
        }

        fun forget() {
            bytes = ReadBuffer.EMPTY_BUFFER
        }
    }

    /** Written while the call runs, once: what [outflow] let go cannot be said again. */
    class Written(
        val outflow: Outflow,
    ) : RequestContent
}

/** The request of a call as its caller fills it, then the head and content of the hop under way. Its memory is used again by the next call. */
internal class RequestDraft(
    private val buffers: BufferFactory,
) {
    var route: Route = Route(com.ditchoom.http.Method.Get, ReplaySafety.Safe)
        private set
    var replay: ReplaySafety = ReplaySafety.Unsafe
    private val target = StringBuilder(64)
    private var queries = 0
    private val digits = StringBuilder(20)
    private val whole = RequestContent.Whole()

    /** The fields the caller gave, and the client's steps. */
    val fields = FieldList(buffers)

    /** What the hop under way sends: the call's own request, or what a redirect made of it. */
    var head: RequestHead = NoHead
        private set
    var content: RequestContent = RequestContent.None
        private set

    /** The call's own request, whatever redirects made of it since. */
    private var ownHead: RequestHead = NoHead
    private var ownContent: RequestContent = RequestContent.None

    fun begin(
        route: Route,
        authority: String,
    ) {
        this.route = route
        replay = route.replay
        target.setLength(0)
        queries = 0
        fields.clear()
        fields.add(FieldNames.Host, authority)
        for (i in route.names.indices) fields.add(route.names[i], route.values[i])
        content = RequestContent.None
    }

    fun path(literal: String) {
        target.append(literal)
        if (queries == 0 && literal.indexOf('?') >= 0) queries = 1
    }

    fun segment(value: CharSequence) = percentEncode(value, target, ::keptInSegment)

    fun segment(value: Long) {
        target.append(value)
    }

    fun rawPath(value: CharSequence) = percentEncode(value, target, ::keptInRawPath)

    fun query(
        name: String,
        value: CharSequence,
    ) {
        queryName(name)
        percentEncode(value, target, ::keptInQuery)
    }

    fun query(
        name: String,
        value: Long,
    ) {
        queryName(name)
        target.append(value)
    }

    private fun queryName(name: String) {
        target.append(if (queries == 0) '?' else '&')
        queries++
        percentEncode(name, target, ::keptInQuery)
        target.append('=')
    }

    fun header(
        name: FieldName,
        value: CharSequence,
    ) {
        checkNotReserved(name)
        fields.add(name, value)
        if (isIdempotencyKey(name)) replay = ReplaySafety.Safe
    }

    fun header(
        name: FieldName,
        value: Long,
    ) {
        digits.setLength(0)
        digits.append(value)
        header(name, digits)
    }

    fun sends(
        bytes: ReadBuffer,
        contentType: String,
    ) {
        whole.of(bytes)
        content = whole
        describe(contentType, TransferTotal.Known(bytes.remaining().bytes))
    }

    fun writes(
        flow: Outflow,
        contentType: String,
    ) {
        content = RequestContent.Written(flow)
        describe(contentType, flow.total)
    }

    private fun describe(
        contentType: String,
        total: TransferTotal,
    ) {
        fields.add(FieldNames.ContentType, contentType)
        if (total !is TransferTotal.Known) return
        digits.setLength(0)
        digits.append(total.bytes.inWholeBytes)
        fields.add(FieldNames.ContentLength, digits)
    }

    /** The request is filled: its head. The previous call's again when it asked for the same: a client polling one resource builds no head. */
    fun finish(
        steps: Array<Step<FieldsWriter>>,
        info: CallInfo,
    ) {
        for (step in steps) step.apply(fields, info)
        val last = head
        val text: CharSequence = if (target.isEmpty()) "/" else target
        if (last.fields !== fields || last.method != route.method || !last.target.text.contentEquals(text)) {
            head = RequestHead(route.method, RequestTarget(text.toString()), HttpVersion.Http11, fields)
        }
        ownHead = head
        ownContent = content
    }

    /** The call's own request again. */
    fun restart() {
        head = ownHead
        content = ownContent
    }

    /** The next hop's request: [head], and the content still, or [dropped] by the redirect. */
    fun becomes(
        head: RequestHead,
        dropped: Boolean,
    ) {
        this.head = head
        if (dropped) content = RequestContent.None
        val now = content
        if (now is RequestContent.Whole) now.rewind()
    }

    /** Between calls: nothing of the last one's content is kept alive. */
    fun rest() {
        content = RequestContent.None
        ownContent = RequestContent.None
        whole.forget()
    }

    override fun toString(): String = "${route.method} $target"
}
