@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import platform.Network.nw_connection_cancel
import platform.Network.nw_connection_create
import platform.Network.nw_connection_receive
import platform.Network.nw_connection_send
import platform.Network.nw_connection_set_queue
import platform.Network.nw_connection_set_state_changed_handler
import platform.Network.nw_connection_start
import platform.Network.nw_connection_state_cancelled
import platform.Network.nw_connection_state_failed
import platform.Network.nw_connection_state_ready
import platform.Network.nw_connection_state_waiting
import platform.Network.nw_content_context_create
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_parameters_create_secure_tcp
import platform.Network.nw_tls_copy_sec_protocol_options
import platform.Security.sec_protocol_options_set_verify_block
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_data_apply
import platform.darwin.dispatch_data_create
import platform.darwin.dispatch_get_global_queue
import platform.posix.memcpy
import kotlin.time.Duration.Companion.seconds

/**
 * One TLS connection to [port] as an app makes it with Network.framework itself, taking any certificate; answers what the server saw.
 * It names no privacy context, so Network.framework uses the process's.
 */
internal suspend fun handshakeOfTheApp(port: Int): HandshakeSeen {
    val queue = dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u)
    val parameters =
        nw_parameters_create_secure_tcp(
            { tls ->
                sec_protocol_options_set_verify_block(nw_tls_copy_sec_protocol_options(tls), { _, _, complete -> complete!!(true) }, queue)
            },
            { _ -> },
        )
    val connection = nw_connection_create(nw_endpoint_create_host("127.0.0.1", "$port"), parameters)
    nw_connection_set_queue(connection, queue)
    val ready = CompletableDeferred<Unit>()
    nw_connection_set_state_changed_handler(connection) { state, _ ->
        when (state) {
            nw_connection_state_ready -> ready.complete(Unit)
            nw_connection_state_waiting, nw_connection_state_failed, nw_connection_state_cancelled ->
                ready.completeExceptionally(IllegalStateException("the app's own connection came to state $state"))
            else -> Unit
        }
    }
    nw_connection_start(connection)
    try {
        withTimeout(10.seconds) { ready.await() }
        val hi = "hi".encodeToByteArray().usePinned { dispatch_data_create(it.addressOf(0), 2.convert(), queue, null) }
        nw_connection_send(connection, hi, nw_content_context_create("hi"), true) { }
        val answer = CompletableDeferred<String>()
        nw_connection_receive(connection, 1u, 64u) { content, _, _, _ ->
            val text = StringBuilder()
            if (content != null) {
                dispatch_data_apply(content) { _, _, bytes, size ->
                    val part = ByteArray(size.toInt())
                    part.usePinned { memcpy(it.addressOf(0), bytes, size) }
                    text.append(part.decodeToString())
                    true
                }
            }
            answer.complete(text.toString())
        }
        return HandshakeSeen.valueOf(withTimeout(10.seconds) { answer.await() })
    } finally {
        nw_connection_cancel(connection)
    }
}
