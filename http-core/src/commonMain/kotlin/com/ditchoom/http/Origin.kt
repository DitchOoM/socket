package com.ditchoom.http

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.HostProblem
import com.ditchoom.address.IpFamily
import com.ditchoom.address.Port
import com.ditchoom.address.PortParse
import com.ditchoom.address.PortProblem
import com.ditchoom.http.client.Authority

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
    public data class Http(
        override val host: Host,
        override val port: Port = DEFAULT_HTTP_PORT,
    ) : Origin {
        override val scheme: Scheme get() = Scheme.Http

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
    public data class Https(
        override val host: Host,
        override val port: Port = DEFAULT_HTTPS_PORT,
    ) : Origin {
        override val scheme: Scheme get() = Scheme.Https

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
                is OriginParse.Invalid -> throw InvalidUrl(parsed.text, parsed.problem)
            }

        /** Text a user typed or a file held: never throws. A path, query or fragment is no part of an origin. */
        public fun parse(text: String): OriginParse =
            when (val parsed = parseUrl(text)) {
                is UrlParse.Parsed ->
                    if (parsed.url.target.text == "/" && '?' !in text && '#' !in text) {
                        OriginParse.Parsed(parsed.url.origin)
                    } else {
                        OriginParse.Invalid(text, UrlProblem.NotAnOrigin)
                    }
                is UrlParse.Invalid -> OriginParse.Invalid(text, parsed.problem)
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
    public data class Parsed(
        public val origin: Origin,
    ) : OriginParse

    /** The text is no origin, for [problem]. */
    public data class Invalid(
        public val text: String,
        public val problem: UrlProblem,
    ) : OriginParse
}

/** An absolute `http` or `https` URL: an [origin] and the [target] a request names on it. The fragment never goes on the wire and is dropped. */
@ExperimentalHttpApi
public sealed interface Url {
    /** Where it is. */
    public val origin: Origin

    /** `/path?query`: the origin form of the request target. */
    public val target: RequestTarget

    /** `http://host[:port]/path`. */
    public data class Http(
        override val origin: Origin.Http,
        override val target: RequestTarget = RequestTarget.Root,
    ) : Url {
        override fun toString(): String = "$origin$target"

        public companion object {
            /** `Url.Http("http://example.com/x")`, written in code; throws [InvalidUrl] for a text that is no `http` URL. */
            public operator fun invoke(text: String): Http =
                when (val url = Url(text)) {
                    is Http -> url
                    is Https -> throw InvalidUrl(text, UrlProblem.UnsupportedScheme(Scheme.Https))
                }
        }
    }

    /** `https://host[:port]/path`. */
    public data class Https(
        override val origin: Origin.Https,
        override val target: RequestTarget = RequestTarget.Root,
    ) : Url {
        override fun toString(): String = "$origin$target"

        public companion object {
            /** `Url.Https("https://example.com/wt")`, written in code; throws [InvalidUrl] for a text that is no `https` URL. */
            public operator fun invoke(text: String): Https =
                when (val url = Url(text)) {
                    is Https -> url
                    is Http -> throw InvalidUrl(text, UrlProblem.UnsupportedScheme(Scheme.Http))
                }
        }
    }

    public companion object {
        /** An `http` or `https` URL written in code; throws [InvalidUrl]. */
        public operator fun invoke(text: String): Url =
            when (val parsed = parse(text)) {
                is UrlParse.Parsed -> parsed.url
                is UrlParse.Invalid -> throw InvalidUrl(parsed.text, parsed.problem)
            }

        /** Text a user typed or a file held: never throws. */
        public fun parse(text: String): UrlParse = parseUrl(text)
    }
}

/** What [Url.parse] made of a text. */
@ExperimentalHttpApi
public sealed interface UrlParse {
    /** The text is the URL [url]. */
    public data class Parsed(
        public val url: Url,
    ) : UrlParse

    /** The text is no URL, for [problem]. */
    public data class Invalid(
        public val text: String,
        public val problem: UrlProblem,
    ) : UrlParse
}

/** Why a text is no `http` or `https` URL. */
@ExperimentalHttpApi
public sealed interface UrlProblem {
    /** No `scheme://`. */
    public data object NoScheme : UrlProblem

    /** A scheme that is not `http` or `https`, or the other one of the two where one is required. */
    public data class UnsupportedScheme(
        public val scheme: Scheme,
    ) : UrlProblem

    /** Nothing between `//` and the path. */
    public data object NoAuthority : UrlProblem

    /** `user:password@host`: credentials in a URL are refused. */
    public data object UserInfo : UrlProblem

    /** The host is none. */
    public data class BadHost(
        public val problem: HostProblem,
    ) : UrlProblem

    /** The port is none. */
    public data class BadPort(
        public val problem: PortProblem,
    ) : UrlProblem

    /** The path and query are none. */
    public data object BadTarget : UrlProblem

    /** A URL with a path, query or fragment where only an origin is. */
    public data object NotAnOrigin : UrlProblem
}

/** A URL or origin written in code that is none. */
@ExperimentalHttpApi
public class InvalidUrl(
    public val text: String,
    public val problem: UrlProblem,
) : IllegalArgumentException("not a URL: '$text' ($problem)")

private const val HTTP_SCHEME = "http://"
private const val HTTPS_SCHEME = "https://"

private fun parseUrl(text: String): UrlParse {
    fun invalid(problem: UrlProblem) = UrlParse.Invalid(text, problem)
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
    val rest = text.substring(if (https) HTTPS_SCHEME.length else HTTP_SCHEME.length)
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
            is HostParse.Invalid -> return invalid(UrlProblem.BadHost(parsed.problem))
        }
    val port: Port? =
        if (hostEnd >= authority.length) {
            null
        } else if (authority[hostEnd] != ':') {
            return invalid(UrlProblem.BadHost(HostProblem.Forbidden(hostEnd)))
        } else {
            when (val parsed = Port.parse(authority.substring(hostEnd + 1))) {
                is PortParse.Parsed -> parsed.port
                is PortParse.Invalid -> return invalid(UrlProblem.BadPort(parsed.problem))
            }
        }
    val afterAuthority = rest.substring(authorityEnd)
    val withoutFragment = afterAuthority.substringBefore('#')
    val targetText = if (withoutFragment.isEmpty() || withoutFragment.startsWith('?')) "/$withoutFragment" else withoutFragment
    val target = runCatching { RequestTarget(targetText) }.getOrNull() ?: return invalid(UrlProblem.BadTarget)
    return UrlParse.Parsed(
        if (https) {
            Url.Https(if (port == null) Origin.Https(host) else Origin.Https(host, port), target)
        } else {
            Url.Http(if (port == null) Origin.Http(host) else Origin.Http(host, port), target)
        },
    )
}
