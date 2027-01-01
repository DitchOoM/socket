@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h1.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** The HTTP/1.1 server with a client that is not this library's: curl, where the machine has one. */
class Http1ServerCurlTest {
    private fun curl(vararg args: String): String {
        val process = ProcessBuilder("curl", "-sS", "-i", "--max-time", "20", *args).redirectErrorStream(true).start()
        process.outputStream.close()
        val text = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroy()
        return text
    }

    private fun found(): Boolean =
        try {
            curl("--version").startsWith("curl")
        } catch (_: java.io.IOException) {
            false
        }

    private suspend fun ServerExchange.answer(): Responded {
        var octets = 0
        request.body
            .readEach {
                octets += remaining
                skip()
            }.let { }
        return respond(Status.Ok, Fields.Empty) { write { writeText("${request.head.method.token} $octets") }.fold({}, { fail("$it") }) }
    }

    @Test
    fun curlIsServed() =
        runBlocking {
            assumeTrue("curl is not on the path", found())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
            val listener =
                owner
                    .bindTcp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext, config = TransportConfig.Default)
                    .fold({ it }, { fail("bind failed: $it") })
            val members = owner.group(TransportConfig.Default)
            CoroutineScope(Dispatchers.Default).launch {
                listener.serve {
                    members
                        .serveHttp1(
                            transport(TransportConfig.Default),
                            Http1ServedOptions(H1ServerSettings.Default, HttpServerOptions.Default, Dispatchers.Default),
                        ) {
                            answer()
                        }.let { }
                }
            }
            val at = "http://127.0.0.1:${listener.port.number}"
            try {
                val chunked = "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n"
                assertEquals(chunked + "GET 0", curl("$at/"))
                // How many connections curl made for each request: its words for a kept one differ from version to version.
                assertEquals(
                    "${chunked}GET 0<1>${chunked}GET 0<0>",
                    curl("-w", "<%{num_connects}>", "$at/a", "$at/b"),
                    "the second request goes on the first one's connection",
                )
                assertEquals("HTTP/1.1 200 OK\r\n\r\n", curl("-I", "$at/"))
                // Over a megabyte curl asks first, and says that it waits for the 100.
                val file =
                    kotlin.io.path
                        .createTempFile("curl-upload")
                        .toFile()
                try {
                    file.writeBytes(ByteArray(3_000_000))
                    assertEquals(
                        "HTTP/1.1 100 Continue\r\n\r\n${chunked}POST 3000000",
                        curl("--data-binary", "@${file.path}", "-H", "Expect: 100-continue", "$at/"),
                    )
                    assertEquals(
                        chunked + "PUT 3000000",
                        curl("-T", file.path, "-H", "Transfer-Encoding: chunked", "-H", "Expect:", "$at/"),
                    )
                } finally {
                    file.delete()
                }
                assertEquals("HTTP/1.0 200 OK\r\nconnection: close\r\n\r\nGET 0", curl("--http1.0", "$at/"))
            } finally {
                owner.shutdown().let { }
            }
        }
}
