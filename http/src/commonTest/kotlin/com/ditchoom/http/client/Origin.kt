package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.Dispatchers
import kotlin.test.assertTrue

/**
 * One scripted origin: an [Http] over a [VirtualTransport] on a [VirtualClock], its connections pumped inline on the
 * test's thread. Each dial waits for [open]; the test plays the server on the link it answers.
 */
internal class Origin(
    maxConnections: Int = 6,
    wait: WritePolicy = WritePolicy.UntilClosed,
    pause: (Int) -> Unit = Pool.NoPause,
) {
    val clock = VirtualClock()
    val net = VirtualTransport(clock)
    val http =
        httpForTest(
            net,
            Authority("example.test"),
            BufferFactory.managed(),
            HttpSettings.Default
                .withDispatcher(Dispatchers.Unconfined)
                .withPool(PoolLimits.Default.withMaxConnections(maxConnections).withWait(wait)),
            pause,
        )
    val pool: Pool get() = http.core.pool

    fun open(): MachineHarness = net.open()

    suspend fun get(path: String): HttpResult<String> {
        val ex = http.begin(GET)
        ex.path(path)
        return ex.receive(Bodies.Text)
    }

    suspend fun post(
        path: String,
        text: String,
        idempotencyKey: String = "",
    ): HttpResult<String> {
        val ex = http.begin(POST)
        ex.path(path)
        if (idempotencyKey.isNotEmpty()) ex.header(com.ditchoom.sansio.FieldName("idempotency-key"), idempotencyKey)
        ex.body(Bodies.PlainText, text)
        return ex.receive(Bodies.Text)
    }

    companion object {
        val GET = Route(Method.Get, ReplaySafety.Safe)
        val POST = Route(Method.Post, ReplaySafety.Unsafe)

        fun ok(
            body: String,
            vararg fields: String,
        ): String = "HTTP/1.1 200 OK\r\ncontent-length: ${body.length}\r\n" + fields.joinToString("") { "$it\r\n" } + "\r\n" + body
    }
}

/** The request line of what [this] link was sent since the last take. */
internal fun MachineHarness.requestLine(): String {
    val text = written()
    assertTrue(text.isNotEmpty(), "nothing was sent on this link")
    return text.substringBefore("\r\n")
}
