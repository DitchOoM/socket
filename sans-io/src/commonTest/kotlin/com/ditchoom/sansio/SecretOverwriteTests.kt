package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class SecretOverwriteTests {
    private val memory = BufferFactory.managed()

    private fun of(text: String): PlatformBuffer {
        val b = memory.allocate((text.length * 3).bytes)
        b.writeText(text)
        b.resetForRead()
        return b
    }

    private fun text(b: PlatformBuffer): String = b.readText(b.remaining())

    @Test
    fun aSecretInEveryFormIsOverwrittenWithTheSameLength() {
        val secret = "tok3n-Zk3PqW9x"
        val login = Base64.encode("user:$secret".encodeToByteArray())
        val spaced = "pa ss&word1"
        val percent = "q=pa%20ss%26word1&r=2"
        for ((input, gone) in listOf("x=$secret&y=1" to secret, "Basic $login" to secret, percent to "pa%20ss%26word1")) {
            val out = Secrets.of(secret, spaced).overwriteIn(of(input), memory)
            val result = text(out.content)
            assertEquals(input.length, result.length, "the length is kept: $input")
            assertTrue(out.changed > 0, input)
            assertTrue(gone !in result, result)
            assertTrue(input.length > 0 && result != input)
        }
    }

    @Test
    fun contentWithoutTheSecretIsACopyThatChangedNothing() {
        val source = of("hello world")
        val out = Secrets.of("tok3n-Zk3PqW9x").overwriteIn(source, memory)
        assertEquals(0, out.changed)
        assertEquals("hello world", text(out.content))
        assertEquals(11, source.remaining(), "the source is not consumed")
    }

    @Test
    fun noSecretsChangeNothingAndEmptyContentIsFine() {
        assertEquals("abc", text(Secrets.None.overwriteIn(of("abc"), memory).content))
        assertEquals(0, Secrets.of("secret").overwriteIn(of(""), memory).changed)
    }
}
