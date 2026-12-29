@file:MustUseReturnValues

package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.HttpResult

/**
 * A codec that adds verbs of its own to a client ([HttpClient.withCodec], [HttpOrigin.withCodec]): `JsonCodec` of `:http-json`, or your own.
 *
 * An app implements this interface (how its own type is read and written), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalHttpApi
public interface HttpCodec

/**
 * A client and the codec its caller chose once ([HttpClient.withCodec]): the module of the codec adds the verbs that take only a type, on
 * `CodecHttp` of its own codec and nowhere else: on a client with no codec chosen they do not compile. Whether the codec can read or write the
 * type itself is found at the call, before anything is sent (`NotSent(NoCodecFor)`).
 *
 * ```kotlin given="http: HttpClient"
 * val api = http.withCodec(JsonCodec(Json))
 * val names: HttpResult<List<String>> = api.get("https://api.example.com/names")
 * println(names)
 * ```
 */
@ExperimentalHttpApi
public class CodecHttp<out C : HttpCodec>(
    /** The client underneath: its verbs take a decoder, and big answers are read through it. */
    public val client: HttpClient,
    public val codec: C,
) {
    /** One call read by another decoder than the codec's. */
    public suspend fun <T : Any> get(
        url: String,
        decoder: BodyDecoder<T>,
        track: CallTracking = CallTracking.Default,
    ): HttpResult<T> = client.get(url, decoder, track)

    override fun toString(): String = "CodecHttp($codec)"
}

/**
 * One origin of a client and the codec its caller chose once ([HttpOrigin.withCodec]): the short verbs of [CodecHttp] for calls that carry the
 * origin's own credentials and interceptors.
 *
 * ```kotlin given="http: HttpClient, token: String"
 * val bank = http.at(Origin.Https("bank.example.com")).step { fields, _ -> fields.add(FieldNames.Authorization, "Bearer $token") }
 * val api = bank.withCodec(JsonCodec(Json))
 * val accounts: HttpResult<List<String>> = api.get(RequestTarget("/accounts"))
 * println(accounts)
 * ```
 */
@ExperimentalHttpApi
public class CodecHttpOrigin<out C : HttpCodec> internal constructor(
    /** The origin underneath: its verbs take a decoder, and big answers are read through it. */
    public val http: HttpOrigin,
    public val codec: C,
) {
    override fun toString(): String = "CodecHttpOrigin($http, $codec)"
}
