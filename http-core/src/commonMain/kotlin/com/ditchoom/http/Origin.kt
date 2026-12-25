package com.ditchoom.http

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.HostProblem
import com.ditchoom.address.IpFamily
import com.ditchoom.address.Port
import com.ditchoom.address.PortParse
import com.ditchoom.address.PortProblem

/** Where an HTTP request goes (RFC 6454): a scheme, a host and a port. Transports never see a URL: they take [dial]. */
@ExperimentalHttpApi
public sealed interface Origin {
    /** The host, as a name or an IP literal. */
    public val host: Host

    /** The port: the scheme's default when the text named none. */
    public val port: Port

    /** The scheme: `http` or `https`. */
    public val scheme: Scheme

    /** The dial target of this origin. */
    public val dial: Dial.HostPort get() = Dial.HostPort(host, port)

    /** The `host[:port]` a request's Host field carries: brackets for IPv6, the port left out when it is the scheme's default. */
    public val authority: Authority get() = Authority(authorityText())

    /** `http://host[:port]`: no TLS. */
    public class Http(
        override val host: Host,
        override val port: Port = DEFAULT_HTTP_PORT,
    ) : Origin {
        override val scheme: Scheme get() = Scheme.Http

        override fun equals(other: Any?): Boolean = other is Http && other.host == host && other.port == port

        override fun hashCode(): Int = 31 * host.hashCode() + port.hashCode()

        override fun toString(): String = "http://${authorityText()}"

        public companion object {
            /** `Origin.Http("example.com", 8080)`: a host written in code; throws [com.ditchoom.address.InvalidHost]. */
            public operator fun invoke(
                host: String,
                port: Int = DEFAULT_HTTP_PORT.number,
            ): Http = Http(Host(host), Port(port))

            /** `Origin.Http("example.com", port)` on a [Port] already checked. */
            public operator fun invoke(
                host: String,
                port: Port,
            ): Http = Http(Host(host), port)
        }
    }

    /** `https://host[:port]`: TLS. */
    public class Https(
        override val host: Host,
        override val port: Port = DEFAULT_HTTPS_PORT,
    ) : Origin {
        override val scheme: Scheme get() = Scheme.Https

        override fun equals(other: Any?): Boolean = other is Https && other.host == host && other.port == port

        override fun hashCode(): Int = 31 * host.hashCode() + port.hashCode()

        override fun toString(): String = "https://${authorityText()}"

        public companion object {
            /** `Origin.Https("example.com")`: a host written in code; throws [com.ditchoom.address.InvalidHost]. */
            public operator fun invoke(
                host: String,
                port: Int = DEFAULT_HTTPS_PORT.number,
            ): Https = Https(Host(host), Port(port))

            /** `Origin.Https("example.com", port)` on a [Port] already checked. */
            public operator fun invoke(
                host: String,
                port: Port,
            ): Https = Https(Host(host), port)
        }
    }

    public companion object {
        /** `https://example.com` or `http://example.com:8080`, written in code; throws [InvalidUrl]. */
        public operator fun invoke(text: String): Origin =
            when (val parsed = parse(text)) {
                is OriginParse.Parsed -> parsed.origin
                is OriginParse.Invalid -> throw InvalidUrl(parsed.problem)
            }

        /** Text a user typed or a file held: never throws. A path, query or fragment is no part of an origin. */
        public fun parse(text: String): OriginParse =
            when (val parsed = parseUrl(text)) {
                is UrlParse.Parsed ->
                    if (parsed.url.target.text == "/" && '?' !in text && '#' !in text) {
                        OriginParse.Parsed(parsed.url.origin)
                    } else {
                        OriginParse.Invalid(UrlProblem.NotAnOrigin)
                    }
                is UrlParse.Invalid -> OriginParse.Invalid(parsed.problem)
            }
    }
}

private val DEFAULT_HTTP_PORT = Port(80)
private val DEFAULT_HTTPS_PORT = Port(443)

private fun Origin.authorityText(): String {
    val text =
        when (val h = host) {
            is Host.Literal -> if (h.address.family == IpFamily.V6) "[${h.address.withoutZone()}]" else h.address.toString()
            is Host.Name -> h.ascii
        }
    val default = if (this is Origin.Https) DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT
    return if (port == default) text else "$text:$port"
}

/** What [Origin.parse] made of a text. */
@ExperimentalHttpApi
public sealed interface OriginParse {
    /** The text is the origin [origin]. */
    public class Parsed(
        public val origin: Origin,
    ) : OriginParse {
        override fun equals(other: Any?): Boolean = other is Parsed && other.origin == origin

        override fun hashCode(): Int = origin.hashCode()

        override fun toString(): String = "Parsed($origin)"
    }

    /** The text is no origin, for [problem]. The text is not kept: it may hold a password or a token, and this is logged. */
    public class Invalid(
        public val problem: UrlProblem,
    ) : OriginParse {
        override fun equals(other: Any?): Boolean = other is Invalid && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "Invalid($problem)"
    }
}

/** An absolute `http` or `https` URL: an [origin] and the [target] a request names on it. The fragment never goes on the wire and is dropped. */
@ExperimentalHttpApi
public sealed interface Url {
    /** Where it is. */
    public val origin: Origin

    /** `/path?query`: the origin form of the request target. */
    public val target: RequestTarget

    /** `http://host[:port]/path`. */
    public class Http(
        override val origin: Origin.Http,
        override val target: RequestTarget = RequestTarget.Root,
    ) : Url {
        override fun equals(other: Any?): Boolean = other is Http && other.origin == origin && other.target == target

        override fun hashCode(): Int = 31 * origin.hashCode() + target.hashCode()

        override fun toString(): String = "$origin$target"

        public companion object {
            /** `Url.Http("http://example.com/x")`, written in code; throws [InvalidUrl] for a text that is no `http` URL. */
            public operator fun invoke(text: String): Http =
                when (val url = Url(text)) {
                    is Http -> url
                    is Https -> throw InvalidUrl(UrlProblem.UnsupportedScheme(Scheme.Https))
                }
        }
    }

    /** `https://host[:port]/path`. */
    public class Https(
        override val origin: Origin.Https,
        override val target: RequestTarget = RequestTarget.Root,
    ) : Url {
        override fun equals(other: Any?): Boolean = other is Https && other.origin == origin && other.target == target

        override fun hashCode(): Int = 31 * origin.hashCode() + target.hashCode()

        override fun toString(): String = "$origin$target"

        public companion object {
            /** `Url.Https("https://example.com/wt")`, written in code; throws [InvalidUrl] for a text that is no `https` URL. */
            public operator fun invoke(text: String): Https =
                when (val url = Url(text)) {
                    is Https -> url
                    is Http -> throw InvalidUrl(UrlProblem.UnsupportedScheme(Scheme.Http))
                }
        }
    }

    public companion object {
        /** An `http` or `https` URL written in code; throws [InvalidUrl]. */
        public operator fun invoke(text: String): Url =
            when (val parsed = parse(text)) {
                is UrlParse.Parsed -> parsed.url
                is UrlParse.Invalid -> throw InvalidUrl(parsed.problem)
            }

        /** Text a user typed or a file held: never throws. */
        public fun parse(text: String): UrlParse = parseUrl(text)
    }
}

/** What [Url.parse] made of a text. */
@ExperimentalHttpApi
public sealed interface UrlParse {
    /** The text is the URL [url]. */
    public class Parsed(
        public val url: Url,
    ) : UrlParse {
        override fun equals(other: Any?): Boolean = other is Parsed && other.url == url

        override fun hashCode(): Int = url.hashCode()

        override fun toString(): String = "Parsed($url)"
    }

    /** The text is no URL, for [problem]. The text is not kept: it may hold a password or a token, and this is logged. */
    public class Invalid(
        public val problem: UrlProblem,
    ) : UrlParse {
        override fun equals(other: Any?): Boolean = other is Invalid && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "Invalid($problem)"
    }
}

/** Why a text is no `http` or `https` URL. */
@ExperimentalHttpApi
public sealed interface UrlProblem {
    /** No `scheme://`. */
    public object NoScheme : UrlProblem {
        override fun toString(): String = "NoScheme"
    }

    /** A scheme that is not `http` or `https`, or the other one of the two where one is required. */
    public class UnsupportedScheme(
        public val scheme: Scheme,
    ) : UrlProblem {
        override fun equals(other: Any?): Boolean = other is UnsupportedScheme && other.scheme == scheme

        override fun hashCode(): Int = scheme.hashCode()

        override fun toString(): String = "UnsupportedScheme($scheme)"
    }

    /** Nothing between `//` and the path. */
    public object NoAuthority : UrlProblem {
        override fun toString(): String = "NoAuthority"
    }

    /** `user:password@host`: credentials in a URL are refused. */
    public object UserInfo : UrlProblem {
        override fun toString(): String = "UserInfo"
    }

    /** The host, which starts at index [at] of the text, is none; a position [problem] names counts from there. */
    public class BadHost(
        public val problem: HostProblem,
        public val at: Int,
    ) : UrlProblem {
        override fun equals(other: Any?): Boolean = other is BadHost && other.problem == problem && other.at == at

        override fun hashCode(): Int = 31 * problem.hashCode() + at

        override fun toString(): String = "BadHost($problem, at=$at)"
    }

    /** The port, which starts at index [at] of the text, is none. */
    public class BadPort(
        public val problem: PortProblem,
        public val at: Int,
    ) : UrlProblem {
        override fun equals(other: Any?): Boolean = other is BadPort && other.problem == problem && other.at == at

        override fun hashCode(): Int = 31 * problem.hashCode() + at

        override fun toString(): String = "BadPort($problem, at=$at)"
    }

    /** The path and query are none: the character at index [at] of the text may not be in a URL (a space, a letter outside ASCII, a `%` with no two digits). */
    public class BadTarget(
        public val at: Int,
    ) : UrlProblem {
        override fun equals(other: Any?): Boolean = other is BadTarget && other.at == at

        override fun hashCode(): Int = at

        override fun toString(): String = "BadTarget(at=$at)"
    }

    /** A URL with a path, query or fragment where only an origin is. */
    public object NotAnOrigin : UrlProblem {
        override fun toString(): String = "NotAnOrigin"
    }
}

/** A URL or origin written in code that is none. It does not hold the text, which may hold a password or a token. */
@ExperimentalHttpApi
public class InvalidUrl(
    public val problem: UrlProblem,
) : IllegalArgumentException() {
    override fun toString(): String = "InvalidUrl($problem)"
}

private const val HTTP_SCHEME = "http://"
private const val HTTPS_SCHEME = "https://"

private fun parseUrl(text: String): UrlParse {
    fun invalid(problem: UrlProblem) = UrlParse.Invalid(problem)
    val https = text.startsWith(HTTPS_SCHEME, ignoreCase = true)
    val http = !https && text.startsWith(HTTP_SCHEME, ignoreCase = true)
    if (!https && !http) {
        val colon = text.indexOf("://")
        if (colon <= 0) return invalid(UrlProblem.NoScheme)
        return when (val scheme = runCatching { Scheme(text.substring(0, colon).lowercase()) }.getOrNull()) {
            null -> invalid(UrlProblem.NoScheme)
            else -> invalid(UrlProblem.UnsupportedScheme(scheme))
        }
    }
    val authorityStart = if (https) HTTPS_SCHEME.length else HTTP_SCHEME.length
    val rest = text.substring(authorityStart)
    val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authorityEnd)
    if (authority.isEmpty()) return invalid(UrlProblem.NoAuthority)
    if ('@' in authority) return invalid(UrlProblem.UserInfo)
    val hostEnd =
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close < 0) authority.length else close + 1
        } else {
            authority.indexOf(':').let { if (it < 0) authority.length else it }
        }
    val host =
        when (val parsed = Host.parse(authority.substring(0, hostEnd))) {
            is HostParse.Parsed -> parsed.host
            is HostParse.Invalid -> return invalid(UrlProblem.BadHost(parsed.problem, authorityStart))
        }
    val defaultPort = if (https) DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT
    val port =
        // RFC 3986 section 3.2.3: `http://h:/` has a colon and no port, which is no port at all.
        if (hostEnd >= authority.length || hostEnd == authority.length - 1 && authority[hostEnd] == ':') {
            defaultPort
        } else if (authority[hostEnd] != ':') {
            return invalid(UrlProblem.BadHost(HostProblem.Forbidden(hostEnd), authorityStart))
        } else {
            when (val parsed = Port.parse(authority.substring(hostEnd + 1))) {
                is PortParse.Parsed -> parsed.port
                is PortParse.Invalid -> return invalid(UrlProblem.BadPort(parsed.problem, authorityStart + hostEnd + 1))
            }
        }
    val afterAuthority = rest.substring(authorityEnd)
    val withoutFragment = afterAuthority.substringBefore('#')
    val targetText = if (withoutFragment.isEmpty() || withoutFragment.startsWith('?')) "/$withoutFragment" else withoutFragment
    val bad = firstNonTargetOctet(targetText)
    if (bad >= 0) {
        // A URL with no path was given its `/`, which is not in the text.
        val given = if (targetText.length == withoutFragment.length) bad else bad - 1
        return invalid(UrlProblem.BadTarget(authorityStart + authorityEnd + given))
    }
    val target = RequestTarget(targetText)
    return UrlParse.Parsed(
        if (https) Url.Https(Origin.Https(host, port), target) else Url.Http(Origin.Http(host, port), target),
    )
}
