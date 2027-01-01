package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.SystemTrust
import com.ditchoom.quic.quiche.clientJudgeThreads
import com.ditchoom.quic.quiche.core.conn.AckRule
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.systemTrust
import com.ditchoom.sansio.Watch
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Whether the server makes a client prove it owns its address before the server spends state on it. */
internal sealed interface AddressValidation {
    /** Accepts the first Initial it sees. */
    data object Off : AddressValidation

    /**
     * Accepts the first Initial it sees while few handshakes are unfinished, and answers one without a valid token with a
     * Retry once the server is busy (RFC 9000 sections 8.1.2 and 21.3), so a made-up address never holds a slot: busy
     * begins at a quarter of [AdmissionBounds.inProgress] (handshakes begun and held) and ends below an eighth of it.
     * From three quarters of the bound on, a validated address that already holds an eighth of the slots with unfinished
     * handshakes is refused more, so a quarter of the slots always stays for others; below that one address may use every
     * slot nobody else needs. Many honest clients can sit behind one address (a carrier's NAT, a company, a layer-4 load
     * balancer that hides its clients behind its own address), which is why the share is kept only under that pressure and
     * Retry, not the share, keeps made-up addresses out. The token is good for [lifetime].
     */
    class WhenBusy(
        val lifetime: Duration = 10.seconds,
    ) : AddressValidation

    /** Answers a first Initial with a Retry carrying a stateless token that is good for [lifetime]. */
    class Retry(
        val lifetime: Duration = 10.seconds,
    ) : AddressValidation
}

/**
 * Whether the server hands each client a NEW_TOKEN token (RFC 9000 §8.1.3) for its next connection. A client that
 * presents a valid one skips the Retry round trip and lifts the 3x anti-amplification limit from its first flight.
 */
internal sealed interface FutureTokens {
    data object NotIssued : FutureTokens

    /** One token per connection, good for [lifetime] from the client's IP address. */
    class Issued(
        val lifetime: Duration = 24.hours,
    ) : FutureTokens
}

/**
 * How many handshakes the server runs at once. Every Initial that would start one waits in a backlog that is admitted
 * in chunks between socket reads, at most [perPass] in one pass; one over [inProgress], or one that finds the backlog
 * full, is dropped and its client retransmits.
 */
internal class AdmissionBounds(
    /** Handshakes started in one pass of the loop. */
    val perPass: Int,
    /** Handshakes begun and not yet complete, in total. */
    val inProgress: Int,
    /**
     * Initials the server holds, so a small kernel receive buffer never has to: 1,500-byte slots, packed
     * [InitialBacklog.SLOTS_PER_CHUNK] to a 128 KiB chunk. The server starts with one chunk and takes more only while
     * Initials wait past it, keeping the most a wave needed: the default reaches 6 MiB of native memory at most.
     */
    val backlog: Int = DEFAULT_BACKLOG,
) {
    companion object {
        const val DEFAULT_BACKLOG = 4_096
        val Default = AdmissionBounds(perPass = 64, inProgress = 1024)
    }
}

/** What a server is configured with besides its certificate and transport options. */
internal class ServerConfig(
    val addressValidation: AddressValidation = AddressValidation.WhenBusy(),
    val futureTokens: FutureTokens = FutureTokens.NotIssued,
    /** The secret each connection id's stateless reset token is derived from. */
    val statelessReset: ResetKey = ResetKey.PerServer,
    val admission: AdmissionBounds = AdmissionBounds.Default,
    /** Each accepted connection's flight recording: small by default, a server holds many. */
    val flight: FlightSize = FlightSize(records = 256),
    /** The payload arena every connection's flight recording on the server's loop shares. */
    val flightArenaBytes: Int = LoopMemory.ARENA_BYTES,
    /** When each accepted connection writes the ACK it owes. */
    val ack: AckRule = AckRule.UntilPassEnds,
    /** A handler step that holds a thread of the server's pool longer than this is reported, and only reported. */
    val handlerStallBound: Duration = HandlerPool.DEFAULT_STALL_BOUND,
    /** Which threads run the handlers of the server's connections. */
    val handlers: HandlerChoice = HandlerChoice.Auto,
    /** The clocks every accepted connection's ages, traces and notes read: the process's unless a simulation drives its own. */
    val clocks: Clocks,
    /** Who the server's connections and the server itself tell their facts to: nobody unless an observer asked. */
    val observe: Watch = Watch.Off,
    /**
     * What the connections that wait for an accept may hold together of what they received, the open and the ended ones: from there on no new
     * client is let in, and a connection that ends is let go when the ended ones alone hold as much. An ended connection takes 17 KB beside that
     * (measured, JVM), so 1,024 of them take as much for themselves as they may hold.
     */
    val waitingRoom: ByteCount = 16.MiB,
    /** The platform's trust, which judges a client's chain after the handshake where it hands out no roots: the process's unless a test brings its own. */
    val system: SystemTrust = systemTrust,
    /** Where a judge of a client's chain runs: off the server's loop, since a judge may block. A test brings a dispatcher it drives. */
    val judges: CoroutineDispatcher = clientJudgeThreads,
)
