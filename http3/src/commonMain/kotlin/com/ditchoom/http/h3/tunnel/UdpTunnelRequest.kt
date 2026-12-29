package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Fields

/**
 * Where a UDP proxy is asked for a tunnel: the URI template it is configured by (RFC 9298 section 2), as `https://` [authority] and [path].
 *
 * ```
 * UdpProxyTemplate("https://proxy.example/.well-known/masque/udp/{target_host}/{target_port}/")
 * UdpProxyTemplate.wellKnown(Authority("proxy.example"))   // the same
 * ```
 */
@ExperimentalHttpApi
@Value
public class UdpProxyTemplate(
    /** The proxy's host and port, sent as `:authority`. */
    public val authority: Authority,
    public val path: UdpProxyPath,
) {
    override fun toString(): String = "$SCHEME$authority$path"

    public companion object {
        private const val SCHEME = "https://"

        /** The template of a proxy of which only [authority] is known. */
        public fun wellKnown(authority: Authority): UdpProxyTemplate = UdpProxyTemplate(authority, UdpProxyPath.WellKnown)

        /** A template written in code; throws [InvalidUdpProxyTemplate] for text that is none. */
        public operator fun invoke(text: String): UdpProxyTemplate =
            when (val parsed = parse(text)) {
                is UdpProxyTemplateParse.Parsed -> parsed.template
                is UdpProxyTemplateParse.Invalid -> throw InvalidUdpProxyTemplate(parsed.text, parsed.problem)
            }

        /** Text a user typed or a file held: never throws. */
        public fun parse(text: String): UdpProxyTemplateParse {
            if (!text.startsWith(SCHEME, ignoreCase = true)) return UdpProxyTemplateParse.Invalid(text, UdpProxyTemplateProblem.NotHttps)
            val pathAt = text.indexOf('/', SCHEME.length)
            if (pathAt < 0) return UdpProxyTemplateParse.Invalid(text, UdpProxyTemplateProblem.NoPath)
            val authority =
                try {
                    Authority(text.substring(SCHEME.length, pathAt))
                } catch (_: InvalidSyntax) {
                    return UdpProxyTemplateParse.Invalid(text, UdpProxyTemplateProblem.BadAuthority)
                }
            return when (val path = UdpProxyPath.parse(text.substring(pathAt))) {
                is UdpProxyPathParse.Parsed -> UdpProxyTemplateParse.Parsed(UdpProxyTemplate(authority, path.path))
                is UdpProxyPathParse.Invalid -> UdpProxyTemplateParse.Invalid(text, path.problem.movedBy(pathAt))
            }
        }
    }
}

/** This problem of a path, in the text the path begins [by] characters into. */
private fun UdpProxyTemplateProblem.movedBy(by: Int): UdpProxyTemplateProblem =
    when (this) {
        is UdpProxyTemplateProblem.Forbidden -> UdpProxyTemplateProblem.Forbidden(at + by)
        is UdpProxyTemplateProblem.BadExpression -> UdpProxyTemplateProblem.BadExpression(at + by)
        is UdpProxyTemplateProblem.OperatorNotAllowed -> UdpProxyTemplateProblem.OperatorNotAllowed(at + by)
        UdpProxyTemplateProblem.NotHttps, UdpProxyTemplateProblem.BadAuthority, UdpProxyTemplateProblem.NoPath,
        is UdpProxyTemplateProblem.VariableNotOnce,
        -> this
    }

/** What [UdpProxyTemplate.parse] made of a text. */
@ExperimentalHttpApi
public sealed interface UdpProxyTemplateParse {
    /** The text is the template [template]. */
    @Value
    public class Parsed(
        public val template: UdpProxyTemplate,
    ) : UdpProxyTemplateParse

    /** The text is no template of a UDP proxy, for [problem]. */
    @Value
    public class Invalid(
        public val text: String,
        public val problem: UdpProxyTemplateProblem,
    ) : UdpProxyTemplateParse
}

/** A client's ask for one UDP tunnel (RFC 9298 section 3): the proxy, the [target] it is to send to, and how the ask is made. */
@ExperimentalHttpApi
public class UdpTunnelRequest private constructor(
    /** The proxy, at the other end of the HTTP/3 connection. */
    public val proxy: UdpProxyTemplate,
    /** Who the datagrams are for. The proxy resolves a name, so its address is never known here. */
    public val target: Dial.HostPort,
    /** Extra request fields, such as an `authorization` the proxy asks for. */
    public val fields: Fields,
    /** How long the proxy's answer may take once the request was sent: past it the tunnel is not opened. 15 seconds by default. */
    public val answerWait: Deadline,
    /** The datagrams the tunnel holds unread: past it the oldest is dropped and counted. */
    public val queue: DatagramQueueBound,
) {
    public constructor(proxy: UdpProxyTemplate, target: Dial.HostPort) :
        this(proxy, target, Fields.Empty, Deadline.Within(PROTOCOL_WAIT), DatagramQueueBound.Default)

    /** This ask with [fields] beside its own. */
    public fun withFields(fields: Fields): UdpTunnelRequest = UdpTunnelRequest(proxy, target, fields, answerWait, queue)

    /** This ask waiting [wait] for its answer. */
    public fun withAnswerWait(wait: Deadline): UdpTunnelRequest = UdpTunnelRequest(proxy, target, fields, wait, queue)

    /** This ask for a tunnel that holds [queue] datagrams unread. */
    public fun withQueue(queue: DatagramQueueBound): UdpTunnelRequest = UdpTunnelRequest(proxy, target, fields, answerWait, queue)

    override fun toString(): String = "UdpTunnelRequest($target by $proxy)"
}
