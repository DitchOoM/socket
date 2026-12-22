package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.api.HttpResult

/**
 * A client and the codec its caller chose once ([HttpClient.with]): the module of the codec adds the verbs that take only a type, on
 * `CodecHttp` of its own codec and nowhere else, so a call that has no codec does not compile.
 *
 * ```
 * val api = net.httpClient().with(JsonCodec(Json))
 * val user: HttpResult<User> = api.get("https://api.example.com/users/1")
 * ```
 */
@ExperimentalHttpApi
public class CodecHttp<out C : Any>(
    /** The client underneath: its verbs take a decoder, and big answers are read through it. */
    public val client: HttpClient,
    public val codec: C,
) {
    /** One call read by another decoder than the codec's. */
    public suspend fun <T : Any> get(
        url: String,
        decoder: BodyDecoder<T>,
    ): HttpResult<T> = client.get(url, decoder)

    override fun toString(): String = "CodecHttp($codec)"
}
