package com.ditchoom.http.h1

import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.requestHead
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Seeded mutations of responses against the client connection, on every platform: each must end in a typed outcome (no
 * exception), keep no slice past the end, and give the same outcome fed whole, cut at a random offset, and one byte at
 * a time. The coverage-guided counterpart is the jvmTest `H1ClientFuzzer` (`./gradlew :http1:http1ClientFuzz`).
 */
class ClientFuzzTest {
    private val requests =
        listOf(
            ClientCase("get", requestHead(Method.Get, "/", "Host" to "h"), ""),
            ClientCase("head", requestHead(Method.Head, "/", "Host" to "h"), ""),
            ClientCase("post", requestHead(Method.Post, "/", "Host" to "h"), "", content = listOf("ab", "c")),
            ClientCase("upgrade", requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket"), "", upgrade = true),
        )

    private val responses =
        listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: X\r\n\r\n4;a=\"b\"\r\nWiki\r\n5\r\npedia\r\n0\r\nX: 9\r\n\r\n",
            "HTTP/1.1 103 Early Hints\r\nLink: </s>\r\n\r\nHTTP/1.1 204 No Content\r\n\r\n",
            "HTTP/1.0 200 OK\r\nConnection: keep-alive\r\n\r\nuntil close",
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\nframe",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nok",
        )

    private val specials = "\r\n :;,\"\\\t\u0000\u007Fÿ0aZ%-"

    private fun mutate(
        seed: String,
        random: Random,
    ): String {
        val data = StringBuilder(seed)
        repeat(1 + random.nextInt(4)) {
            val at = random.nextInt(data.length + 1)
            when (random.nextInt(4)) {
                0 -> if (data.isNotEmpty()) data[minOf(at, data.length - 1)] = specials[random.nextInt(specials.length)]
                1 -> data.insert(at, specials[random.nextInt(specials.length)])
                2 -> if (at < data.length) data.deleteAt(at)
                else -> {
                    val from = random.nextInt(data.length)
                    data.insert(at, data.substring(from, minOf(data.length, from + 12)))
                }
            }
        }
        return data.toString()
    }

    @Test
    fun mutatedResponsesEndTypedAndTheSameWhereverTheyAreCut() {
        val random = Random(9112_07)
        var finished = 0
        repeat(ROUNDS) {
            val template = requests[random.nextInt(requests.size)]
            val response = mutate(responses[random.nextInt(responses.size)], random)
            if (response.isEmpty()) return@repeat
            val case = ClientCase(template.name, template.request, response, template.content, template.settings, template.upgrade)
            val size = response.length
            val whole = runCase(case, intArrayOf(size))
            val k = 1 + random.nextInt(size)
            if (k < size) assertEquals(whole, runCase(case, intArrayOf(k, size)), "cut at $k: $response")
            assertEquals(whole, runCase(case, IntArray(size) { it + 1 }), "byte by byte: $response")
            if (whole.contains("exchange PeerFinished")) finished++
        }
        check(finished > ROUNDS / 10) { "only $finished of $ROUNDS mutated exchanges finished: the corpus no longer exercises acceptance" }
    }

    private companion object {
        const val ROUNDS = 600
    }
}
