// Third-party notice: THIRD_PARTY_NOTICES/llhttp.md
package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.script

private const val FS = '\u001f'
private const val RS = '\u001e'

private fun unhex(hex: String): String =
    buildString {
        for (i in 0 until hex.length step 2) append(hex.substring(i, i + 2).toInt(16).toChar())
    }

/** What llhttp's own log says it did, as the trace a machine of ours would give for the same bytes. */
internal fun LlhttpVector.llhttpTrace(): WireTrace {
    val messages = ArrayList<WireMessage>()
    var start = ""
    var fields = ArrayList<String>()
    var body = ""
    var open = false
    var failed = false

    fun close() {
        if (open) messages += WireMessage(start, fields, body)
        open = false
    }
    if (expected.isNotEmpty()) {
        for (record in expected.split(RS)) {
            val f = record.split(FS)
            when (f[0]) {
                "M" -> {
                    close()
                    start = "${f[1]} ${f[2]} ${f[3].substringAfter('.')}"
                    fields = ArrayList()
                    body = ""
                    open = true
                }
                "R" -> {
                    close()
                    start = "${f[1].substringAfter('.')} ${f[2]}"
                    fields = ArrayList()
                    body = ""
                    open = true
                }
                "H" -> fields += "${unhex(f[1]).lowercase()}: ${unhex(f[2]).trim(' ', '\t')}"
                "B" -> body = unhex(f[1])
                "C" -> close()
                "I" -> close()
                "E" -> failed = true
            }
        }
    }
    close()
    val end =
        when {
            failed -> WireEnd.Refused
            else -> WireEnd.Accepted
        }
    return WireTrace(messages, end)
}

/**
 * llhttp's request cases against our server, and its response cases against our client: the cases of its `test/request` and
 * `test/response` that run llhttp's strict parser (the lenient, pause and finish variants test API switches we do not offer;
 * the ledger says so). A row's verdict is what llhttp does, unless [ours] names why we do something else.
 */
internal abstract class LlhttpTable(
    name: String,
    private val kind: String,
) : ConformanceTable<WireTrace>(name) {
    private val vectors = llhttpVectors.filter { it.kind == kind }

    override val cases: List<Case<WireTrace>> =
        vectors.map { v -> Case(v.id, script { peer(wire(v.input)) }, v.ours()) }

    abstract fun run(steps: List<Step>): WireTrace

    override fun observe(
        case: Case<WireTrace>,
        steps: List<Step>,
    ): WireTrace = run(steps)

    /**
     * What our stack does with this case: llhttp's trace, unless [differences] says we differ, or the request is HTTP/1.1
     * without a Host field (RFC 9112 section 3.2: a server MUST answer 400; the messages before it are handed up, it and
     * everything after are not).
     */
    private fun LlhttpVector.ours(): WireTrace {
        val theirs = llhttpTrace()
        val d = differs() ?: return theirs
        return d.ours(theirs)
    }
}

/** The difference between our stack and llhttp on this case, or null where we do what llhttp does. */
internal fun LlhttpVector.why(): Why? = differs()?.why

private fun LlhttpVector.differs(): Differs? {
    differences[id]?.let { return it }
    if (kind == "request") {
        val at = llhttpTrace().messages.indexOfFirst { it.start.endsWith(" 1") && it.fields.none { f -> f.startsWith("host:") } }
        if (at >= 0) return refusedAfter(at, Why.MissingHost)
    }
    return null
}

/** Why our stack does something else than llhttp on a case; each is a rule of an RFC or a design bound of ours, never a bug. */
internal enum class Why(
    val rule: String,
) {
    MissingHost(
        "RFC 9112 section 3.2: a server MUST answer an HTTP/1.1 request without a Host field with 400; llhttp does not require one",
    ),
    NotHttp("RFC 9112 section 2.3: the version is HTTP/1.x; RTSP/1.x and ICE/1.x start lines are refused"),
    VersionNotSpoken("RFC 9112 section 2.3: this stack speaks HTTP/1.0 and HTTP/1.1, so HTTP/0.9 is refused"),
    EmptyLineBeforeStatusLine(
        "RFC 9112 section 2.2 lets a server skip empty lines before a request-line; a status-line has no such allowance",
    ),
    ResponseCodingNotChunkedLast("RFC 9112 section 6.3 reads such a response until close; we refuse it as a framing a smuggler could use"),
    UnrequestedSwitch("RFC 9110 section 7.8: a 101 answers an Upgrade request; we sent none, so the switch is refused"),
    UnsolicitedResponse(
        "RFC 9112 section 9.3 and 6.3: one exchange at a time; bytes after the answer are a refusal (response queue poisoning)",
    ),
    NothingAfterClose("RFC 9112 section 9.6: after the close signal the stream is not read again; llhttp errors, we ignore what follows"),
    HeadNeverCompleted(
        "a head is judged when it ends; the peer finishing first ends the connection with nothing handed up, llhttp errors at the first bad byte",
    ),
    AnyTokenIsAMethod("RFC 9110 section 9.1: a method is any token, so ANNOUNCE with HTTP/1.0 is a request; llhttp reserves it for RTSP"),
    ConnectCarriesNoContent(
        "RFC 9110 section 9.3.6: a CONNECT request has no content, so one with Content-Length or Transfer-Encoding is refused with 400; llhttp stops at the head",
    ),
    AsteriskIsForOptions("RFC 9112 section 3.2.4: the asterisk-form target is for OPTIONS only"),
    HostIsAHostAndAPort(
        "RFC 9110 section 7.2 with the DNS name syntax: `0.0.0.0=5000` is RFC 3986 reg-name and no name a resolver or a certificate " +
            "knows, so the request is refused with 400 as every host that Host.parse refuses; llhttp does not read the value",
    ),
    UpgradeToH2ByPriIsNotOffered(
        "llhttp pauses on PRI * (RFC 9113 section 3.4); an HTTP/1.1 request that is not OPTIONS has no asterisk-form",
    ),
}

private class Differs(
    val why: Why,
    val ours: (WireTrace) -> WireTrace,
)

private fun refusedAfter(
    kept: Int,
    why: Why,
) = Differs(why) { WireTrace(it.messages.take(kept), WireEnd.Refused) }

private fun acceptedAfter(
    kept: Int,
    why: Why,
) = Differs(why) { WireTrace(it.messages.take(kept), WireEnd.Accepted) }

private fun at(
    file: String,
    vararg numbers: Int,
) = numbers.map { CaseId.Llhttp(file, it) }

private val differences: Map<CaseId, Differs> =
    buildMap {
        fun put(
            ids: List<CaseId>,
            d: Differs,
        ) {
            for (id in ids) put(id, d)
        }
        put(at("response/sample", 2, 3), refusedAfter(0, Why.NotHttp))
        put(at("request/method", 12, 13, 14), refusedAfter(0, Why.NotHttp))
        put(at("response/sample", 18) + at("request/sample", 10), refusedAfter(0, Why.VersionNotSpoken))
        put(at("response/sample", 20), refusedAfter(0, Why.EmptyLineBeforeStatusLine))
        put(at("response/connection", 18), refusedAfter(1, Why.EmptyLineBeforeStatusLine))
        put(at("response/transfer-encoding", 4, 5, 6), refusedAfter(0, Why.ResponseCodingNotChunkedLast))
        put(at("response/connection", 11, 12), refusedAfter(0, Why.UnrequestedSwitch))
        put(at("response/connection", 3, 5, 16, 17) + at("response/pipelining", 1), refusedAfter(1, Why.UnsolicitedResponse))
        put(at("request/connection", 3, 13, 14, 15), acceptedAfter(1, Why.NothingAfterClose))
        put(
            at("request/content-length", 3, 4, 17) + at("request/invalid", 19, 20) + at("response/invalid", 12),
            acceptedAfter(0, Why.HeadNeverCompleted),
        )
        put(
            at("request/invalid", 4),
            Differs(Why.AnyTokenIsAMethod) {
                WireTrace(listOf(WireMessage("ANNOUNCE /music/sweet/music 0", listOf("host: example.com"), "")), WireEnd.Accepted)
            },
        )
        put(
            at("request/method", 4),
            refusedAfter(0, Why.ConnectCarriesNoContent),
        )
        put(at("request/method", 5), refusedAfter(0, Why.AsteriskIsForOptions))
        put(at("request/sample", 3, 4), refusedAfter(0, Why.HostIsAHostAndAPort))
        put(at("request/method", 15), refusedAfter(0, Why.UpgradeToH2ByPriIsNotOffered))
    }
