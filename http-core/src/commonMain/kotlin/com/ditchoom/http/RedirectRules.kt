package com.ditchoom.http

import com.ditchoom.sansio.FieldName

/** What a `Location` value made, resolved against the URL it answered (RFC 9110 section 10.2.2, RFC 3986 section 5). */
internal sealed interface Resolved {
    class To(
        val url: Url,
        val fragment: Fragment,
    ) : Resolved

    object Refused : Resolved
}

/**
 * [location] resolved against [base] (RFC 3986 section 5.2): the reference's own fragment, or [inherited] when it has none
 * (RFC 9110 section 10.2.2). Refused when the result is no http or https URL (another scheme, user information, a bad host, port or
 * path, an octet outside printable ASCII).
 */
internal fun resolveLocation(
    base: Url,
    inherited: Fragment,
    location: String,
): Resolved {
    for (c in location) if (c.code !in 0x21..0x7e) return Resolved.Refused
    val hash = location.indexOf('#')
    val reference = if (hash < 0) location else location.substring(0, hash)
    val fragment = if (hash < 0) inherited else Fragment.Present(location.substring(hash + 1))
    val text =
        when {
            hasScheme(reference) -> reference
            reference.startsWith("//") -> "${base.origin.scheme.text}:$reference"
            else -> "${base.origin}${resolvePath(base.target.text, reference)}"
        }
    return when (val parsed = Url.parse(text)) {
        is UrlParse.Parsed -> Resolved.To(parsed.url, fragment)
        is UrlParse.Invalid -> Resolved.Refused
    }
}

/** `scheme:` at the start (RFC 3986 section 3.1); `//` after it is checked by the URL parser. */
private fun hasScheme(reference: String): Boolean {
    val colon = reference.indexOf(':')
    if (colon <= 0) return false
    if (!reference[0].isAsciiLetter()) return false
    for (i in 1 until colon) {
        val c = reference[i]
        if (!(c.isAsciiLetter() || c in '0'..'9' || c == '+' || c == '-' || c == '.')) return false
    }
    return true
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

/** RFC 3986 section 5.2.2 for a reference with no scheme or authority: the base's path and query, [reference] merged in. */
private fun resolvePath(
    base: String,
    reference: String,
): String {
    val baseQuery = base.indexOf('?')
    val basePath = if (baseQuery < 0) base else base.substring(0, baseQuery)
    if (reference.isEmpty()) return base
    if (reference.startsWith('?')) return basePath + reference
    val queryAt = reference.indexOf('?')
    val refPath = if (queryAt < 0) reference else reference.substring(0, queryAt)
    val query = if (queryAt < 0) "" else reference.substring(queryAt)
    val merged = if (refPath.startsWith('/')) refPath else basePath.substring(0, basePath.lastIndexOf('/') + 1) + refPath
    return removeDotSegments(merged) + query
}

/** RFC 3986 section 5.2.4. */
private fun removeDotSegments(path: String): String {
    val out = ArrayList<String>()
    val segments = path.split('/')
    for ((i, s) in segments.withIndex()) {
        val last = i == segments.lastIndex
        when (s) {
            "." -> if (last) out.add("")
            ".." -> {
                if (out.size > 1) out.removeAt(out.lastIndex)
                if (last) out.add("")
            }
            else -> out.add(s)
        }
    }
    val joined = out.joinToString("/")
    return if (joined.startsWith('/')) joined else "/$joined"
}

/** What a redirect answer asks of the next request. */
internal sealed interface Next {
    /** Send [method] to [to] with the fields rewritten; [content] says whether the content goes with it. */
    class Follow(
        val method: Method,
        val to: Url,
        val fragment: Fragment,
        val content: ContentAfter,
        val leaves: Leaves,
    ) : Next

    class Stop(
        val why: NotFollowed,
    ) : Next
}

/** Whether the next request goes to another origin (scheme, host or port), which the application did not write its fields for. */
internal enum class Leaves { Stays, ForAnother }

/** What happens to the request's content on a redirect. */
internal enum class ContentAfter { Dropped, SentAgain }

/**
 * What the answer [status] to [method] at [from] asks for, with [location] its `Location` (an absent one is [Location.Absent]); [content] says
 * whether the request's content can be sent again.
 *
 * 301 and 302 change POST to GET (RFC 9110 sections 15.4.2 and 15.4.3 allow it; every client does) and keep any other method; 303 changes
 * everything but GET and HEAD to GET (section 15.4.4); 307 and 308 keep the method and the content (sections 15.4.8 and 15.4.9: a user agent
 * MUST NOT change the method). 300, 304 and the other 3xx are not automatic.
 */
internal fun decide(
    status: Status,
    method: Method,
    from: Url,
    inherited: Fragment,
    location: Location,
    content: Repeatable,
): Next {
    val code = status.code
    if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return Next.Stop(NotFollowed.NotAutomatic)
    val reference =
        when (location) {
            Location.Absent -> return Next.Stop(NotFollowed.NoUsableLocation)
            is Location.Value -> location.text
        }
    val resolved =
        when (val r = resolveLocation(from, inherited, reference)) {
            Resolved.Refused -> return Next.Stop(NotFollowed.LocationRefused)
            is Resolved.To -> r
        }
    if (from is Url.Https && resolved.url is Url.Http) return Next.Stop(NotFollowed.ToCleartext)
    val toGet =
        when (code) {
            301, 302 -> method == Method.Post
            303 -> method != Method.Get && method != Method.Head
            else -> false
        }
    val next = if (toGet) Method.Get else method
    val after =
        when {
            toGet -> ContentAfter.Dropped
            content == Repeatable.NoContent -> ContentAfter.Dropped
            content == Repeatable.Again -> ContentAfter.SentAgain
            else -> return Next.Stop(NotFollowed.ContentNotRepeatable)
        }
    val leaves = if (from.origin == resolved.url.origin) Leaves.Stays else Leaves.ForAnother
    return Next.Follow(next, resolved.url, resolved.fragment, after, leaves)
}

/** The request's content as the redirect rules need it. */
internal enum class Repeatable { NoContent, Again, Once }

/** A response's `Location` fields: exactly one value is usable. */
internal sealed interface Location {
    object Absent : Location

    class Value(
        val text: String,
    ) : Location
}

/**
 * What goes along to another origin without being named: what says how to answer, and what the content sent again is. Everything else may be
 * a secret of the first origin, whatever its name (`X-Api-Key`), so it stays behind.
 */
private val HarmlessFields =
    arrayOf(
        "accept",
        "accept-encoding",
        "accept-language",
        "user-agent",
        "content-type",
        "content-language",
        "content-encoding",
        "content-length",
        "transfer-encoding",
    )

/** Fields that describe the content of a request: gone with the content when the method became GET (RFC 9110 section 15.4, item 5). */
private val ContentFields =
    arrayOf(
        "content-encoding",
        "content-language",
        "content-location",
        "content-type",
        "content-length",
        "transfer-encoding",
        "digest",
        "content-digest",
        "last-modified",
        "trailer",
        "expect",
    )

/** Fields the connection writes for the origin it reaches: the next hop's own replace them (RFC 9110 section 15.4, item 2). */
private val OriginFields = arrayOf("host")

/** What a redirect does with one field of the request. */
internal enum class FieldGoes {
    /** With the next request. */
    Along,

    /** Nowhere: the connection writes its own, or it described content that is not sent again. */
    Out,

    /** Nowhere: the next request is another origin's, and nobody said this field may go there. */
    Withheld,
}

/** What happens to the field [name] of the request being redirected; [named] are the ones that go to other origins too. */
internal fun fieldGoes(
    name: String,
    content: ContentAfter,
    leaves: Leaves,
    named: Set<FieldName>,
): FieldGoes {
    if (OriginFields.has(name)) return FieldGoes.Out
    if (content == ContentAfter.Dropped && ContentFields.has(name)) return FieldGoes.Out
    if (leaves == Leaves.Stays || HarmlessFields.has(name) || named.any { it.text.equals(name, ignoreCase = true) }) return FieldGoes.Along
    return FieldGoes.Withheld
}

private fun Array<String>.has(name: String): Boolean = any { it.equals(name, ignoreCase = true) }
