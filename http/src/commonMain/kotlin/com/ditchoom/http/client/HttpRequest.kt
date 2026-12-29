package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Redirects
import com.ditchoom.http.Url
import com.ditchoom.http.UrlParse
import com.ditchoom.http.Versions
import com.ditchoom.http.checkField
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FieldsWriter
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Step

/** What a request says of a setting: nothing (the client's holds), or its own. */
internal sealed interface Said<out T> {
    object Nothing : Said<kotlin.Nothing>

    class Own<out T>(
        val value: T,
    ) : Said<T>
}

internal fun <T> Said<T>.or(clients: T): T =
    when (this) {
        Said.Nothing -> clients
        is Said.Own -> value
    }

/** How much a call read by a block keeps of the content of an answer that is no 2xx. */
internal sealed interface RefusalKept {
    /** Its start, as [HttpSettings.evidence] says. */
    object Start : RefusalKept

    /** All of it, up to [HttpSettings.maxContentBytes]. */
    object Whole : RefusalKept
}

/** What a request asks beyond its method and URL. */
internal class Asked(
    val names: Array<FieldName>,
    val values: Array<String>,
    val content: HttpContent,
    val redirects: Said<Redirects>,
    val versions: Said<Versions>,
    val silence: Said<Silence> = Said.Nothing,
    val resend: Said<Resend> = Said.Nothing,
    val refusals: RefusalKept = RefusalKept.Start,
    val steps: List<Step<FieldsWriter>> = emptyList(),
) {
    fun with(
        names: Array<FieldName> = this.names,
        values: Array<String> = this.values,
        content: HttpContent = this.content,
        redirects: Said<Redirects> = this.redirects,
        versions: Said<Versions> = this.versions,
        silence: Said<Silence> = this.silence,
        resend: Said<Resend> = this.resend,
        refusals: RefusalKept = this.refusals,
        steps: List<Step<FieldsWriter>> = this.steps,
    ): Asked = Asked(names, values, content, redirects, versions, silence, resend, refusals, steps)

    companion object {
        val Nothing = Asked(emptyArray(), emptyArray(), HttpContent.None, Said.Nothing, Said.Nothing)

        fun content(content: HttpContent): Asked = if (content === HttpContent.None) Nothing else Nothing.with(content = content)
    }
}

/**
 * One request: a value, built once and sent as often as you like (one whose content is [HttpContent.Streamed] writes it again each time).
 * For what the verbs do not cover: other fields, streamed content, its own redirects or silence limit.
 *
 * ```kotlin given="http: HttpClient"
 * val note =
 *     HttpRequest
 *         .of(Method.Put, "https://files.example.com/notes/42")
 *         .withField(FieldNames.AcceptLanguage, "de")
 *         .withContent(HttpContent.of(Bodies.PlainText, "remember the milk"))
 * println(http.send(note, Bodies.Text))
 * ```
 */
@ExperimentalHttpApi
public class HttpRequest private constructor(
    public val method: Method,
    /**
     * Where it goes, or why the text it was made from is no URL: then sending it is `NotSent(BadUrl)`. A [UrlParse] and not a [Url], because a
     * request made from a text that is none has no URL to give, and says so instead of throwing where it is built.
     */
    public val url: UrlParse,
    internal val asked: Asked,
) {
    /**
     * This request with the field [name]: [value] added: a header, in the words most libraries use; RFC 9110 calls it a field.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [name] is not a token or [value] not a field value.
     * @throws FieldReserved when [name] is one the connection writes itself, `Content-Type`, which the content says, or `Upgrade`: a call is
     * a request and its answer, a connection that changes its protocol is opened by that protocol's module.
     */
    public fun withField(
        name: FieldName,
        value: String,
    ): HttpRequest {
        checkNotReserved(name)
        for (own in arrayOf(
            FieldNames.ContentType,
            FieldNames.Upgrade,
        )) {
            if (name.text.equals(own.text, ignoreCase = true)) throw FieldReserved(name)
        }
        checkField(name, value)
        return HttpRequest(method, url, asked.with(names = asked.names + name, values = asked.values + value))
    }

    /** This request with [content] as its body (RFC 9110 calls the body of a message its content). */
    public fun withContent(content: HttpContent): HttpRequest = HttpRequest(method, url, asked.with(content = content))

    /** This request following redirects as [redirects] says, whatever its client's settings. */
    public fun withRedirects(redirects: Redirects): HttpRequest = HttpRequest(method, url, asked.with(redirects = Said.Own(redirects)))

    /**
     * This request on [versions], whatever its client's settings. For another client's API put over this one, whose own client names the protocols of
     * each call: an app sets the versions of its client, [HttpSettings.withVersions].
     */
    @InternalHttpApi
    public fun withVersions(versions: Versions): HttpRequest = HttpRequest(method, url, asked.with(versions = Said.Own(versions)))

    /** This request ending after [silence] without progress, whatever its client's settings; [Silence.Off] for none. */
    public fun withSilence(silence: Silence): HttpRequest = HttpRequest(method, url, asked.with(silence = Said.Own(silence)))

    /** This request sent again by the client only as [resend] says, whatever its settings. For another client's API put over this one. */
    @InternalHttpApi
    public fun withResend(resend: Resend): HttpRequest = HttpRequest(method, url, asked.with(resend = Said.Own(resend)))

    /**
     * This request keeping an answer that is no 2xx whole, up to [HttpSettings.maxContentBytes] in place of the start that [HttpSettings.evidence]
     * keeps. For another client's API put over this one, whose callers read every answer.
     */
    @InternalHttpApi
    public fun withWholeRefusals(): HttpRequest = HttpRequest(method, url, asked.with(refusals = RefusalKept.Whole))

    /** This request with the fields [step] adds after its own, as [HttpOrigin.step] adds them: octets, and a `Content-Type` without content. */
    @InternalHttpApi
    public fun withStep(step: Step<FieldsWriter>): HttpRequest = HttpRequest(method, url, asked.with(steps = asked.steps + step))

    // The method alone: a URL may hold a token.
    override fun toString(): String = "HttpRequest($method, fields=${asked.names.size}, ${asked.content})"

    public companion object {
        public fun of(
            method: Method,
            url: Url,
        ): HttpRequest = HttpRequest(method, UrlParse.Parsed(url), Asked.Nothing)

        /** A request to the URL [url] is the text of; for a text that is none, sending it is `NotSent(BadUrl)` and never throws. */
        public fun of(
            method: Method,
            url: String,
        ): HttpRequest = HttpRequest(method, Url.parse(url), Asked.Nothing)
    }
}

/** The routes of the methods everybody uses, made once. */
internal object Routes {
    private val known = Method.Registered.map { it.token to Route(it, safetyOf(it)) }.toTypedArray()

    fun of(method: Method): Route {
        for ((token, route) in known) if (token == method.token) return route
        return Route(method, safetyOf(method))
    }

    private fun safetyOf(method: Method): ReplaySafety = if (method.isIdempotent) ReplaySafety.Safe else ReplaySafety.Unsafe
}
