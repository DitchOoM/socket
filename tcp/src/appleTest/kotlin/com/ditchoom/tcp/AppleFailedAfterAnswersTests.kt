package com.ditchoom.tcp

import com.ditchoom.tcp.nwhelpers.ConnectionSecurityPlain
import com.ditchoom.tcp.nwhelpers.nw_helper_create_tcp_connection
import com.ditchoom.tcp.nwhelpers.nw_helper_force_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_final
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSNumber
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import kotlin.concurrent.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Once both directions have ended, Network.framework answers the final send as sent and then reports the connection as `failed` with
 * ENETDOWN: that is how every orderly end looks, not a loss. On a queue that runs its blocks side by side the report can overtake the
 * answer, and `closeWrite` then answered a FIN that was sent as `Lost`.
 */
@OptIn(ExperimentalForeignApi::class)
class AppleFailedAfterAnswersTests {
    /**
     * The order is forced: the answer stays on the connection's queue until the report is seen, or for [HOLD_NANOS]. A report that waits
     * for the answers before it can only be seen after; the bound can hide the fault, never make one up.
     */
    @Test
    fun aFailureIsReportedOnlyAfterTheAnswersBeforeItAreOver() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val listener = PlatformTcpListener.allocate()
            val accepted = listener.bindLoopback()
            val seen = AtomicReference(emptyList<String>())

            fun saw(what: String) {
                while (true) {
                    val before = seen.value
                    if (seen.compareAndSet(before, before + what)) return
                }
            }
            val ready = CompletableDeferred<Unit>()
            val failed = CompletableDeferred<Unit>()
            val answered = CompletableDeferred<Unit>()
            val failureSeen = dispatch_semaphore_create(0)
            val conn =
                nw_helper_create_tcp_connection(
                    host = "127.0.0.1",
                    port = listener.port().number.toUShort(),
                    server_name = "127.0.0.1",
                    security = ConnectionSecurityPlain,
                    anchor_certificates = null,
                    system_too = false,
                    keeps_sessions = false,
                    timeout_seconds = 0,
                    keep_alive = NSNumber(bool = false),
                    alpn = null,
                    identity = null,
                    min_minor = 2,
                    required_interface_type = 0,
                    judge = { _, _, _, _ -> },
                )
            try {
                nw_helper_set_state_handler(conn) { state, _, _, _, _ ->
                    if (state == READY) ready.complete(Unit)
                    if (state == FAILED) {
                        saw("failed")
                        dispatch_semaphore_signal(failureSeen)
                        failed.complete(Unit)
                    }
                }
                nw_helper_start(conn)
                val peer = accepted.first()
                withTimeout(10.seconds) { ready.await() }
                peer.closeWrite().fold({ }, { error("the peer could not end its direction: $it") })
                nw_helper_send_tcp_final(conn) { domain, code, _ ->
                    dispatch_semaphore_wait(failureSeen, dispatch_time(DISPATCH_TIME_NOW, HOLD_NANOS))
                    saw("answered $domain/$code")
                    answered.complete(Unit)
                }
                withTimeout(20.seconds) {
                    answered.await()
                    failed.await()
                }
                assertEquals(listOf("answered 0/0", "failed"), seen.value)
                peer.close()
            } finally {
                nw_helper_force_cancel(conn)
                listener.close()
            }
        }

    private companion object {
        const val READY = 3
        const val FAILED = 4
        const val HOLD_NANOS = 500_000_000L
    }
}
