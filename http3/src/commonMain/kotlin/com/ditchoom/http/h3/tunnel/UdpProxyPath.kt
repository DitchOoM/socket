package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.Port
import com.ditchoom.address.PortParse
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.Value

/** The variable of a proxy's URI template that the target's host goes in (RFC 9298 section 2). */
private const val HOST = "target_host"

/** The variable that the target's port goes in. */
private const val PORT = "target_port"

/**
 * The path and query of a UDP proxy's URI template (RFC 9298 section 2): `/masque/{target_host}/{target_port}/` or
 * `/masque{?target_host,target_port}`. A client expands it for its target, a server reads the target back out of it.
 *
 * Templates are RFC 6570's up to level 3, with the restrictions of RFC 9298: only `{var}`, `{?var}` and `{&var}`, one variable or several.
 * A variable other than the two is undefined and expands to nothing.
 */
@ExperimentalHttpApi
@Value
public class UdpProxyPath private constructor(
    /** The template as it was written. */
    public val text: String,
    private val parts: List<TemplatePart>,
) {
    /** The path and query that ask for [target]. */
    internal fun expand(target: Dial.HostPort): String = expand(target.host.templateValue(), target.port.number.toString())

    /** The path and query that ask for no target, but for an address at the proxy (draft-ietf-masque-connect-udp-listen-16 section 2). */
    internal fun expandForAnyone(): String = expand(ANYONE, ANYONE)

    private fun expand(
        host: String,
        port: String,
    ): String =
        buildString {
            for (part in parts) {
                when (part) {
                    is TemplatePart.Literal -> append(part.text)
                    is TemplatePart.Expression -> {
                        var lead = part.kind.first
                        for (variable in part.variables) {
                            val value =
                                when (variable) {
                                    HOST -> host
                                    PORT -> port
                                    else -> continue
                                }
                            append(lead)
                            lead = part.kind.between
                            if (part.kind != ExpressionKind.Simple) append(variable).append('=')
                            appendEncoded(value)
                        }
                    }
                }
            }
        }

    /** What [path], a request's, asks for, or why it asks for nothing this template has. */
    internal fun read(path: String): PathRead {
        val host = StringBuilder()
        val port = StringBuilder()
        var at = 0
        for (part in parts) {
            when (part) {
                is TemplatePart.Literal -> {
                    if (!path.startsWith(part.text, at)) return PathRead.NotThisPath
                    at += part.text.length
                }
                is TemplatePart.Expression -> {
                    var lead = part.kind.first
                    for (variable in part.variables) {
                        if (variable != HOST && variable != PORT) continue
                        val name = if (part.kind == ExpressionKind.Simple) lead else "$lead$variable="
                        if (!path.startsWith(name, at)) return PathRead.NotThisPath
                        at += name.length
                        lead = part.kind.between
                        val from = at
                        while (at < path.length && path[at] !in VALUE_ENDS) at++
                        (if (variable == HOST) host else port).clear().append(path, from, at)
                    }
                }
            }
        }
        if (at != path.length) return PathRead.NotThisPath
        return targetOf(host.toString(), port.toString())
    }

    override fun toString(): String = text

    public companion object {
        /** `/.well-known/masque/udp/{target_host}/{target_port}/`, where a proxy known by host and port alone is asked (RFC 9298 section 2). */
        public val WellKnown: UdpProxyPath = invoke("/.well-known/masque/udp/{$HOST}/{$PORT}/")

        /** A template written in code; throws [InvalidUdpProxyTemplate] for text that is none. */
        public operator fun invoke(text: String): UdpProxyPath =
            when (val parsed = parse(text)) {
                is UdpProxyPathParse.Parsed -> parsed.path
                is UdpProxyPathParse.Invalid -> throw InvalidUdpProxyTemplate(parsed.text, parsed.problem)
            }

        /** Text a user typed or a file held: never throws. */
        public fun parse(text: String): UdpProxyPathParse =
            when (val read = templateParts(text)) {
                is PartsRead.Read -> UdpProxyPathParse.Parsed(UdpProxyPath(text, read.parts))
                is PartsRead.Refused -> UdpProxyPathParse.Invalid(text, read.problem)
            }
    }
}

/** What [UdpProxyPath.parse] made of a text. */
@ExperimentalHttpApi
public sealed interface UdpProxyPathParse {
    /** The text is the template [path]. */
    @Value
    public class Parsed(
        public val path: UdpProxyPath,
    ) : UdpProxyPathParse

    /** The text is no template of a UDP proxy, for [problem]. */
    @Value
    public class Invalid(
        public val text: String,
        public val problem: UdpProxyTemplateProblem,
    ) : UdpProxyPathParse
}

/** Why a text is no URI template of a UDP proxy (RFC 9298 section 2). Positions are indexes into the text. */
@ExperimentalHttpApi
public sealed interface UdpProxyTemplateProblem {
    /** It is no `https://` URI: HTTP/3 has no other scheme. */
    public data object NotHttps : UdpProxyTemplateProblem

    /** The part between `https://` and the path is no host and port. A variable has no place there. */
    public data object BadAuthority : UdpProxyTemplateProblem

    /** The path does not begin with a slash. */
    public data object NoPath : UdpProxyTemplateProblem

    /** The character at [at] has no place in a request's path: a space, a control or non-ASCII character, `#`, or a `%` with no two hex digits behind it. */
    @Value
    public class Forbidden(
        public val at: Int,
    ) : UdpProxyTemplateProblem

    /** The expression that begins at [at] is not closed, is empty, or names a variable that is none. */
    @Value
    public class BadExpression(
        public val at: Int,
    ) : UdpProxyTemplateProblem

    /** The expression at [at] uses an operator or a modifier RFC 9298 excludes: anything but `{var}`, `{?var}` and `{&var}`. */
    @Value
    public class OperatorNotAllowed(
        public val at: Int,
    ) : UdpProxyTemplateProblem

    /** The template does not name the variable [name] exactly once. */
    @Value
    public class VariableNotOnce(
        public val name: String,
    ) : UdpProxyTemplateProblem
}

/** A template written in code that is none. */
@ExperimentalHttpApi
@Value
public class InvalidUdpProxyTemplate(
    public val text: String,
    public val problem: UdpProxyTemplateProblem,
) : IllegalArgumentException("not the URI template of a UDP proxy: '$text' ($problem)")

/** What a request's path came to. */
internal sealed interface PathRead {
    class Target(
        val target: Dial.HostPort,
    ) : PathRead

    /** No target: an address at the proxy, for whoever writes to it. */
    data object Anyone : PathRead

    /** The path is another one than the template's. */
    data object NotThisPath : PathRead

    /** The path is the template's, and what stands in it is no host and port. */
    data object BadTarget : PathRead
}

internal enum class ExpressionKind(
    val first: String,
    val between: String,
) {
    /** `{a,b}`: the values alone. */
    Simple("", ","),

    /** `{?a,b}`: a query. */
    Query("?", "&"),

    /** `{&a,b}`: more of a query. */
    MoreQuery("&", "&"),
}

/** A piece of a template. */
internal sealed interface TemplatePart {
    @Value
    class Literal(
        val text: String,
    ) : TemplatePart

    @Value
    class Expression(
        val kind: ExpressionKind,
        val variables: List<String>,
    ) : TemplatePart
}

private sealed interface PartsRead {
    class Read(
        val parts: List<TemplatePart>,
    ) : PartsRead

    class Refused(
        val problem: UdpProxyTemplateProblem,
    ) : PartsRead
}

/** What ends a value in a path: every character an expansion encodes and a template may have behind an expression. */
private const val VALUE_ENDS = "/?&,=;"

private const val UNRESERVED = "-._~"
private const val HEX = "0123456789ABCDEF"
private const val NOT_IN_A_PATH = "\"<>\\^`|}#"

private fun templateParts(text: String): PartsRead {
    if (!text.startsWith('/')) return PartsRead.Refused(UdpProxyTemplateProblem.NoPath)
    val parts = ArrayList<TemplatePart>()
    val named = ArrayList<String>()
    var literalFrom = 0
    var at = 0
    while (at < text.length) {
        val c = text[at]
        when {
            c == '{' -> {
                if (at > literalFrom) parts += TemplatePart.Literal(text.substring(literalFrom, at))
                val close = text.indexOf('}', at)
                if (close < 0) return PartsRead.Refused(UdpProxyTemplateProblem.BadExpression(at))
                when (val read = expression(text.substring(at + 1, close), at)) {
                    is ExpressionRead.Refused -> return PartsRead.Refused(read.problem)
                    is ExpressionRead.Read -> {
                        parts += read.expression
                        named += read.expression.variables
                    }
                }
                at = close + 1
                literalFrom = at
            }
            c == '%' -> {
                if (at + 2 >= text.length || !text[at + 1].isHex() || !text[at + 2].isHex()) {
                    return PartsRead.Refused(UdpProxyTemplateProblem.Forbidden(at))
                }
                at += 3
            }
            c !in '!'..'~' || c in NOT_IN_A_PATH -> return PartsRead.Refused(UdpProxyTemplateProblem.Forbidden(at))
            else -> at++
        }
    }
    if (at > literalFrom) parts += TemplatePart.Literal(text.substring(literalFrom))
    for (name in listOf(HOST, PORT)) {
        if (named.count { it == name } != 1) return PartsRead.Refused(UdpProxyTemplateProblem.VariableNotOnce(name))
    }
    return PartsRead.Read(parts)
}

private sealed interface ExpressionRead {
    class Read(
        val expression: TemplatePart.Expression,
    ) : ExpressionRead

    class Refused(
        val problem: UdpProxyTemplateProblem,
    ) : ExpressionRead
}

private fun expression(
    inside: String,
    at: Int,
): ExpressionRead {
    if (inside.isEmpty()) return ExpressionRead.Refused(UdpProxyTemplateProblem.BadExpression(at))
    val kind =
        when (inside[0]) {
            '?' -> ExpressionKind.Query
            '&' -> ExpressionKind.MoreQuery
            // RFC 6570 section 2.2: the other operators, and those it keeps for later.
            in "+#./;=,!@|" -> return ExpressionRead.Refused(UdpProxyTemplateProblem.OperatorNotAllowed(at))
            else -> ExpressionKind.Simple
        }
    val names = (if (kind == ExpressionKind.Simple) inside else inside.substring(1)).split(',')
    for (name in names) {
        // Level 4's modifiers.
        if (name.endsWith('*') || ':' in name) return ExpressionRead.Refused(UdpProxyTemplateProblem.OperatorNotAllowed(at))
        val fine = name.isNotEmpty() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '.' }
        if (!fine) return ExpressionRead.Refused(UdpProxyTemplateProblem.BadExpression(at))
    }
    return ExpressionRead.Read(TemplatePart.Expression(kind, names))
}

private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** This host as RFC 9298 section 3 writes it: an address without brackets and without a zone. */
private fun Host.templateValue(): String =
    when (this) {
        is Host.Name -> lookup
        is Host.Literal -> address.withoutZone().toString()
    }

/** Appends [value], all ASCII, with everything but RFC 3986's unreserved characters percent-encoded. */
private fun StringBuilder.appendEncoded(value: String) {
    for (c in value) {
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in UNRESERVED) {
            append(c)
        } else {
            append('%').append(HEX[c.code shr 4 and 0xF]).append(HEX[c.code and 0xF])
        }
    }
}

private fun targetOf(
    host: String,
    port: String,
): PathRead {
    // The character itself is accepted beside its percent-encoding, which the draft asks a client for.
    val anyHost = host == ANYONE || host.equals(ANYONE_ENCODED, ignoreCase = true)
    val anyPort = port == ANYONE || port.equals(ANYONE_ENCODED, ignoreCase = true)
    if (anyHost || anyPort) return if (anyHost && anyPort) PathRead.Anyone else PathRead.BadTarget
    val name = StringBuilder()
    var at = 0
    while (at < host.length) {
        if (host[at] != '%') {
            name.append(host[at++])
            continue
        }
        if (at + 2 >= host.length || !host[at + 1].isHex() || !host[at + 2].isHex()) return PathRead.BadTarget
        val octet = host.substring(at + 1, at + 3).toInt(16)
        // A name in its wire form is ASCII: an internationalised one comes as its A-label.
        if (octet >= ASCII_LIMIT) return PathRead.BadTarget
        name.append(octet.toChar())
        at += 3
    }
    // The brackets are the authority's, not the address's (RFC 9298 section 3).
    if (name.startsWith('[')) return PathRead.BadTarget
    val parsed =
        when (val read = Host.parse(name.toString())) {
            is HostParse.Parsed -> read.host
            is HostParse.Invalid -> return PathRead.BadTarget
        }
    return when (val read = Port.parse(port)) {
        is PortParse.Parsed -> PathRead.Target(Dial(parsed, read.port))
        is PortParse.Invalid -> PathRead.BadTarget
    }
}

private const val ASCII_LIMIT = 0x80

/** Host and port of a request that has no target. */
private const val ANYONE = "*"
private const val ANYONE_ENCODED = "%2A"

/** Whether this host names an interface of this device, which no proxy could make anything of. */
internal fun Host.hasZone(): Boolean =
    when (this) {
        is Host.Literal -> address != address.withoutZone()
        is Host.Name -> false
    }
