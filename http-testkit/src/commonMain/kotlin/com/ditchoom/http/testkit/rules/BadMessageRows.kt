package com.ditchoom.http.testkit.rules

import com.ditchoom.http.BadMessage
import com.ditchoom.outcome.End

/** The shared kinds of a broken HTTP message, as the table names them. */
public enum class BadKind { Host, Header, Length, Status }

/**
 * Every shared kind [why] is: one for a rule of ours (a rule is exactly one kind, which [BadMessageRows.failures] holds each to), none for a
 * rule that is no shared kind. All of them are asked, not the first match, so a rule that is two kinds shows as two.
 */
public fun kindsOf(why: End.Violated): List<BadKind> =
    buildList {
        if (why is BadMessage.Host) add(BadKind.Host)
        if (why is BadMessage.Header) add(BadKind.Header)
        if (why is BadMessage.Length) add(BadKind.Length)
        if (why is BadMessage.Status) add(BadKind.Status)
    }

/**
 * One mistake a message can hold, and the [kind] every version that notices it must give it. A version that cannot meet the mistake is in
 * [cannotHappen] with the reason: HTTP/1.1 has no pseudo-fields and no `:authority`, HTTP/2 and HTTP/3 have no transfer codings and no
 * folded lines. Every version is either in [cannotHappen] or runs the row, so a version that lets a row go is seen.
 */
public class BadMessageRow(
    public val id: String,
    public val kind: BadKind,
    public val about: String,
    public val cannotHappen: Map<Wire, String> = emptyMap(),
) {
    /** The versions that have a rule for the mistake. */
    public val wires: Set<Wire> = Wire.entries.toSet() - cannotHappen.keys
}

/**
 * The same mistake sent to HTTP/1.1, HTTP/2 and HTTP/3: whichever rule of its own each version breaks, the shared [BadMessage] kind
 * it carries is the row's. Each version's test supplies how the mistake is sent (its bytes, its fields) through a driver and [failures]
 * holds what comes back to the table.
 */
public object BadMessageRows {
    private const val NO_PSEUDO =
        "HTTP/1.1 has no pseudo-fields: its request line has " +
            "the method, the target and the version (RFC 9112 section 3)"
    private const val NO_AUTHORITY =
        "HTTP/1.1 has no `:authority`: the Host field is the " +
            "only place that names the host (RFC 9112 section 3.2)"
    private const val NO_BLANK =
        "HTTP/2 and HTTP/3 refuse a field value that starts or ends with whitespace as a field mistake of its own, " +
            "so a blank Host is never read as a host (RFC 9113 section 8.2.1, RFC 9114 section 4.2)"
    private const val NO_ASTERISK_RULE =
        "HTTP/2 and HTTP/3 have no exception for `*`: an empty :authority or Host is " +
            "the hostEmpty and authorityEmpty rows whatever :path says (RFC 9113 section 8.3.1)"
    private const val NO_CODINGS =
        "HTTP/2 and HTTP/3 have no transfer codings: transfer-encoding is " +
            "a field they refuse (RFC 9113 section 8.2.2, RFC 9114 section 4.2)"
    private const val NO_FOLD = "HTTP/2 and HTTP/3 carry every field as one name and one value, so there is no line to fold"
    private const val H1_FRAMED =
        "HTTP/1.1 frames by the length it read: content that is short " +
            "ends the connection and content that is long is the next message"

    private val h1NoPseudo = mapOf(Wire.Http1 to NO_PSEUDO)

    /** Every row. */
    public val rows: List<BadMessageRow> =
        listOf(
            // Length
            BadMessageRow("contentLengthNotANumber", BadKind.Length, "content-length: abc"),
            BadMessageRow("contentLengthNegative", BadKind.Length, "content-length: -1"),
            BadMessageRow("contentLengthTwiceDiffering", BadKind.Length, "content-length: 5 and a second content-length: 6"),
            BadMessageRow(
                "contentLengthDisagrees",
                BadKind.Length,
                "content-length 5, and 4 bytes of content",
                mapOf(Wire.Http1 to H1_FRAMED),
            ),
            BadMessageRow(
                "contentLengthWithTransferEncoding",
                BadKind.Length,
                "content-length and transfer-encoding: chunked",
                mapOf(Wire.Http2 to NO_CODINGS, Wire.Http3 to NO_CODINGS),
            ),
            BadMessageRow(
                "chunkedTwice",
                BadKind.Length,
                "transfer-encoding: chunked, chunked",
                mapOf(Wire.Http2 to NO_CODINGS, Wire.Http3 to NO_CODINGS),
            ),
            BadMessageRow(
                "chunkedNotFinal",
                BadKind.Length,
                "transfer-encoding: chunked, gzip",
                mapOf(Wire.Http2 to NO_CODINGS, Wire.Http3 to NO_CODINGS),
            ),
            BadMessageRow(
                "transferEncodingNotAList",
                BadKind.Length,
                "transfer-encoding: (",
                mapOf(Wire.Http2 to NO_CODINGS, Wire.Http3 to NO_CODINGS),
            ),
            // Status
            BadMessageRow("statusMissing", BadKind.Status, "a response with no status"),
            BadMessageRow("statusNotANumber", BadKind.Status, "a response whose status is 2OO"),
            BadMessageRow("statusOutOfRange", BadKind.Status, "a response whose status is 600"),
            // Host
            BadMessageRow(
                "hostMissing",
                BadKind.Host,
                "an https request with neither Host nor :authority",
                mapOf(
                    Wire.Http2 to
                        "HTTP/2 asks a request for :method, :scheme and :path only; it may name no host at all (RFC 9113 section 8.3.1)",
                ),
            ),
            BadMessageRow("hostInvalid", BadKind.Host, "host: user@h"),
            BadMessageRow("hostTwice", BadKind.Host, "two Host fields"),
            BadMessageRow("authorityInvalid", BadKind.Host, ":authority: user@h", mapOf(Wire.Http1 to NO_AUTHORITY)),
            BadMessageRow("hostDiffersFromAuthority", BadKind.Host, "host: g next to :authority: h", mapOf(Wire.Http1 to NO_AUTHORITY)),
            // An empty host, in every place a request names one: no version of our server passes it on to the app.
            BadMessageRow("hostEmpty", BadKind.Host, "a Host field with nothing after it, and no :authority"),
            BadMessageRow(
                "hostBlank",
                BadKind.Host,
                "a Host field of only whitespace, and no :authority",
                mapOf(Wire.Http2 to NO_BLANK, Wire.Http3 to NO_BLANK),
            ),
            BadMessageRow("hostPortOnly", BadKind.Host, "host: :8080, a port with an empty name"),
            BadMessageRow("authorityEmpty", BadKind.Host, "an empty :authority", mapOf(Wire.Http1 to NO_AUTHORITY)),
            BadMessageRow("authorityPortOnly", BadKind.Host, ":authority: :8080", mapOf(Wire.Http1 to NO_AUTHORITY)),
            BadMessageRow(
                "optionsStarEmptyHost",
                BadKind.Host,
                "OPTIONS * with an empty Host (RFC 9112 section 3.2 allows it, this library does not)",
                mapOf(Wire.Http2 to NO_ASTERISK_RULE, Wire.Http3 to NO_ASTERISK_RULE),
            ),
            // Header
            BadMessageRow("fieldNameWithASpace", BadKind.Header, "a field named `x y`"),
            BadMessageRow("fieldValueWithNul", BadKind.Header, "a field whose value holds a NUL"),
            BadMessageRow(
                "upperCaseFieldName",
                BadKind.Header,
                "a field named X-Up",
                mapOf(Wire.Http1 to "HTTP/1.1 field names are case-insensitive: X-Up and x-up are one field (RFC 9110 section 5.1)"),
            ),
            BadMessageRow(
                "connectionSpecificField",
                BadKind.Header,
                "a request with `keep-alive: 1`",
                mapOf(Wire.Http1 to "keep-alive, connection and upgrade are HTTP/1.1's own fields (RFC 9112 section 9.6)"),
            ),
            BadMessageRow("pseudoFieldMissing", BadKind.Header, "a request with no :method", h1NoPseudo),
            BadMessageRow("pseudoFieldTwice", BadKind.Header, "a request with two :path", h1NoPseudo),
            BadMessageRow("pseudoFieldAfterRegularField", BadKind.Header, "a request with :path after a regular field", h1NoPseudo),
            BadMessageRow("pseudoFieldUnknown", BadKind.Header, "a request with a :nope field", h1NoPseudo),
            BadMessageRow(
                "foldedLine",
                BadKind.Header,
                "a field value continued on a line that starts with a space",
                mapOf(Wire.Http2 to NO_FOLD, Wire.Http3 to NO_FOLD),
            ),
        )

    /**
     * The rows [drive] disagrees with for [wire], each as one line; empty when it agrees with all. [drive] answers what the version broke
     * for the row, or null where the version let the mistake through.
     */
    public fun failures(
        wire: Wire,
        drive: (BadMessageRow) -> End.Violated?,
    ): List<String> {
        val out = ArrayList<String>()
        for (row in rows) {
            if (wire !in row.wires) continue
            val why = drive(row)
            if (why == null) {
                out += "${row.id} ($wire): no rule was broken, the message went through"
            } else if (kindsOf(why) != listOf(row.kind)) {
                out += "${row.id} ($wire): ${why.path} is ${kindsOf(why)}, the row says exactly ${row.kind}"
            }
        }
        return out
    }
}
