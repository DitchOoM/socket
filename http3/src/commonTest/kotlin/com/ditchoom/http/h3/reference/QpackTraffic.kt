package com.ditchoom.http.h3.reference

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.QpackHeaderField
import kotlin.random.Random

/** Header sets for QpackReferenceTests: recorded from common clients and servers, and generated from a seed. */
internal class QpackTraffic(
    seed: Int,
) {
    val random = Random(seed)

    fun fields(): List<QpackHeaderField> = if (random.nextInt(3) == 0) recorded[random.nextInt(recorded.size)] else generated()

    private fun generated(): List<QpackHeaderField> = List(random.nextInt(0, 7)) { field() }

    private fun field(): QpackHeaderField =
        when (random.nextInt(8)) {
            0 -> QpackHeaderField(":method", "GET") // static
            1 -> QpackHeaderField("content-type", "application/x-${random.nextInt(3)}") // a static name
            2 -> QpackHeaderField("x-unique-${random.nextInt()}", text(random.nextInt(30)))
            3 -> QpackHeaderField("x-utf8", utf8[random.nextInt(utf8.size)])
            4 -> QpackHeaderField("x-long", text(random.nextInt(300)))
            else -> QpackHeaderField("x-again-${random.nextInt(14)}", "value-${random.nextInt(2)}") // met again, and evicted
        }

    private fun text(length: Int): String = CharArray(length) { ' ' + random.nextInt(95) }.concatToString()

    companion object {
        private val utf8 = listOf("é", "日本語", "naïve café", "😀 and text", "ÿ".repeat(40))

        private fun of(vararg lines: String) =
            lines.map {
                val at = it.indexOf(' ')
                QpackHeaderField(it.substring(0, at), it.substring(at + 1))
            }

        val recorded: List<List<QpackHeaderField>> =
            listOf(
                of(
                    ":method GET",
                    ":scheme https",
                    ":authority www.example.com",
                    ":path /assets/app/main.0f3a9c.js?v=20261108",
                    "user-agent Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
                    "accept */*",
                    "accept-encoding gzip, deflate, br",
                    "accept-language en-US,en;q=0.9",
                    "cookie session=6f1c2a9e4b7d4e0f8a3b5c7d9e1f2a3b; theme=dark",
                    "x-request-id 8d3f0c3e-6a1b-4c55-9f2e-7b8a9c0d1e2f",
                ),
                of(
                    ":method POST",
                    ":scheme https",
                    ":authority api.example.com",
                    ":path /v1/messages",
                    "content-type application/json",
                    "content-length 248",
                    "authorization Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2ln",
                    "user-agent curl/8.9.1",
                    "accept */*",
                ),
                of(
                    ":status 200",
                    "content-type text/html; charset=utf-8",
                    "date Tue, 08 Dec 2026 18:03:08 GMT",
                    "server cloudflare",
                    "cache-control max-age=0, private, must-revalidate",
                    "strict-transport-security max-age=31536000; includeSubDomains; preload",
                    "vary accept-encoding",
                    "x-content-type-options nosniff",
                    "etag W/\"5f3c-18f0a1b2c3d\"",
                    "set-cookie id=a3fWa; Path=/; Secure; HttpOnly; SameSite=Lax",
                ),
                of(":status 304", "etag W/\"5f3c-18f0a1b2c3d\"", "date Tue, 08 Dec 2026 18:03:09 GMT"),
                of(":status 103", "link </style.css>; rel=preload; as=style"),
                of("grpc-status 0", "grpc-message "),
            )
    }
}

/** FNV-1a over everything it is given, to pin bytes by. */
internal class Digest {
    private var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325

    val hex: String get() = hash.toULong().toString(16).padStart(16, '0')

    fun add(bytes: List<Byte>) {
        for (b in bytes) hash = (hash xor (b.toLong() and 0xFF)) * 0x100000001b3L
        hash = (hash xor bytes.size.toLong()) * 0x100000001b3L
    }
}

/** The bytes between the position and the limit, which stay where they are. */
internal fun ReadBuffer.bytes(): List<Byte> = List(remaining()) { get(position() + it) }
