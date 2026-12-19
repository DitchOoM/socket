@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.io.DescriptorLimits
import com.ditchoom.io.DescriptorRaise
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.Tcp
import com.ditchoom.transport.tls.Tls
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Makes the facts a connect and a link's end tell, as one layer's own: a fact belongs to the layer of the connection it is
 * about, so the layer [com.ditchoom.tcp.Tcp] shows a TCP connection's connect and end and never a QUIC one's. [OfTcp] is the one here; a layer above
 * (QUIC) gives the connect its own, whose facts are its layer's sealed type and still [ConnectStep], [ConnectSummary] and
 * [EndSummary], so an app that matches those takes every layer at once.
 */
@InternalSocketApi
interface LinkFacts {
    fun phaseStarted(
        phase: PhaseKind,
        startedAt: Instant,
        at: Where,
    ): Fact

    fun phaseEnded(
        phase: ConnectPhase,
        at: Where,
    ): Fact

    /** The connect completed: a layer whose connect has a summary of its own (QUIC's, with its handshake) never calls it. */
    fun connected(
        timing: ConnectTiming,
        tls: Tls,
        at: Where,
    ): Fact

    fun failed(
        failure: Failure,
        timing: ConnectTiming,
        at: Where,
    ): Fact

    fun ended(
        end: End,
        totals: LinkTotals,
        lifetime: Duration,
        at: Where,
    ): Fact

    fun stillWaiting(
        what: WaitKind,
        after: Duration,
        at: Where,
    ): Fact

    /** A server bound with the process's descriptor limit low: told once per bind, about the server's layer. */
    fun descriptorLimitLow(
        limits: DescriptorLimits,
        raise: DescriptorRaise,
        threshold: Long,
        at: Where,
    ): Fact

    /** TCP's and TLS's: [Tcp] shows them. */
    object OfTcp : LinkFacts {
        override fun phaseStarted(
            phase: PhaseKind,
            startedAt: Instant,
            at: Where,
        ): Fact = PhaseStarted(phase, startedAt, at)

        override fun phaseEnded(
            phase: ConnectPhase,
            at: Where,
        ): Fact = PhaseEnded(phase, at)

        override fun connected(
            timing: ConnectTiming,
            tls: Tls,
            at: Where,
        ): Fact = Connected(timing, tls, at)

        override fun failed(
            failure: Failure,
            timing: ConnectTiming,
            at: Where,
        ): Fact = ConnectFailed(failure, timing, at)

        override fun ended(
            end: End,
            totals: LinkTotals,
            lifetime: Duration,
            at: Where,
        ): Fact = Ended(end, totals, lifetime, at)

        override fun stillWaiting(
            what: WaitKind,
            after: Duration,
            at: Where,
        ): Fact = StillWaiting(what, after, at)

        override fun descriptorLimitLow(
            limits: DescriptorLimits,
            raise: DescriptorRaise,
            threshold: Long,
            at: Where,
        ): Fact = DescriptorLimitLow(limits, raise, threshold, at)
    }
}
