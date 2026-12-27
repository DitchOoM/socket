package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.RetryPolicy
import com.ditchoom.sansio.call.retry
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Which failures a client's `retry` sends again, for a call that is replay-safe (GET) and one that is not (POST): how
 * many attempts a policy of three makes. Every row is what 5.0 before outcome did, recorded by this test on that tree.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RetryTableTest {
    @OptIn(ProtocolAuthor::class)
    private object Unreachable : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    @OptIn(ProtocolAuthor::class)
    private object Untrusted : Failure {
        override val kind: FailureKind get() = FailureKind.declined
    }

    @OptIn(InternalSocketApi::class)
    private fun refusedBy(alert: TlsAlert): Failure =
        com.ditchoom.transport.Unreachable(
            TlsFault.RefusedByPeer(alert, TlsIoPhase.Handshake),
            Dialed.Target(Dial("example.test", 443)),
        )

    private class Row(
        val name: String,
        val safe: Int,
        val unsafe: Int,
        val origin: () -> Origin = { Origin() },
        val play: suspend (Origin) -> Unit,
    )

    private fun dial(
        name: String,
        safe: Int,
        unsafe: Int,
        why: Failure,
    ) = Row(name, safe, unsafe) { it.net.refuse(why) }

    private fun answer(
        name: String,
        safe: Int,
        unsafe: Int,
        text: String,
    ) = Row(name, safe, unsafe) { it.open().feed(text) }

    private val rows =
        listOf(
            dial("dial refused", 3, 1, Unreachable),
            dial("certificate not trusted", 1, 1, Untrusted),
            // A peer's alert is judged by its number, the same one table whichever transport met it: refused for good is one try, may pass is retried.
            dial("peer sent unknown_ca", 1, 1, refusedBy(TlsAlert.UnknownCa)),
            dial("peer sent certificate_required", 1, 1, refusedBy(TlsAlert.CertificateRequired)),
            dial("peer sent handshake_failure", 1, 1, refusedBy(TlsAlert.HandshakeFailure)),
            dial("peer sent internal_error", 3, 1, refusedBy(TlsAlert.InternalError)),
            dial("link reset before the request", 3, 3, End.PeerReset(EndCode.None)),
            Row("link lost before the head", 3, 1) { it.open().lose() },
            Row("link finished before the head", 3, 1) { it.open().finish() },
            Row("link lost in the content", 3, 1) {
                val link = it.open()
                link.feed("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\n12345")
                link.lose()
            },
            answer("not HTTP", 3, 1, "SSH-2.0-OpenSSH_9.9\r\n\r\n"),
            answer("503", 3, 1, "HTTP/1.1 503 Service Unavailable\r\nconnection: close\r\ncontent-length: 0\r\n\r\n"),
            answer("429", 3, 1, "HTTP/1.1 429 Too Many Requests\r\nconnection: close\r\ncontent-length: 0\r\n\r\n"),
            answer("404", 1, 1, "HTTP/1.1 404 Not Found\r\nconnection: close\r\ncontent-length: 0\r\n\r\n"),
            answer("500", 1, 1, "HTTP/1.1 500 Internal Server Error\r\nconnection: close\r\ncontent-length: 0\r\n\r\n"),
            Row("content too large", 1, 1, {
                Origin(maxContentBytes = 8)
            }) { it.open().feed("HTTP/1.1 200 OK\r\nconnection: close\r\ncontent-length: 9\r\n\r\n123456789") },
            Row("client closed in the call", 1, 1) {
                it.open()
                it.http.endNow()
            },
            Row(LENT, 3, 1, { Origin(1, Deadline.Within(1.seconds)) }) {},
        )

    /** Counts the attempts under the retry. */
    private class Counting : Interceptor {
        var attempts = 0

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempts++
            return attempt.run()
        }
    }

    private suspend fun TestScope.attempts(
        row: Row,
        route: Route,
    ): Int {
        val o = row.origin()
        if (row.name == LENT) {
            backgroundScope.launch { o.get("/held") }
            runCurrent()
            o.open()
        }
        val counting = Counting()
        val http = o.http.intercept(counting).intercept(retry(RetryPolicy.Default.withJitter(0.0), o.clock))
        val call =
            async {
                val ex = http.begin(route)
                ex.path("/a")
                BuiltRequest(ex).read(Bodies.Text)
            }
        repeat(8) {
            runCurrent()
            if (!call.isCompleted && o.net.waiting > 0) row.play(o)
            runCurrent()
            advanceTimeBy(2.seconds)
            o.clock.advance(1.seconds.inWholeNanoseconds)
        }
        runCurrent()
        check(call.isCompleted) { "${row.name}: the call never ended" }
        return counting.attempts
    }

    @Test
    fun everyFailureIsRetriedAsBefore() =
        runTest {
            val wrong =
                rows.mapNotNull { row ->
                    val was = row.safe to row.unsafe
                    val now = attempts(row, Origin.GET) to attempts(row, Origin.POST)
                    if (now == was) null else "${row.name}: $was, now $now"
                }
            assertEquals(emptyList(), wrong)
        }

    private companion object {
        /** The row whose one connection another call holds. */
        const val LENT = "every connection lent"
    }
}
