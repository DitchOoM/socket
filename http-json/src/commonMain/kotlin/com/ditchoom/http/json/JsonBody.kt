package com.ditchoom.http.json

// (CI affected-modules probe: a comment-only change in one leaf module.)

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.kotlinxio.asRawSource
import com.ditchoom.buffer.kotlinxio.copyToPlatformBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.BodyDecoder
import com.ditchoom.http.client.BodyEncoder
import kotlinx.io.Buffer
import kotlinx.io.buffered
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.io.decodeFromSource
import kotlinx.serialization.json.io.encodeToSink

/**
 * JSON bodies through kotlinx-serialization's kotlinx-io bridge: the content is read through a source over the
 * connection's bytes and written into a kotlinx-io buffer, one copy each way. A generated client builds one decoder and
 * one encoder per type when its proxy is built, from the `json` its entry function takes.
 */
@ExperimentalHttpApi
@OptIn(ExperimentalSerializationApi::class)
public object JsonBody {
    /** The `Content-Type` an encoder writes. */
    public const val CONTENT_TYPE: String = "application/json"

    /** Decodes a [T] with [json] and [deserializer]. */
    public fun <T : Any> decoder(
        json: Json,
        deserializer: DeserializationStrategy<T>,
    ): BodyDecoder<T> = BodyDecoder { content, _ -> json.decodeFromSource(deserializer, content.asRawSource().buffered()) }

    /** Encodes a [T] with [json] and [serializer], as `application/json`. */
    public fun <T> encoder(
        json: Json,
        serializer: SerializationStrategy<T>,
    ): BodyEncoder<T> = JsonEncoder(json, serializer)

    private class JsonEncoder<T>(
        private val json: Json,
        private val serializer: SerializationStrategy<T>,
    ) : BodyEncoder<T> {
        override val contentType: String get() = CONTENT_TYPE

        override fun encode(
            value: T,
            buffers: BufferFactory,
        ): ReadBuffer {
            val sink = Buffer()
            json.encodeToSink(serializer, value, sink)
            return sink.copyToPlatformBuffer(buffers)
        }

        override fun toString(): String = "JsonBody.encoder(${serializer.descriptor.serialName})"
    }
}
