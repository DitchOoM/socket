package com.ditchoom.http.json

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.toReadBuffer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class JsonBodyTest {
    @Serializable
    class User(
        val id: Long,
        val name: String,
    )

    @Test
    fun encodesAndDecodesThroughTheBridge() {
        val encoded = JsonBody.encoder(Json, User.serializer()).encode(User(7, "ada ü"), BufferFactory.managed())
        assertEquals("""{"id":7,"name":"ada ü"}""", encoded.slice().readString(encoded.remaining()))
        val user = JsonBody.decoder(Json, User.serializer()).decode(encoded, BufferFactory.managed())
        assertEquals(7, user.id)
        assertEquals("ada ü", user.name)
    }

    @Test
    fun decodesOnlyPositionToLimit() {
        val text = "xx{\"id\":1,\"name\":\"a\"}yy".toReadBuffer()
        text.position(2)
        text.setLimit(text.limit() - 2)
        assertEquals(1, JsonBody.decoder(Json, User.serializer()).decode(text, BufferFactory.managed()).id)
    }
}
