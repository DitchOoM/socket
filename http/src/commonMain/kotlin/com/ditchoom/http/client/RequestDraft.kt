@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.SyntaxKind
import com.ditchoom.http.count
import com.ditchoom.io.keptMemory
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.FieldsWriter
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Step

/** What a request sends after its head. */
internal sealed interface RequestContent {
    object None : RequestContent

    /** Bytes that are there: they are said again when the request is sent again. */
    class Whole : RequestContent {
        var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
            private set
        private var from = 0
        private var made: Made = Made.Not

        /** [bytes], which are [made] to give back or the application's own. */
        fun of(
            bytes: ReadBuffer,
            made: Made,
        ) {
            this.bytes = bytes
            this.made = made
            from = bytes.position()
        }

        /** From its first byte again. */
        fun rewind() = bytes.position(from)

        /** The same bytes in garbage-collected memory of their own: for a call that goes on after an attempt that has these. */
        fun copy(): Whole {
            val to = bytes.limit()
            val copy = keptMemory().allocate((to - from).bytes)
            copy.write(bytes, from, to - from)
            copy.resetForRead()
            return Whole().also { it.of(copy, Made.Not) }
        }

        /** Nobody reads them any more: they go back when the call made them. */
        fun release() {
            val was = made
            made = Made.Not
            bytes = ReadBuffer.EMPTY_BUFFER
            if (was is Made.Here) was.buffer.freeIfNeeded()
        }
    }

    /** Written while the call runs, once: what [outflow] let go cannot be said again. */
    class Written(
        val outflow: Outflow,
    ) : RequestContent
}

/** Whether a buffer an encoder answered was made in the client's memory for this call, and so is the call's to free. */
internal sealed interface Made {
    /** The application's own. */
    object Not : Made

    class Here(
        val buffer: ReadBuffer,
    ) : Made
}

/** The client's memory as one encoder uses it: what it makes there is noted, so the call can tell its own buffer from the application's. */
internal class EncoderMemory(
    private val client: BufferFactory,
) : BufferFactory by client {
    private val made = ArrayList<ReadBuffer>(1)

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = client.allocate(size, byteOrder).also { made.add(it) }

    /** What [encoder] makes of [value] with this memory. One that throws keeps nothing: what it took here is freed, again when it did so itself (freeing twice does nothing). */
    fun <T> encoded(
        encoder: BodyEncoder<T>,
        value: T,
    ): ReadBuffer =
        try {
            encoder.encode(value, this)
        } catch (e: Throwable) {
            for (buffer in made) buffer.freeIfNeeded()
            throw e
        }

    /** [view] of the application's own buffer is the call's to free, and the buffer is not. */
    fun note(view: ReadBuffer) {
        made.add(view)
    }

    /** Whether [content] was made here. */
    fun origin(content: ReadBuffer): Made {
        for (buffer in made) if (buffer === content) return Made.Here(buffer)
        return Made.Not
    }

    /** [content] is sent by nobody: it is freed when it was made here. */
    fun giveBack(content: ReadBuffer) {
        when (val from = origin(content)) {
            is Made.Here -> {
                made.remove(from.buffer)
                from.buffer.freeIfNeeded()
            }
            Made.Not -> Unit
        }
    }
}

/** What the client's steps made of a request's fields. */
internal sealed interface Stepped {
    object Ready : Stepped

    /** A step added the field [name], which it may not add, or with a value that is no field value: nothing is sent. */
    class Refused(
        val name: FieldName,
    ) : Stepped
}

/** The request of a call as its caller fills it, then the head and content of the hop under way. Its memory is used again by the next call. */
internal class RequestDraft(
    private val buffers: BufferFactory,
    /** What the client says it is; empty for nothing. */
    private val userAgent: String,
) {
    var route: Route = Route(com.ditchoom.http.Method.Get, ReplaySafety.Safe)
        private set
    var replay: ReplaySafety = ReplaySafety.Unsafe
    private val target = StringBuilder(64)
    private var queries = 0

    /** Whether a value given for a segment was nothing but one or two dots. */
    private sealed interface Dots {
        object None : Dots

        object InAValue : Dots
    }

    private var dots: Dots = Dots.None
    private val digits = StringBuilder(20)
    private var whole = RequestContent.Whole()

    /** The fields the caller gave, and the client's steps. */
    var fields = FieldList(buffers)
        private set

    /** How many of [fields] are the caller's: a step's come after them, and each attempt has its own. */
    private var ownFields = 0
    private var stepped: Stepped = Stepped.Ready

    /** What a step writes to: a field that cannot be sent is noted, not thrown out of the call. */
    private val forSteps =
        object : FieldsWriter {
            override fun add(
                name: FieldName,
                value: CharSequence,
            ) = checked(name) { fields.add(name, value) }

            override fun addBinary(
                name: FieldName,
                value: ReadBuffer,
            ) = checked(name) { fields.addBinary(name, value) }
        }

    /** Whose the answer's coding is, as the fields of the hop under way say it. */
    var coding: CodingAsked = CodingAsked.ByApp
        private set

    /** The same of the call's own request, which a hop's is made of. */
    private var ownCoding: CodingAsked = CodingAsked.ByApp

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
        dots = Dots.None
        fields.clear()
        fields.add(FieldNames.Host, authority)
        for (i in route.names.indices) fields.add(route.names[i], route.values[i])
        content = RequestContent.None
    }

    fun path(literal: String) {
        target.append(literal)
        if (queries == 0 && literal.indexOf('?') >= 0) queries = 1
    }

    fun segment(value: CharSequence) {
        percentEncode(value, target, ::keptInSegment)
        if (value.length in 1..2 && value.all { it == '.' }) dots = Dots.InAValue
    }

    /**
     * The target is whole. A value that made a segment `.` or `..` would have the server answer for another path, and an escape does not
     * help: `%2E%2E` is the same segment (RFC 3986 section 6.2.2.2). What stands in a literal or a raw path is the app's own word.
     */
    fun refuseDotSegments() {
        if (dots === Dots.None) return
        var from = 0
        while (true) {
            var to = from
            while (to < target.length && target[to] != '/' && target[to] != '?') to++
            val isDots = to - from in 1..2 && (from until to).all { target[it] == '.' }
            if (isDots) throw InvalidSyntax(SyntaxKind.RequestTarget, from)
            if (to == target.length || target[to] == '?') return
            from = to + 1
        }
    }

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
        made: Made,
        contentType: String,
    ) {
        whole.of(bytes, made)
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
        // An empty type names nothing: RFC 9110 section 8.3 makes the field optional, and `Content-Type:` with no value is not a media type.
        if (contentType.isNotEmpty()) fields.add(FieldNames.ContentType, contentType)
        if (total !is TransferTotal.Known) return
        digits.setLength(0)
        digits.append(total.bytes.inWholeBytes)
        fields.add(FieldNames.ContentLength, digits)
    }

    /** The request is filled: its head. The previous call's again when it asked for the same: a client polling one resource builds no head. */
    fun finish() {
        ownFields = fields.size
        val last = head
        val text: CharSequence = if (target.isEmpty()) "/" else target
        if (last.fields !== fields || last.method != route.method || !last.target.text.contentEquals(text)) {
            head = RequestHead(route.method, RequestTarget(text.toString()), HttpVersion.Http11, fields)
        }
        ownHead = head
        ownContent = content
    }

    /** An attempt begins: [steps] add what they say now, in place of what they said for the one before; then what the client says itself: its name, and that the content may come packed. */
    fun step(
        steps: Array<Step<FieldsWriter>>,
        info: CallInfo,
    ): Stepped {
        stepped = Stepped.Ready
        fields.keepFirst(ownFields)
        for (step in steps) step.apply(forSteps, info)
        if (userAgent.isNotEmpty() && !says(FieldNames.UserAgent)) fields.add(FieldNames.UserAgent, userAgent)
        // A range is of the bytes the application counts, so they come as they are.
        if (says(FieldNames.AcceptEncoding) || says(FieldNames.Range)) {
            ownCoding = CodingAsked.ByApp
        } else {
            ownCoding = CodingAsked.ByClient
            fields.add(FieldNames.AcceptEncoding, GZIP)
        }
        coding = ownCoding
        return stepped
    }

    private fun says(name: FieldName): Boolean = fields.count(name) > 0

    /**
     * Whether field [index] of a hop's [asked] is the client's own wish for gzip, which goes as soon as a stage said anything else of the coding:
     * a range it added (the bytes are as they are), or another `Accept-Encoding` line (the stage has the last word, and a request carries one).
     */
    fun withdraws(
        asked: Fields,
        index: Int,
    ): Boolean =
        ownCoding === CodingAsked.ByClient &&
            asked.asksForGzipAt(index) &&
            (asked.count(FieldNames.Range) > 0 || asked.count(FieldNames.AcceptEncoding) > 1 && (0 until index).none(asked::asksForGzipAt))

    /**
     * The next hop says [next], made of [said], the last word of the client's stages: what a stage said of the coding itself is not the client's.
     * The client's wish is still its own when [said] had it alone.
     */
    fun asksWith(
        next: Fields,
        said: Fields,
    ) {
        val isOwn =
            ownCoding === CodingAsked.ByClient && said.count(FieldNames.AcceptEncoding) == 1 && next.count(FieldNames.AcceptEncoding) == 1
        coding = if (isOwn && (0 until next.size).any(next::asksForGzipAt)) CodingAsked.ByClient else CodingAsked.ByApp
    }

    private inline fun checked(
        name: FieldName,
        add: () -> Unit,
    ) {
        if (isReserved(name)) {
            stepped = Stepped.Refused(name)
            return
        }
        try {
            add()
        } catch (_: InvalidSyntax) {
            stepped = Stepped.Refused(name)
        }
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

    /**
     * The call left an attempt whose lane may still read these fields: they are the attempt's to release. A call that may go on ([goesOn]) has
     * a copy in garbage-collected memory, because nobody tells when it is over.
     */
    fun giveUpFields(goesOn: Boolean): FieldList {
        val given = fields
        if (!goesOn) return given
        val copy = FieldList(keptMemory())
        for (i in 0 until given.size) copy.addBinary(given.name(i), given.value(i))
        fields = copy
        ownHead = RequestHead(ownHead.method, ownHead.target, ownHead.version, copy)
        return given
    }

    /** As [giveUpFields], the content. */
    fun giveUpContent(goesOn: Boolean): RequestContent.Whole {
        val given = whole
        whole = if (goesOn && ownContent === given) given.copy() else RequestContent.Whole()
        if (ownContent === given) ownContent = whole
        if (content === given) content = whole
        return given
    }

    /** The draft is not used again: its memory goes back. */
    fun release() {
        whole.release()
        fields.release()
    }

    /** Between calls: nothing of the last one's content is kept alive. */
    fun rest() {
        content = RequestContent.None
        ownContent = RequestContent.None
        whole.release()
    }

    override fun toString(): String = "${route.method} $target"
}
