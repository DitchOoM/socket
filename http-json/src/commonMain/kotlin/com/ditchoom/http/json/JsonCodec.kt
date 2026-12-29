@file:MustUseReturnValues

package com.ditchoom.http.json

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.NoCodecFor
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.BodyDecoder
import com.ditchoom.http.client.BodyEncoder
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.CodecHttp
import com.ditchoom.http.client.CodecHttpOrigin
import com.ditchoom.http.client.HttpCodec
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.notSent
import com.ditchoom.http.client.send
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializerOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/** How [JsonCodec] reads and writes one type, or that it cannot. */
@PublishedApi
internal sealed interface JsonOf {
    /** The type has a serializer: its decoder and its encoder, made once. */
    class Known(
        val decoder: BodyDecoder<Any>,
        val encoder: BodyEncoder<Any>,
    ) : JsonOf

    /** The type has none: it is not `@Serializable`, and the codec's [Json] was given no serializer for it. */
    class Unknown(
        val why: NoCodecFor,
    ) : JsonOf
}

/**
 * JSON, chosen once for a client: `net.httpClient().withCodec(JsonCodec(Json))` gives the verbs that take only a type.
 *
 * ```kotlin
 * @Serializable
 * class NewUser(val name: String)
 *
 * @Serializable
 * class User(val id: Long, val name: String)
 *
 * suspend fun users(http: HttpClient) {
 *     val api = http.withCodec(JsonCodec(Json { ignoreUnknownKeys = true }))
 *     val user: HttpResult<User> = api.get("https://api.example.com/users/1")
 *     val made: HttpResult<User> = api.post<NewUser, User>("https://api.example.com/users", NewUser("Ada"))
 *     println("$user $made")
 * }
 * ```
 *
 * One origin with its own credentials has the same verbs: `http.at(origin).step { … }.withCodec(JsonCodec(Json))`.
 *
 * A type's serializer is looked up the first time the type is used and kept. A type that has none is `NotSent(NoCodecFor)`: nothing is sent. The
 * compiler does not see it. Where it must, name the serializer: `http.get(url, JsonBody.decoder(Json, User.serializer()))`.
 *
 * Each verb takes a [CallTracking] that is told what the call does, also when nothing is sent.
 */
@ExperimentalHttpApi
@OptIn(ExperimentalAtomicApi::class)
public class JsonCodec(
    public val json: Json,
) : HttpCodec {
    private val known = AtomicReference<Map<KType, JsonOf>>(emptyMap())

    /** The types looked up so far (tests). */
    internal val lookedUp: Int get() = known.load().size

    @PublishedApi
    internal fun of(type: KType): JsonOf {
        val found = known.load()[type]
        if (found != null) return found
        val made = lookUp(type)
        while (true) {
            val before = known.load()
            if (known.compareAndSet(before, before + (type to made))) return made
        }
    }

    // Asked for by type, not by class: `List<User>` has a serializer of its own. A type parameter without one makes the lookup throw.
    @Suppress("UNCHECKED_CAST") // the serializer of [type] is only used for values of it
    private fun lookUp(type: KType): JsonOf {
        val serializer =
            try {
                json.serializersModule.serializerOrNull(type)
            } catch (_: IllegalArgumentException) {
                null
            }
        if (serializer == null) return JsonOf.Unknown(NoCodecFor(nameOf(type)))
        val any = serializer as KSerializer<Any>
        return JsonOf.Known(JsonBody.decoder(json, any), JsonBody.encoder(json, any))
    }

    // Without kotlin-reflect the JVM's text ends with a remark that it is missing.
    private fun nameOf(type: KType): String = type.toString().substringBefore(" (Kotlin reflection")

    override fun toString(): String = "JsonCodec"
}

/** GET [url], its JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified T : Any> CodecHttp<JsonCodec>.get(
    url: Url,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(HttpRequest.of(Method.Get, url), typeOf<T>(), track)

/** GET the URL [url] is the text of, its JSON as a [T]; a text that is none is `NotSent(BadUrl)`. */
@ExperimentalHttpApi
public suspend inline fun <reified T : Any> CodecHttp<JsonCodec>.get(
    url: String,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(HttpRequest.of(Method.Get, url), typeOf<T>(), track)

/** POST [value] as JSON to [url], the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttp<JsonCodec>.post(
    url: Url,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(HttpRequest.of(Method.Post, url), value, typeOf<B>(), typeOf<T>(), track)

/** POST [value] as JSON to the URL [url] is the text of, the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttp<JsonCodec>.post(
    url: String,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(HttpRequest.of(Method.Post, url), value, typeOf<B>(), typeOf<T>(), track)

/** PUT [value] as JSON to [url], the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttp<JsonCodec>.put(
    url: Url,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(HttpRequest.of(Method.Put, url), value, typeOf<B>(), typeOf<T>(), track)

/** PUT [value] as JSON to the URL [url] is the text of, the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttp<JsonCodec>.put(
    url: String,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(HttpRequest.of(Method.Put, url), value, typeOf<B>(), typeOf<T>(), track)

/** Sends [request], the answer's JSON as a [T]: other methods, fields, redirects. */
@ExperimentalHttpApi
public suspend inline fun <reified T : Any> CodecHttp<JsonCodec>.send(
    request: HttpRequest,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(request, typeOf<T>(), track)

@PublishedApi
@Suppress("UNCHECKED_CAST") // the decoder of [answer] makes a [T], which it is the type of
internal suspend fun <T : Any> CodecHttp<JsonCodec>.call(
    request: HttpRequest,
    answer: KType,
    track: CallTracking,
): HttpResult<T> =
    when (val how = codec.of(answer)) {
        is JsonOf.Known -> client.send(request, how.decoder, track) as HttpResult<T>
        is JsonOf.Unknown -> client.notSent(how.why, track)
    }

@PublishedApi
internal suspend fun <T : Any> CodecHttp<JsonCodec>.call(
    request: HttpRequest,
    value: Any,
    asked: KType,
    answer: KType,
    track: CallTracking,
): HttpResult<T> =
    when (val how = codec.of(asked)) {
        is JsonOf.Known -> call(request.withContent(HttpContent.of(how.encoder, value)), answer, track)
        is JsonOf.Unknown -> client.notSent(how.why, track)
    }

/** GET [target] on this origin, its JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified T : Any> CodecHttpOrigin<JsonCodec>.get(
    target: RequestTarget,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(Method.Get, target, typeOf<T>(), track)

/** DELETE [target] on this origin, the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified T : Any> CodecHttpOrigin<JsonCodec>.delete(
    target: RequestTarget,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(Method.Delete, target, typeOf<T>(), track)

/** POST [value] as JSON to [target] on this origin, the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttpOrigin<JsonCodec>.post(
    target: RequestTarget,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(Method.Post, target, value, typeOf<B>(), typeOf<T>(), track)

/** PUT [value] as JSON to [target] on this origin, the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttpOrigin<JsonCodec>.put(
    target: RequestTarget,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(Method.Put, target, value, typeOf<B>(), typeOf<T>(), track)

/** PATCH [target] on this origin with [value] as JSON, the answer's JSON as a [T]. */
@ExperimentalHttpApi
public suspend inline fun <reified B : Any, reified T : Any> CodecHttpOrigin<JsonCodec>.patch(
    target: RequestTarget,
    value: B,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = call(Method.Patch, target, value, typeOf<B>(), typeOf<T>(), track)

@PublishedApi
internal suspend fun <T : Any> CodecHttpOrigin<JsonCodec>.call(
    method: Method,
    target: RequestTarget,
    answer: KType,
    track: CallTracking,
): HttpResult<T> = call(method, target, HttpContent.None, answer, track)

@PublishedApi
internal suspend fun <T : Any> CodecHttpOrigin<JsonCodec>.call(
    method: Method,
    target: RequestTarget,
    value: Any,
    asked: KType,
    answer: KType,
    track: CallTracking,
): HttpResult<T> =
    when (val how = codec.of(asked)) {
        is JsonOf.Known -> call(method, target, HttpContent.of(how.encoder, value), answer, track)
        is JsonOf.Unknown -> http.notSent(how.why, track)
    }

@Suppress("UNCHECKED_CAST") // the decoder of [answer] makes a [T], which it is the type of
private suspend fun <T : Any> CodecHttpOrigin<JsonCodec>.call(
    method: Method,
    target: RequestTarget,
    content: HttpContent,
    answer: KType,
    track: CallTracking,
): HttpResult<T> =
    when (val how = codec.of(answer)) {
        is JsonOf.Known -> http.send(method, target, content, how.decoder, track) as HttpResult<T>
        is JsonOf.Unknown -> http.notSent(how.why, track)
    }
