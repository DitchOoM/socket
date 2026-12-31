@file:OptIn(HttpBindingApi::class, ExperimentalSansIoApi::class, RecordsRealBytes::class)

package com.ditchoom.testsuite.failures

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpBindingApi
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.httpClient
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Wait
import com.ditchoom.sansio.DialAnswered
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import com.ditchoom.tcp.TcpFailure
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.ConnectTiming
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** What everything of ours that reads a failure does with one: [columns] in the order of [NAMES]. */
internal class Answers(
    val columns: List<String>,
) {
    companion object {
        /**
         * What each column is.
         *
         * - kind: what to do about it, and what to say: the app's first question. A changed kind is a changed line in a review;
         * - retry: what trying again promises, as the app reads it;
         * - http: whether the HTTP client's `retry` sends the request again;
         * - dial: whether a dial's `retry` dials again;
         * - race: what an address that failed so means for the other addresses of a host;
         * - plan: the default reconnect plan: `ends`, or the pace (`fast` 250 ms to 30 s, `slow` 250 ms to 10 min, `careful` 1 to 10 min);
         * - half hour: how often a session with the default plan dials in 30 minutes, when every dial fails so;
         * - asked: how often it dials in a minute in which the app asks each second;
         * - link: `retry/http/plan` of a link this ended ([asEnd]);
         * - read back: `same`, or `kind/retry/http/plan/asked/level` of what a recording's file gives back, where that is not the live one's;
         * - level: what the observer hears it at: a session that waits, one that ended, a connect that failed.
         */
        val NAMES = listOf("kind", "retry", "http", "dial", "race", "plan", "half hour", "asked", "link", "read back", "level")
        const val NONE = "-"
    }
}

/** Asks every reader. Virtual time, no network: a session's dials are refused by a scripted transport on a clock the test holds. */
internal class Readers private constructor(
    /** The attempt of the HTTP client's own call. */
    private val http: Attempt<*>,
) {
    fun answersFor(failure: Failure): Answers {
        // What a transport's exception carries: a dial or a link that it ended is a [NotOpened] or an [End], which have rows of their own.
        if (failure is TransportFailure || failure is TcpFailure) {
            val race = if (failure is TransportFailure) "${AttemptVerdict.of(TransportException(failure))}" else Answers.NONE
            return Answers(
                listOf("${failure.kind}", retryOf(failure), Answers.NONE, Answers.NONE, race) +
                    List(Answers.NAMES.size - 5) { Answers.NONE },
            )
        }
        val asLink = failure.asEnd()
        return Answers(
            listOf(
                "${failure.kind}",
                httpRetry(HttpResult.notSent(sent(failure))),
                word(http.repeat(failure)),
                word(dialRepeat(failure)),
                Answers.NONE,
                planFor(failure),
                "${dialsIn(failure, 30.minutes, asking = false)}",
                "${dialsIn(failure, 1.minutes, asking = true)}",
                if (asLink === failure) "same" else short(asLink),
                readBack(failure),
                levels(failure),
            ),
        )
    }

    /** Any failure as a request that was not sent: its own type where it is one, else what an interceptor ended the call with, which has the kind it names. */
    private fun sent(failure: Failure): RequestNotSent = failure as? RequestNotSent ?: RequestNotSent.Intercepted(failure)

    private fun short(failure: Failure): String =
        "${httpRetry(HttpResult.notSent(sent(failure)))}/${word(http.repeat(failure))}/${planFor(failure)}"

    private fun whole(failure: Failure): String =
        "${failure.kind}/${short(failure)}/${dialsIn(failure, 1.minutes, asking = true)}/${levels(failure)}"

    private fun readBack(failure: Failure): String {
        val back = throughAFile(failure)
        val live = whole(failure)
        val read = whole(back)
        return (if (read == live) "same" else read) + (if ("$back" == "$failure") "" else ", printed otherwise")
    }

    private fun word(repeat: Repeat): String = "$repeat".removePrefix("Repeat.")

    private fun levels(failure: Failure): String =
        listOf(SessionState.Waiting(1.minutes, failure), SessionState.Closed(failure))
            .map { made<SessionChanged>(it, Where.Session("s#1")).level }
            .plus(ConnectFailed(failure, Timing, Where.Session("s#1")).level)
            .joinToString("/")

    /** What a session records of a dial that failed with [failure], through a file and back. */
    private fun throughAFile(failure: Failure): Failure {
        val memory = BufferFactory.managed()
        val clock = VirtualClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, memory) }
        Session(NoLink, Limits.Default, Reconnect.Never).startOn(transport)
        transport.refuse(failure)
        val file = recorder.recording().encode(memory, "none", RealBytesOnCi.Allow)
        val read = RecordingFile.read(file, memory) as ReadBack.Replayable
        val end =
            read.recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<DialAnswered>()
                .single()
                .end
        recorder.release()
        read.release()
        return end
    }

    companion object {
        /** The readers, in the calls of clients that belong to [scope]. */
        suspend fun of(scope: CoroutineScope): Readers {
            val owner = ConnectionScope(scope)
            return Readers(attemptOf { owner.httpClient().at(Origin.Https("example.test")).intercept(it) })
        }

        val Timing = ConnectTiming(Instant.fromEpochSeconds(0), Duration.ZERO, emptyList())
        const val SECOND = 1_000_000_000L

        /** No dial of these tests makes a link, so no machine is asked for. */
        object NoLink : MachineFactory {
            override fun machine(
                session: Session,
                link: LinkAttempt,
            ): Machine = error("a link was made")

            override fun verdict(end: Failure): Failure = end
        }

        fun planFor(failure: Failure): String {
            // What a server that is full told is waited for first, and the pace begins after it.
            val told = ((failure.kind as? FailureKind.Busy)?.wait as? Wait.AtLeast)?.time ?: Duration.ZERO

            fun wait(attempt: Int): Long =
                Reconnect.Exponential.decide(failure, attempt, Nanos(0)).fold({ -1L }, { it.raw / 1_000_000 - told.inWholeMilliseconds })
            val after = if (told > Duration.ZERO) " after $told" else ""
            val first = wait(1)
            val last = wait(30)
            return when {
                first == -1L && last == -1L -> "ends"
                first in 125..250 && last in 15_000..30_000 -> "fast$after"
                first in 125..250 && last in 300_000..600_000 -> "slow"
                first in 30_000..60_000 && last in 300_000..600_000 -> "careful"
                else -> error("$failure: a first wait of $first ms and a last of $last ms is no pace the plan has")
            }
        }

        fun dialsIn(
            failure: Failure,
            time: Duration,
            asking: Boolean,
        ): Int {
            val transport = VirtualTransport(VirtualClock())
            val session = Session(NoLink, Limits.Default, Reconnect.Default)
            session.startOn(transport)
            repeat(time.inWholeSeconds.toInt()) {
                while (transport.waiting > 0) transport.refuse(failure)
                if (asking) session.dialNow()
                transport.advance(SECOND)
            }
            return transport.dials
        }

        /** The [Attempt] a call hands its interceptors: it is asked about failures, and the call itself is never made. */
        suspend fun attemptOf(intercepted: (Interceptor) -> com.ditchoom.http.client.HttpOrigin): Attempt<*> {
            var seen: Attempt<*>? = null
            val takes =
                object : Interceptor {
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> {
                        seen = attempt
                        return CallResult.failed(
                            com.ditchoom.outcome.End
                                .Lost(LossKind.Other),
                        )
                    }
                }
            intercepted(takes).call(Route(Method.Get, ReplaySafety.Safe)) { path("/") }.read(Bodies.Text).fold({}, {})
            return checkNotNull(seen) { "the interceptor was not asked" }
        }

        /** `:socket`'s own rule for a dial, which only its interceptors see. */
        fun dialRepeat(failure: Failure): Repeat {
            val rule = Class.forName("com.ditchoom.transport.InterceptionKt").declaredMethods.single { it.name.startsWith("dialRepeat") }
            val id = rule.invoke(null, failure) as Int
            return listOf(Repeat.Never, Repeat.WhenSafe, Repeat.Always).single { it.id == id }
        }

        inline fun <reified T : Any> made(vararg parts: Any): T =
            T::class.java.constructors
                .single {
                    it.parameterCount == parts.size
                }.newInstance(*parts) as T
    }
}
