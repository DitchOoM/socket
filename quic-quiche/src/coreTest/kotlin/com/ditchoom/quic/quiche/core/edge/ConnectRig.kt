@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.describe
import com.ditchoom.quic.quiche.HandshakeBudget
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.describe
import com.ditchoom.quic.quiche.replay.conditions.ReplayClient
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.tls.PeerCertificateChain
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.io.loop.Nanos as LoopNanos

/** What a connect came to, as the virtual connect tests compare it. */
internal const val RETURNED = "returned"
internal const val FAILED = "failed:"
internal const val REFUSED = "refused:"

/** A connect after its connection started, exactly as `coreConnect` makes it: [ServerCheck.connected]; [outcome] once done. */
internal class Connect {
    var outcome = ""

    fun done() = outcome.isNotEmpty()
}

/** The client's check, as `coreConnect` builds it from the connection's parts. */
internal fun ReplayClient.check(): ServerCheck = ServerCheck(connection, parts.conn, parts.chain)

/** The pair's time as the clocks a connect is given: its bounds pass when the test moves the pair on, and at no other time. */
internal fun VirtualPair.clocks(): Clocks = feedTimer.clocks()

/** This timer's time as clocks; the calendar is the machine's. */
internal fun PairTimer.clocks(): Clocks =
    Clocks(
        object : Clock {
            override fun now(): Nanos = Nanos(this@clocks.now().value)

            override suspend fun sleepUntil(time: Nanos) = this@clocks.until(LoopNanos(time.raw))
        },
        Clocks.System.wall,
    )

/** Launches [client]'s connect with [options] (their resumption, against the client's offer), on the pair's scope. */
internal fun CoroutineScope.connectOf(
    client: ReplayClient,
    options: QuicClientOptions,
): Connect {
    val connect = Connect()
    launch {
        connect.outcome =
            try {
                val budget = HandshakeBudget(10.seconds, Until.after(10.seconds, HandClock().clocks()))
                client.check().connected(options.resumption, client.offer, "localhost", options, budget)
                RETURNED
            } catch (failed: QuicCloseException) {
                when (val end = failed.end) {
                    is QuicConnectionEnd.Refused.Certificate.Theirs -> "$REFUSED ${end.refusal}"
                    else -> "$FAILED ${end.describe()} ${failed.circumstance}"
                }
            }
    }
    return connect
}

/**
 * One verifier to the library, whatever it answers: a ticket is offered under the verifiers it was won under, and a test of what a later answer
 * does to a resumed connection needs one that changed its mind.
 */
internal class ChangingVerifier(
    private val answer: ServerCertVerifier,
) : ServerCertVerifier by answer {
    override fun equals(other: Any?): Boolean = other is ChangingVerifier

    override fun hashCode(): Int = 1
}

/** A verifier that answers [verdict] and records what it was handed. */
internal class RecordingVerifier(
    private val verdict: ServerCertVerdict,
) : ServerCertVerifier {
    var calls = 0
        private set
    var leafBytes = 0
        private set

    override suspend fun verify(chain: PeerCertificateChain): ServerCertVerdict {
        calls++
        leafBytes = chain.leaf.remaining()
        return verdict
    }
}
