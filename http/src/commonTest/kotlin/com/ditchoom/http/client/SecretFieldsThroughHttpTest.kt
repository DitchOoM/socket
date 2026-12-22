@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldNotHideable
import com.ditchoom.http.Method
import com.ditchoom.http.Scheme
import com.ditchoom.http.SecretFields
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.assertNoSecretsRecorded
import com.ditchoom.sansio.testkit.play
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** `withReplay` alone hides an app's credentials, over both versions, and the fields the app names once with it. */
class SecretFieldsThroughHttpTest {
    private val memory = BufferFactory.managed()
    private val secrets = listOf("Bearer eyJhbGciOi.abc", "sid=31d4d96e407aad42", "key-9f8e7d6c")
    private val others = secrets.map { it.reversed() }

    /** Two calls with the same credentials on one connection; [serve] answers one. */
    private fun recorded(
        s: List<String>,
        url: String,
        protocol: Protocol,
        server: (ClientRig) -> ((Int) -> Unit),
    ): Recorder<FromStart> {
        val recorder = Recorder(4.MiB, WhenFull.Stop)
        val fields = SecretFields.Default.with(FieldName("X-Api-Key"))
        val rig = ClientRig(memory = memory, settings = { it.withReplay(recorder, SentBytes.Keep, fields) })
        val answers = ArrayList<HttpResult<String>>()
        var serve: (Int) -> Unit = { }
        for (n in 0..1) {
            CoroutineScope(Dispatchers.Unconfined).launch {
                answers +=
                    rig.http.send(
                        HttpRequest
                            .of(Method.Get, url)
                            .withField(FieldName("authorization"), s[0])
                            .withField(FieldName("cookie"), s[1])
                            .withField(FieldName("x-api-key"), s[2]),
                        Bodies.Text,
                    )
            }
            if (n == 0) serve = server(rig)
            serve(n)
        }
        assertEquals(listOf("ok", "ok"), answers.map { it.success() })
        val played = play(recorder.recording(), protocol)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(2, played.calls.size)
        played.close()
        return recorder
    }

    @Test
    fun overHttp11() =
        assertNoSecretsRecorded("http1-client/1", secrets, others) { s ->
            recorded(s, "$PLAIN/x", Http1Protocol(memory)) { rig ->
                val link = rig.link(PLAIN);
                { _ -> link.feed("HTTP/1.1 200 OK\r\nset-cookie: ${s[1]}\r\ncontent-length: 2\r\n\r\nok") }
            }
        }

    @Test
    fun overHttp2() =
        assertNoSecretsRecorded("http2-client/1", secrets, others) { s ->
            recorded(s, "$A/x", Http2Protocol(memory, scheme = Scheme.Https)) { rig ->
                val peer = rig.peer(A);
                { n ->
                    peer.head(2 * n + 1, fields = arrayOf("set-cookie" to s[1]))
                    peer.data(2 * n + 1, "ok", end = true)
                }
            }
        }

    @Test
    fun aFieldTheConnectionReadsCannotBeHidden() {
        for (name in listOf("Host", "content-length", "Transfer-Encoding", "connection")) {
            assertFailsWith<FieldNotHideable> { SecretFields.Default.with(FieldName(name)) }
        }
    }
}
