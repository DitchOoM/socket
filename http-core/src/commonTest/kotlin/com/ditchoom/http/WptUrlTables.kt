// Third-party notice: THIRD_PARTY_NOTICES/wpt-url.md
package com.ditchoom.http

import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.script

private const val FS = '\uE000'

/** A case of web-platform-tests' url/resources: the data [file] and the case's 1-based [number] in it. */
internal class WptId(
    val file: String,
    val number: Int,
) : CaseId.External {
    override val suite: String get() = "wpt-url"
    override val source: String = "WptId(\"$file\", $number)"

    override fun equals(other: Any?): Boolean = other is WptId && other.source == source

    override fun hashCode(): Int = source.hashCode()

    override fun toString(): String = source
}

/** One record of urltestdata.json. */
internal class WptUrl(
    val number: Int,
    val input: String,
    val base: String?,
    val failure: Boolean,
    val protocol: String,
    val hostname: String,
    val port: String,
    val pathname: String,
    val search: String,
) {
    val id: WptId get() = WptId("urltestdata", number)
    val authority: String get() = hostname + if (port.isEmpty()) "" else ":$port"
}

internal val wptUrls: List<WptUrl> =
    WptUrlVectors.urlRecords.mapIndexed { i, r ->
        val f = r.split(FS)
        WptUrl(i + 1, f[0], if (f[1] == "0") null else f[1].substring(1), f[2] == "1", f[3], f[4], f[5], f[6], f[7])
    }

/** One record of toascii.json: [output] is null where the URL Standard's domain-to-ASCII fails. */
internal class WptHost(
    val number: Int,
    val input: String,
    val output: String?,
) {
    val id: WptId get() = WptId("toascii", number)
}

internal val wptHosts: List<WptHost> =
    WptUrlVectors.toAsciiRecords.mapIndexed { i, r ->
        val f = r.split(FS)
        WptHost(i + 1, f[0], if (f[1] == "0") null else f[1].substring(1))
    }

/** What our stack does with one text: it makes this origin and request target, or it refuses it for a reason. */
internal sealed interface UrlVerdict {
    class Accepts(
        val authority: String,
        val target: String,
    ) : UrlVerdict {
        override fun equals(other: Any?): Boolean = other is Accepts && other.authority == authority && other.target == target

        override fun hashCode(): Int = 31 * authority.hashCode() + target.hashCode()

        override fun toString(): String = "Accepts($authority $target)"
    }

    class Refuses(
        val why: Why,
    ) : UrlVerdict {
        override fun equals(other: Any?): Boolean = other is Refuses && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Refuses($why)"
    }

    /** A refusal that no rule of ours foresaw: [problem] is the typed problem it came with. */
    class RefusedOtherwise(
        val problem: String,
    ) : UrlVerdict {
        override fun equals(other: Any?): Boolean = other is RefusedOtherwise && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "RefusedOtherwise($problem)"
    }
}

/** Why our stack refuses a text the URL Standard reads: each is a rule of the promise (docs/docs/http/urls.md), never a bug. [problems] are the typed problems it may come as (empty: any). */
internal enum class Why(
    val rule: String,
    vararg val problems: String,
) {
    Agreed("the URL Standard fails on it too"),
    NotHttp("only http and https URLs are made: any other scheme is refused", "NoScheme", "UnsupportedScheme"),
    NoAuthoritySlashes(
        "an http URL is written scheme, colon, two slashes (RFC 3986 section 3.2); browsers also read http:host and http:/host",
        "NoScheme",
        "NoAuthority",
    ),
    Whitespace("a URL holds no tab, newline, space or control octet and has none around it; browsers strip them first"),
    Backslash("a backslash is no delimiter (RFC 3986); browsers read it as a slash, so one text names two places"),
    NoAuthority("an authority is required and extra slashes are not skipped", "NoAuthority", "NoScheme"),
    UserInfo("user information is refused (RFC 9110 section 4.2.4 deprecates it): the host is never in doubt", "UserInfo"),
    PercentInHost("a host is not percent-decoded: browsers decode it, we refuse it", "BadHost"),
    PortNotDecimal(
        "a port is decimal digits only: a sign or another character is refused (an empty port is no port, and is read)",
        "BadPort",
    ),
    PortZero("port 0 is no port to connect to", "BadPort"),
    NonDottedDecimalIpv4(
        "an IPv4 address is four decimal octets with no leading zero (RFC 3986 dec-octet), also inside an IPv6 address: the short, hex and octal forms browsers read are refused",
        "BadHost",
    ),
    ZoneInHost("no host text names a zone (RFC 6874 is not offered): an application gives one typed, as a Host.Literal", "BadHost"),
    TrailingDots("one trailing dot is the root of an absolute name, a second is refused", "BadHost"),
    HostCharacters("a host name is letters, digits, hyphen and underscore in labels that are not empty", "BadHost"),
    HostLength("a label is at most 63 octets and a name at most 253 (RFC 1035); the URL Standard does not enforce it", "BadHost"),
    BadPercent("a percent sign is followed by two hexadecimal digits (RFC 3986 section 2.1)", "BadTarget"),
    TargetOctets("a target holds RFC 3986 octets only: browsers percent-encode the rest, we refuse it", "BadTarget"),
    NonPrintable("a Location value holds printable ASCII only", "BadTarget"),
}

/** Where our stack departs from the URL Standard and RFC 3986 on a text we accept: each kind is a pinned deviation, in [wptUrlDeviations]. */
internal enum class Fault(
    val rfc: String,
    val required: String,
    val observed: String,
) {
    UnmappedUnicodeHost(
        "URL Standard 3.3 (domain to ASCII), UTS #46",
        "a non-ASCII host is mapped, normalised and checked before it is punycoded",
        "each label is lower-cased and punycoded as written: another host than the one browsers read",
    ),
    DisallowedUnicodeHost(
        "URL Standard 3.3 (domain to ASCII), UTS #46 section 4",
        "a host with a code point UTS #46 disallows is refused",
        "each label is lower-cased and punycoded as written, so a host the browsers refuse is dialed",
    ),
}

/** The pinned fault: what our stack makes of a case today. [authority] and [target] are literal, so a fix flips the row. */
internal class Pinned(
    val fault: Fault,
    val authority: String,
    val target: String,
)

private fun String.isTargetOctet(): Boolean = this.length == 1 && this[0].code in 0x21..0x7e && this[0] !in "\"<>\\^`{|}#"

/** `scheme:` of the text, lower case, or null (RFC 3986 section 3.1). */
private fun schemeOf(s: String): String? {
    val c = s.indexOf(':')
    if (c <= 0 || !s[0].isLetter() || !s[0].code.let { it < 0x80 }) return null
    for (i in 1 until c) if (!(s[i].isLetterOrDigit() && s[i].code < 0x80 || s[i] in "+-.")) return null
    return s.substring(0, c).lowercase()
}

private fun startsWithHttpSlashes(s: String): Boolean =
    s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)

private fun String.afterSlashes(): String = substringAfter("//")

private fun authorityOf(s: String): String {
    val rest = s.afterSlashes()
    val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    return if (end < 0) rest else rest.substring(0, end)
}

/** The request target as the text wrote it: what follows the authority, up to the fragment, with the root added where a path is missing. */
private fun targetAsWritten(s: String): String {
    val rest = s.afterSlashes()
    val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    val after = if (end < 0) "" else rest.substring(end).substringBefore('#')
    return if (after.isEmpty() || after.startsWith('?')) "/$after" else after
}

private fun hostPart(authority: String): String =
    if (authority.startsWith('[')) authority.substringBefore(']') + "]" else authority.substringBefore(':')

private fun portPart(authority: String): String? {
    val afterHost = authority.removePrefix(hostPart(authority))
    return if (afterHost.startsWith(':')) afterHost.substring(1) else null
}

private val dottedQuad = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")

private fun looksLikeIpv4(hostname: String): Boolean = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}").matches(hostname)

/** The first rule of the promise that refuses [s] (an absolute text) where the URL Standard makes [hostname], or null. */
private fun refusalOf(
    s: String,
    hostname: String,
): Why? {
    if (s.any { it == '\t' || it == '\n' || it == '\r' } || s.first().code <= 0x20 || s.last().code <= 0x20) return Why.Whitespace
    if (!startsWithHttpSlashes(s)) return Why.NoAuthoritySlashes
    val beforeFragment = s.substringBefore('#')
    if ('\\' in beforeFragment) return Why.Backslash
    val authority = authorityOf(s)
    if (authority.isEmpty()) return Why.NoAuthority
    if ('@' in authority) return Why.UserInfo
    val host = hostPart(authority)
    if (!host.startsWith('[') && '%' in host) return Why.PercentInHost
    if (host.startsWith('[') && '%' in host) return Why.ZoneInHost
    if (!host.startsWith('[') && host.endsWith("..")) return Why.TrailingDots
    val port = portPart(authority)
    if (port != null && port.isNotEmpty() && port.all { it == '0' }) return Why.PortZero
    if (!host.startsWith('[')) {
        val h = host.lowercase().trimEnd('.')
        val labels = h.split('.')
        val quad = dottedQuad.matches(h) && labels.all { it.length <= 3 && it.toInt() <= 255 && (it.length == 1 || it[0] != '0') }
        if ((looksLikeIpv4(hostname) || labels.last().all { it in '0'..'9' }) && !quad) return Why.NonDottedDecimalIpv4
        val ascii = h.all { it.code < 0x80 }
        if (ascii &&
            (
                h.isEmpty() ||
                    labels.any { it.isEmpty() } ||
                    h.any { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.') }
            )
        ) {
            return Why.HostCharacters
        }
    }
    val target = beforeFragment.substring(beforeFragment.indexOf(authority) + authority.length)
    var i = 0
    while (i < target.length) {
        val c = target[i]
        if (c == '%') {
            val hex = { k: Int -> k < target.length && (target[k] in '0'..'9' || target[k] in 'a'..'f' || target[k] in 'A'..'F') }
            if (!hex(i + 1) || !hex(i + 2)) return Why.BadPercent
        } else if (!c.toString().isTargetOctet() && c != '%') {
            return Why.TargetOctets
        }
        i++
    }
    return null
}

/** The expectation of one case of urltestdata.json, from the promise: [pins] names the faults. */
internal fun WptUrl.expected(): UrlVerdict? {
    wptUrlDeviations[number]?.let { return UrlVerdict.Accepts(it.authority, it.target) }
    val base = base
    if (base != null) return expectedResolved(base)
    if (failure) return UrlVerdict.Refuses(Why.Agreed)
    if (protocol != "http:" && protocol != "https:") return UrlVerdict.Refuses(Why.NotHttp)
    refusalOf(input, hostname)?.let { return UrlVerdict.Refuses(it) }
    return UrlVerdict.Accepts(authority, targetAsWritten(input))
}

private fun WptUrl.expectedResolved(base: String): UrlVerdict? {
    val baseScheme = schemeOf(base)
    if ((baseScheme != "http" && baseScheme != "https") || '@' in authorityOf(base)) return null
    if (failure) return UrlVerdict.Refuses(Why.Agreed)
    if (input.any { it.code !in 0x21..0x7e }) return UrlVerdict.Refuses(Why.NonPrintable)
    val reference = input.substringBefore('#')
    val scheme = schemeOf(reference)
    if (scheme != null && scheme != "http" && scheme != "https") return UrlVerdict.Refuses(Why.NotHttp)
    val absolute =
        when {
            scheme != null -> reference
            reference.startsWith("//") -> "$baseScheme:$reference"
            else -> null
        }
    if (absolute != null) {
        refusalOf(absolute, hostname)?.let { return UrlVerdict.Refuses(it) }
        return UrlVerdict.Accepts(authority, targetAsWritten(absolute))
    }
    val bad =
        refusalOf(
            if (reference.startsWith('/') ||
                reference.startsWith('?') ||
                reference.isEmpty()
            ) {
                "$baseScheme://h$reference"
            } else {
                "$baseScheme://h/$reference"
            },
            "h",
        )
    if (bad != null) return UrlVerdict.Refuses(bad)
    // An empty query stays on the request target; the URL Standard drops it.
    return UrlVerdict.Accepts(authority, pathname + search + if (reference.endsWith('?') && search.isEmpty()) "?" else "")
}

internal fun UrlParse.verdict(expected: UrlVerdict): UrlVerdict =
    when (this) {
        is UrlParse.Parsed -> UrlVerdict.Accepts(url.origin.authority.text, url.target.text)
        is UrlParse.Invalid -> refusal(problem, expected)
    }

private fun refusal(
    problem: UrlProblem,
    expected: UrlVerdict,
): UrlVerdict {
    val name = problem::class.simpleName ?: "?"
    val why = (expected as? UrlVerdict.Refuses)?.why
    return if (why != null && (why.problems.isEmpty() || name in why.problems)) expected else UrlVerdict.RefusedOtherwise(name)
}

/** The absolute and the relative cases of urltestdata.json: the URL as a user typed it, and as a `Location` is resolved against its base. */
internal class WptUrlTableTest : ConformanceTable<UrlVerdict>("wpt-url") {
    private val rows: List<Pair<WptUrl, UrlVerdict>> = wptUrls.mapNotNull { v -> v.expected()?.let { v to it } }

    private val byId: Map<CaseId, WptUrl> = rows.associate { it.first.id to it.first }

    override val cases: List<Case<UrlVerdict>> = rows.map { (v, e) -> Case(v.id, script { }, e) }

    override fun observe(
        case: Case<UrlVerdict>,
        steps: List<Step>,
    ): UrlVerdict {
        val v = byId.getValue(case.id)
        val base = v.base ?: return Url.parse(v.input).verdict(case.verdict)
        val parsedBase = (Url.parse(base) as? UrlParse.Parsed)?.url ?: return UrlVerdict.RefusedOtherwise("base ${v.number}")
        return when (val r = resolveLocation(parsedBase, Fragment.None, v.input)) {
            is Resolved.To -> UrlVerdict.Accepts(r.url.origin.authority.text, r.url.target.text)
            Resolved.Refused -> {
                val e = case.verdict
                if (e is UrlVerdict.Refuses) e else UrlVerdict.RefusedOtherwise("Refused")
            }
        }
    }
}

/** What the text of toascii.json is, as the host of an origin: the expectation from the promise. */
internal fun WptHost.expected(): UrlVerdict {
    wptHostDeviations[number]?.let { return UrlVerdict.Accepts(it.authority, "") }
    val out = output ?: return UrlVerdict.Refuses(Why.Agreed)
    val labels = out.split('.')
    return when {
        input.any { it.code < 0x80 && !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.') } ->
            UrlVerdict.Refuses(Why.HostCharacters)
        labels.any { it.length > 63 } || out.length > 253 -> UrlVerdict.Refuses(Why.HostLength)
        labels.any { it.isEmpty() } || out.any { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.') } ->
            UrlVerdict.Refuses(Why.HostCharacters)
        else -> UrlVerdict.Accepts(out, "")
    }
}

/** toascii.json: the URL Standard's domain-to-ASCII cases, judged on [Host.parse] (the host of every URL we make). */
internal class WptToAsciiTableTest : ConformanceTable<UrlVerdict>("wpt-toascii") {
    private val byId: Map<CaseId, WptHost> = wptHosts.associateBy { it.id }

    override val cases: List<Case<UrlVerdict>> = wptHosts.map { Case(it.id, script { }, it.expected()) }

    override fun observe(
        case: Case<UrlVerdict>,
        steps: List<Step>,
    ): UrlVerdict {
        val v = byId.getValue(case.id)
        return when (val parsed = Host.parse(v.input)) {
            is HostParse.Parsed -> UrlVerdict.Accepts(parsed.host.toString(), "")
            is HostParse.Invalid -> {
                val name = parsed.problem::class.simpleName ?: parsed.problem.toString()
                val why =
                    when (name) {
                        "Empty", "EmptyLabel", "Forbidden" -> Why.HostCharacters
                        "LabelTooLong", "NameTooLong" -> Why.HostLength
                        "NumericLastLabel" -> Why.NonDottedDecimalIpv4
                        "TrailingDots" -> Why.TrailingDots
                        else -> null
                    }
                val e = case.verdict
                when {
                    e is UrlVerdict.Refuses && (e.why == Why.Agreed || e.why == why) -> e
                    else -> UrlVerdict.RefusedOtherwise(name)
                }
            }
        }
    }
}
