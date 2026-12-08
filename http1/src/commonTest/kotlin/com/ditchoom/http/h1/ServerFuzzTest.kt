package com.ditchoom.http.h1

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Seeded mutations of request streams against the server connection, on every platform: each must end in a typed
 * outcome (no exception), keep no slice past the end, and give the same outcome fed whole, cut at a random offset, and
 * one byte at a time (the interim 100 aside, see [withoutContinue]). The coverage-guided counterpart is the jvmTest `H1ServerFuzzer` (`./gradlew :http1:http1ServerFuzz`).
 */
class ServerFuzzTest {
    private val streams =
        listOf(
            "GET / HTTP/1.1\r\nHost: h\r\n\r\nGET /2 HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: h\r\nContent-Length: 5\r\n\r\nhello",
            "PUT / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\n4;a=\"b\"\r\nWiki\r\n0\r\nX: 9\r\n\r\n",
            "POST / HTTP/1.0\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nokHEAD / HTTP/1.0\r\n\r\n",
            "GET /ws HTTP/1.1\r\nHost: h\r\nUpgrade: websocket\r\nConnection: upgrade\r\n\r\nframe",
            "CONNECT h:443 HTTP/1.1\r\nHost: h:443\r\n\r\n",
            "\r\nOPTIONS * HTTP/1.1\r\nHost: h\r\n\r\n",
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
    fun mutatedRequestStreamsEndTypedAndTheSameWhereverTheyAreCut() {
        val random = Random(9112_09)
        var answered = 0
        repeat(ROUNDS) {
            val stream = mutate(streams[random.nextInt(streams.size)], random)
            if (stream.isEmpty()) return@repeat
            val answer = fuzzAnswer(random.nextInt(FUZZ_ANSWERS))
            val size = stream.length
            val whole = withoutContinue(runServerCase(stream, intArrayOf(size), fuzzSettings, answer))
            val k = 1 + random.nextInt(size)
            if (k <
                size
            ) {
                assertEquals(whole, withoutContinue(runServerCase(stream, intArrayOf(k, size), fuzzSettings, answer)), "cut at $k: $stream")
            }
            assertEquals(
                whole,
                withoutContinue(runServerCase(stream, IntArray(size) { it + 1 }, fuzzSettings, answer)),
                "byte by byte: $stream",
            )
            if (whole.contains("Failure/End/ByUs/WeFinished;")) answered++
        }
        check(
            answered > ROUNDS / 10,
        ) { "only $answered of $ROUNDS mutated streams were answered: the corpus no longer exercises acceptance" }
    }

    private companion object {
        const val ROUNDS = 600
    }
}
