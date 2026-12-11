package com.ditchoom.http.h1

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Seeded mutations of a corpus of heads and chunked bodies. Every input must end in an outcome (no exception), the same
 * outcome whether it arrives whole or byte by byte, and every request it accepts must write back and read back the same.
 */
class FuzzTest {
    private val corpus =
        listOf(
            "GET /where?q=now HTTP/1.1\r\nHost: www.example.org\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: h\r\nContent-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive, close\r\n\r\n",
            "CONNECT a.example:443 HTTP/1.1\r\nHost: a.example:443\r\n\r\n",
            "OPTIONS * HTTP/1.0\r\nX: \"q,\\\"d\"\r\n\r\n",
        ).map(::bytes)

    private val responses =
        listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 5\r\n\r\n",
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n",
            "HTTP/1.0 204\r\nTransfer-Encoding: chunked\r\n\r\n",
        ).map(::bytes)

    private val bodies = listOf("4\r\nWiki\r\n5;a=\"b\"\r\npedia\r\n0\r\nX: 1\r\n\r\n").map(::bytes)

    private val specials = bytes("\r\n :;,\"\\\t\u0000\u007Fÿ0aZ%")

    private fun mutate(
        seed: ByteArray,
        random: Random,
    ): ByteArray {
        var data = seed
        repeat(1 + random.nextInt(4)) {
            val at = random.nextInt(data.size + 1)
            data =
                when (random.nextInt(4)) {
                    0 ->
                        if (data.isEmpty()) {
                            data
                        } else {
                            data.copyOf().also {
                                it[minOf(at, it.size - 1)] =
                                    specials[random.nextInt(specials.size)]
                            }
                        }
                    1 -> data.copyOfRange(0, at) + specials[random.nextInt(specials.size)] + data.copyOfRange(at, data.size)
                    2 -> if (at < data.size) data.copyOfRange(0, at) + data.copyOfRange(at + 1, data.size) else data
                    else ->
                        data.copyOfRange(0, at) + data.copyOfRange(random.nextInt(data.size), data.size).copyOf(minOf(12, data.size)) +
                            data.copyOfRange(at, data.size)
                }
        }
        return data
    }

    @Test
    fun mutatedRequestsAreDecidedTheSameWholeOrByteByByteAndRoundTrip() {
        val random = Random(9112)
        val factory = BufferFactory.managed()
        var accepted = 0
        repeat(ROUNDS) {
            val data = mutate(corpus[random.nextInt(corpus.size)], random)
            val whole = feedRequest(data, intArrayOf())
            assertEquals(
                whole,
                feedRequest(data, IntArray(maxOf(0, data.size - 1)) { it + 1 }).removeSuffix(" @cut"),
                data.decodeToString(),
            )
            if (whole.startsWith("REQ")) {
                accepted++
                val head = RequestParser(HeadLimits.Default).parse(offer(data), { error("more") }, { it.toHead(factory) }, { error("$it") })
                val out = factory.allocate((H1Writer.size(head)).bytes)
                H1Writer.write(head, out)
                out.resetForRead()
                val again = ByteArray(out.remaining()) { out.readByte() }
                assertEquals(
                    whole.substringBefore(" bytes="),
                    feedRequest(again, intArrayOf()).substringBefore(" bytes="),
                    data.decodeToString(),
                )
            }
        }
        check(accepted > ROUNDS / 20) { "only $accepted of $ROUNDS mutated requests were valid: the corpus no longer exercises acceptance" }
    }

    @Test
    fun mutatedResponsesAndBodiesAreDecidedTheSameWholeOrByteByByte() {
        val random = Random(7230)
        repeat(ROUNDS) {
            val response = mutate(responses[random.nextInt(responses.size)], random)
            val method = if (random.nextBoolean()) Method.Get else Method.Head
            assertEquals(
                feedResponse(response, intArrayOf(), method),
                feedResponse(
                    response,
                    IntArray(maxOf(0, response.size - 1)) {
                        it + 1
                    },
                    method,
                ).removeSuffix(" @cut"),
            )
            val body = mutate(bodies[random.nextInt(bodies.size)], random)
            assertEquals(feedChunked(body, intArrayOf()), feedChunked(body, IntArray(maxOf(0, body.size - 1)) { it + 1 }))
        }
    }

    private companion object {
        const val ROUNDS = 3_000
    }
}
