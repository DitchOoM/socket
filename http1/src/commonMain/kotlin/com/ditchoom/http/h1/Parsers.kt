package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.AuthorityRules
import com.ditchoom.http.ContentLength
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scan
import com.ditchoom.http.Status
import com.ditchoom.http.Syntax
import com.ditchoom.http.TargetForm
import com.ditchoom.http.forEachListElement
import com.ditchoom.http.latin1Of
import com.ditchoom.http.viewOf
import com.ditchoom.outcome.End

/**
 * Reads request heads, one after another, for the server role (RFC 9112 §2–§3, §5, §6). Feed it the bytes as they
 * arrive, the unread ones first again each time; nothing is copied and a split anywhere reads the same. A failure is
 * sticky: the connection must close after answering [answerFor] it. Confined: one caller at a time.
 */
@ExperimentalHttpApi
public class RequestParser(
    limits: HeadLimits,
) {
    @PublishedApi internal val scanner: HeadScanner = HeadScanner(limits, HeadScanner.REQUEST)

    @PublishedApi internal val view: ReceivedRequest = ReceivedRequest(scanner)

    /**
     * Reads a head from [input] at its position. [head] gets the head, valid until the next call, with [input] advanced
     * past it (the body follows); [more] runs when the head is not complete yet and nothing was consumed; [failed] gets
     * why the bytes cannot be a request.
     */
    public inline fun <R> parse(
        input: ReadBuffer,
        more: () -> R,
        head: (ReceivedRequest) -> R,
        failed: (End.Broke) -> R,
    ): R =
        when (view.read(input)) {
            HeadScanner.MORE -> more()
            HeadScanner.DONE -> head(view)
            else -> failed(scanner.failure())
        }
}

/**
 * Reads response heads for the client role (RFC 9112 §4–§6), interim (1xx) ones included: each is a head of its own.
 * As [RequestParser]: bytes offered again, no copy, sticky failure, confined.
 */
@ExperimentalHttpApi
public class ResponseParser(
    limits: HeadLimits,
) {
    @PublishedApi internal val scanner: HeadScanner = HeadScanner(limits, HeadScanner.RESPONSE)

    @PublishedApi internal val view: ReceivedResponse = ReceivedResponse(scanner)

    /**
     * Reads the head of the response to a [request] with that method (its framing depends on it: HEAD, CONNECT) from
     * [input]. As [RequestParser.parse].
     */
    public inline fun <R> parse(
        input: ReadBuffer,
        request: Method,
        more: () -> R,
        head: (ReceivedResponse) -> R,
        failed: (End.Broke) -> R,
    ): R =
        when (view.read(input, request)) {
            HeadScanner.MORE -> more()
            HeadScanner.DONE -> head(view)
            else -> failed(scanner.failure())
        }
}

/** A request head as read, over the bytes it was read from. Valid only inside the parser's `head` call. */
@ExperimentalHttpApi
public class ReceivedRequest internal constructor(
    private val scanner: HeadScanner,
) {
    private var framingRaw: Framing = Framing.None
    private var persistenceValue: Persistence = Persistence.KeepAlive

    // Where the authority stands, counted from the head's first octet; both the same when the request names none.
    private var authorityStart = 0
    private var authorityEnd = 0

    /** The method; a registered one is its constant, any other is built on each call. */
    public val method: Method
        get() =
            if (scanner.methodId >= 0) {
                Method.Registered[scanner.methodId]
            } else {
                Method(latin1Of(scanner.buffer, scanner.base + scanner.methodStart, scanner.base + scanner.methodEnd))
            }

    /** The request target as sent; built on each call. */
    public val target: RequestTarget get() = RequestTarget(targetText())

    /** The request target's octets, a view of the bytes read. */
    public fun targetBytes(): ReadBuffer = viewOf(scanner.buffer, scanner.base + scanner.targetStart, scanner.base + scanner.targetEnd)

    /** The form of the target, as its method requires it. */
    public val targetForm: TargetForm
        get() = TargetForm.entries[scanner.targetForm]

    /**
     * The authority this request is for (RFC 9112 section 3.2.2): that of an absolute-form target, or of a CONNECT's, whatever Host says;
     * else Host. Read once, with the head; the value is built on each call.
     */
    public val authority: RequestAuthority
        get() = RequestAuthority.of(scanner.buffer, scanner.base + authorityStart, scanner.base + authorityEnd)

    public val version: HttpVersion get() = HttpVersion.of(scanner.major, scanner.minor)

    /** The field lines, in order; values are views of the bytes read. */
    public val fields: NamedFields get() = scanner.fields

    /** How the body that follows is delimited. */
    public val framing: Framing get() = framingRaw

    /** Whether another request may follow on this connection. */
    public val persistence: Persistence get() = persistenceValue

    /** The bytes the head took on the wire, empty line included. */
    public val headBytes: Int get() = scanner.headLength

    /** A copy that outlives the call: values copied into one arena from [factory]. */
    public fun toHead(factory: BufferFactory): RequestHead = RequestHead(method, target, version, copyFields(scanner.fields, factory))

    override fun toString(): String =
        "ReceivedRequest($method ${targetText()} $version, fields=${scanner.fields.count}, $framing, $persistence)"

    private fun targetText(): String = latin1Of(scanner.buffer, scanner.base + scanner.targetStart, scanner.base + scanner.targetEnd)

    @PublishedApi
    internal fun read(input: ReadBuffer): Int {
        val step = scanner.scan(input)
        if (step != HeadScanner.DONE) return step
        val violation = decide()
        if (violation >= 0) return scanner.fail(violation)
        input.position(scanner.base + scanner.headLength)
        return HeadScanner.DONE
    }

    // RFC 9112 §3.2 (Host), §6.1 and §6.3 (framing), §9.3 (persistence).
    private fun decide(): Int {
        val f = scanner.fields
        var hosts = 0
        var host = -1
        var lengths = 0
        var codings = 0
        for (i in 0 until f.count) {
            when (f.id(i)) {
                Ids.HOST -> {
                    hosts++
                    host = i
                }
                Ids.CONTENT_LENGTH -> lengths++
                Ids.TRANSFER_ENCODING -> codings++
            }
        }
        if (hosts > 1) return V.DUPLICATE_HOST
        if (hosts == 0 && scanner.minor >= 1) return V.MISSING_HOST
        // An empty host is refused in every version, `OPTIONS *` too (RFC 9112 section 3.2 would allow an empty Host line there):
        // isAuthority is false for nothing. A target whose own host is empty is no target (Scanner: InvalidTarget).
        if (hosts == 1 && !AuthorityRules.isAuthority(f.buffer, f.valueStart(host), f.valueEnd(host))) return V.INVALID_HOST
        settleAuthority(host)
        val http10 = scanner.minor == 0
        persistenceValue = persistenceOf(f, http10)
        // RFC 9110 §9.3.6: a CONNECT request has no content, so a length or a coding on it is refused outright.
        if ((lengths > 0 || codings > 0) && scanner.methodId >= 0 && Method.Registered[scanner.methodId] == Method.Connect) {
            return V.CONTENT_ON_CONNECT
        }
        if (codings > 0) {
            if (http10) return V.TE_HTTP10
            if (lengths > 0) return V.CL_AND_TE
            val coding = transferCoding(f)
            if (coding == CODING_OTHER_LAST) return V.CHUNKED_NOT_FINAL
            if (coding != CODING_CHUNKED) return coding
            framingRaw = Framing.Chunked
            return -1
        }
        if (lengths > 0) {
            val length = contentLength(f)
            if (length < 0) return V.CONTENT_LENGTH
            framingRaw = Framing.length(length.bytes)
            return -1
        }
        framingRaw = Framing.None
        return -1
    }

    // RFC 9112 section 3.2.2: an absolute-form target's authority is the request's, and so is a CONNECT's; Host counts only without one.
    private fun settleAuthority(host: Int) {
        authorityStart = scanner.authorityStart
        authorityEnd = scanner.authorityEnd
        when (targetForm) {
            TargetForm.Absolute, TargetForm.Authority -> Unit
            TargetForm.Origin, TargetForm.Asterisk ->
                if (host >= 0) {
                    authorityStart = scanner.fields.valueStart(host) - scanner.base
                    authorityEnd = scanner.fields.valueEnd(host) - scanner.base
                }
        }
    }
}

/** A response head as read, over the bytes it was read from. Valid only inside the parser's `head` call. */
@ExperimentalHttpApi
public class ReceivedResponse internal constructor(
    private val scanner: HeadScanner,
) : ReceivedHead {
    private var framingRaw: Framing = Framing.None
    private var persistenceValue: Persistence = Persistence.KeepAlive

    override val status: Status get() = Status(scanner.statusCode)

    override val version: HttpVersion get() = HttpVersion.of(scanner.major, scanner.minor)

    /** The reason phrase, for logs only (RFC 9112 §4: a client ignores it); built on each call. */
    public fun reasonText(): String = latin1Of(scanner.buffer, scanner.base + scanner.reasonStart, scanner.base + scanner.reasonEnd)

    /** The field lines, in order; values are views of the bytes read. */
    override val fields: NamedFields get() = scanner.fields

    /** How the body that follows is delimited, given the request's method. */
    public val framing: Framing get() = framingRaw

    /** Whether another response may follow on this connection. */
    public val persistence: Persistence get() = persistenceValue

    /** The bytes the head took on the wire, empty line included. */
    public val headBytes: Int get() = scanner.headLength

    /** A copy that outlives the call: values copied into one arena from [factory]. */
    override fun toHead(factory: BufferFactory): ResponseHead = ResponseHead(status, version, copyFields(scanner.fields, factory))

    override fun toString(): String = "ReceivedResponse($version $status, fields=${scanner.fields.count}, $framing, $persistence)"

    @PublishedApi
    internal fun read(
        input: ReadBuffer,
        request: Method,
    ): Int {
        val step = scanner.scan(input)
        if (step != HeadScanner.DONE) return step
        val violation = decide(request)
        if (violation >= 0) return scanner.fail(violation)
        input.position(scanner.base + scanner.headLength)
        return HeadScanner.DONE
    }

    // RFC 9112 §6.3 in its order of precedence, then §9.3.
    private fun decide(request: Method): Int {
        val f = scanner.fields
        val code = scanner.statusCode
        val http10 = scanner.minor == 0
        persistenceValue = persistenceOf(f, http10)
        framingRaw =
            when {
                code == 101 -> Framing.Switched
                request == Method.Head || code < 200 || code == 204 || code == 304 -> Framing.None
                request == Method.Connect && code < 300 -> Framing.Switched
                else -> return decideBody(f, http10)
            }
        return -1
    }

    private fun decideBody(
        f: FieldTable,
        http10: Boolean,
    ): Int {
        var lengths = 0
        var codings = 0
        for (i in 0 until f.count) {
            when (f.id(i)) {
                Ids.CONTENT_LENGTH -> lengths++
                Ids.TRANSFER_ENCODING -> codings++
            }
        }
        if (codings > 0) {
            if (http10) return V.TE_HTTP10
            if (lengths > 0) return V.CL_AND_TE
            val coding = transferCoding(f)
            // Not chunked last means "read until close" for a response; any coding but chunked is one this library
            // cannot undo, so both are refused rather than handing up transfer-coded bytes as content.
            if (coding == CODING_OTHER_LAST) return V.TE_UNSUPPORTED
            if (coding != CODING_CHUNKED) return coding
            framingRaw = Framing.Chunked
            return -1
        }
        if (lengths > 0) {
            val length = contentLength(f)
            if (length < 0) return V.CONTENT_LENGTH
            framingRaw = Framing.length(length.bytes)
            return -1
        }
        framingRaw = Framing.UntilClose
        persistenceValue = Persistence.Close
        return -1
    }
}

/** Well-known ids the framing rules look for. */
internal object Ids {
    val HOST = FieldNames.idOf(FieldNames.Host)
    val CONTENT_LENGTH = FieldNames.idOf(FieldNames.ContentLength)
    val TRANSFER_ENCODING = FieldNames.idOf(FieldNames.TransferEncoding)
    val CONNECTION = FieldNames.idOf(FieldNames.Connection)
    val EXPECT = FieldNames.idOf(FieldNames.Expect)
    val UPGRADE = FieldNames.idOf(FieldNames.Upgrade)
}

// What transferCoding answers besides a violation code: chunked alone, or a list whose last coding is not chunked.
private const val CODING_CHUNKED = -1
private const val CODING_OTHER_LAST = -2

/**
 * Reads every Transfer-Encoding line in order as one list (RFC 9110 §5.3): [CODING_CHUNKED] for chunked alone,
 * [CODING_OTHER_LAST] when the last coding is not chunked, else a violation code.
 */
private fun transferCoding(f: FieldTable): Int {
    var elements = 0
    var chunked = 0
    var lastChunked = false
    var other = false
    var invalid = false
    for (i in 0 until f.count) {
        if (f.id(i) != Ids.TRANSFER_ENCODING) continue
        val scan =
            forEachListElement(f.buffer, f.valueStart(i), f.valueEnd(i)) { start, end ->
                elements++
                var tokenEnd = start
                while (tokenEnd < end && Syntax.isTchar(f.buffer[tokenEnd].toInt() and 0xFF)) tokenEnd++
                val isChunked = isChunkedToken(f.buffer, start, tokenEnd)
                when {
                    tokenEnd == start -> invalid = true
                    // chunked takes no parameters (RFC 9112 §7.1); another coding's parameters are its own.
                    isChunked && tokenEnd != end -> invalid = true
                    isChunked -> chunked++
                    else -> other = true
                }
                lastChunked = isChunked
            }
        if (scan == Scan.Malformed) return V.TE_INVALID
    }
    return when {
        invalid || elements == 0 -> V.TE_INVALID
        chunked > 1 -> V.CHUNKED_TWICE
        !lastChunked -> CODING_OTHER_LAST
        other -> V.TE_UNSUPPORTED
        else -> CODING_CHUNKED
    }
}

private fun isChunkedToken(
    b: ReadBuffer,
    from: Int,
    to: Int,
): Boolean {
    if (to - from != 7) return false
    for (i in 0 until 7) if (Syntax.lower(b[from + i].toInt() and 0xFF) != "chunked"[i].code) return false
    return true
}

/** Every Content-Length line read as one count (RFC 9112 §6.3 rule 5), or -1 when one is invalid or they differ. */
private fun contentLength(f: FieldTable): Long {
    var length = -1L
    for (i in 0 until f.count) {
        if (f.id(i) != Ids.CONTENT_LENGTH) continue
        val one = ContentLength.read(f.buffer, f.valueStart(i), f.valueEnd(i)).fold({ it }, { -1L })
        if (one < 0 || (length >= 0 && one != length)) return -1
        length = one
    }
    return length
}

/** RFC 9112 §9.3: `close` ends it; HTTP/1.0 keeps it only with `keep-alive`. */
private fun persistenceOf(
    f: FieldTable,
    http10: Boolean,
): Persistence {
    var asks = ConnectionAsk.Nothing
    for (i in 0 until f.count) {
        if (f.id(i) == Ids.CONNECTION) asks = asks and connectionAsk(f.buffer, f.valueStart(i), f.valueEnd(i))
    }
    return when (asks) {
        ConnectionAsk.Close -> Persistence.Close
        ConnectionAsk.KeepAlive -> Persistence.KeepAlive
        ConnectionAsk.Nothing -> if (http10) Persistence.Close else Persistence.KeepAlive
    }
}

private fun copyFields(
    from: NamedFields,
    factory: BufferFactory,
): FieldList {
    val copy = FieldList(factory)
    for (i in 0 until from.size) copy.addBinary(from.name(i), from.value(i))
    return copy
}
