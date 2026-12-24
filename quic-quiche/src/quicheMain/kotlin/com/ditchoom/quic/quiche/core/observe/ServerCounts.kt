package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Counter
import com.ditchoom.quic.AcceptRefusal
import com.ditchoom.quic.AcceptRefused
import com.ditchoom.quic.AddressProof
import com.ditchoom.quic.AddressProven
import com.ditchoom.quic.BusyChange
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.Dropped
import com.ditchoom.quic.EndedConnectionLetGo
import com.ditchoom.quic.ServerBusy
import com.ditchoom.quic.ServerReceivePaused
import com.ditchoom.quic.StatelessAnswer
import com.ditchoom.quic.StatelessReplied
import com.ditchoom.quic.quiche.PathKey
import kotlin.time.Duration

/** What a server did with the datagrams that reached it: its loop counts, any thread reads. */
internal class ServerCounts(
    /** What the server tells its observer: nothing, unless the server was started under a watch. */
    private val facts: ServerFacts = ServerFacts.Off,
) {
    private val routedCount = Counter()
    private val acceptedCount = Counter()
    private val left = Counter()
    private val unknown = Counter()
    private val admission = Counter()
    private val backlogFull = Counter()
    private val held = Counter()
    private val token = Counter()
    private val proven = Counter()
    private val newTokens = Counter()
    private val runt = Counter()
    private val replies = Counter()
    private val retries = Counter()
    private val negotiations = Counter()
    private val resets = Counter()
    private val refusals = Counter()
    private val lateRefusals = Counter()
    private val unkept = Counter()
    private val recvInfos = Counter()
    private val unsettled = Counter()
    private val unsent = Counter()
    private val opened = Counter()
    private val retired = Counter()
    private val refused = Counter()
    private val acceptRefused = Counter()
    private val busyBegins = Counter()
    private val busyEnds = Counter()
    private val shareRefusals = Counter()

    /** Datagrams handed to a connection. */
    val routed: Long get() = routedCount.value()

    val accepted: Long get() = acceptedCount.value()

    /**
     * Connections a copy of a client's first Initial started and the client then left, as it had taken a Retry: each is one of
     * [accepted], and ended when the client came with the Retry's token.
     */
    val leftForRetry: Long get() = left.value()

    /** Datagrams that named no connection and were not an Initial able to start one. */
    val droppedUnknown: Long get() = unknown.value()

    /** Initials dropped because the bound of handshakes in progress was reached. */
    val droppedAdmission: Long get() = admission.value()

    /** Initials that arrived with the backlog full and were dropped. */
    val droppedBacklog: Long get() = backlogFull.value()

    /** Initials held in the backlog until a pass started their handshake. */
    val backlogged: Long get() = held.value()

    /** Initials dropped for carrying a token that is malformed, forged or expired. */
    val droppedToken: Long get() = token.value()

    /** Connections whose client proved its address with a NEW_TOKEN token, so no Retry and no amplification limit. */
    val tokensProven: Long get() = proven.value()

    /** NEW_TOKEN tokens queued, one per accepted connection when the server issues them. */
    val newTokensQueued: Long get() = newTokens.value()

    /** Initials smaller than 1200 bytes, which RFC 9000 section 14.1 says to discard. */
    val droppedRunt: Long get() = runt.value()

    /** Initials quiche refused to start a connection from: its accept answered NULL, so the client's handshake never gets a reply. */
    val quicheRefusals: Long get() = acceptRefused.value()

    val retriesSent: Long get() = retries.value()

    /** Times the server became busy with handshakes (a Retry is owed to a new Initial without a valid token from then on). */
    val busyBegan: Long get() = busyBegins.value()

    /** Times it stopped being busy. */
    val busyEnded: Long get() = busyEnds.value()

    /** Initials refused because their address already held its share of the unfinished handshakes while the server was busy. */
    val refusedByShare: Long get() = shareRefusals.value()

    val versionNegotiationsSent: Long get() = negotiations.value()

    /** Stateless resets sent, each for a short-header datagram whose id no connection held. */
    val resetsSent: Long get() = resets.value()

    /** Initials answered with CONNECTION_REFUSED because the line of connections waiting for an accept was full. */
    val refusalsSent: Long get() = refusals.value()

    /** Connections closed with CONNECTION_REFUSED because the line filled while they shook hands. */
    val refusedAtLine: Long get() = lateRefusals.value()

    /** Connections that ended before an accept took them and were let go with what they had received, as such ones held as much as they may. */
    val endedNotKept: Long get() = unkept.value()

    /** `recv_info` structures built: one per accepted connection, never per datagram. */
    val recvInfosBuilt: Long get() = recvInfos.value()

    /** Sockets the listener opened beside itself, retired, and was refused (by the platform or its bounds). */
    val socketsOpened: Long get() = opened.value()

    val socketsRetired: Long get() = retired.value()

    val socketsRefused: Long get() = refused.value()

    fun socketOpened() = opened.increment()

    fun socketRetired() = retired.increment()

    fun socketRefused() = refused.increment()

    fun routedOne() = routedCount.increment()

    fun acceptedOne() = acceptedCount.increment()

    fun leftForRetry() = left.increment()

    fun unknownDropped(why: DropReason = DropReason.UnknownConnection) {
        unknown.increment()
        dropped(why)
    }

    /** Tells a drop of a datagram the server made without a connection, when its watch takes it. */
    private fun dropped(why: DropReason) = facts.leveled(why.level) { at -> Dropped(at, why, null, null) }

    /** Tells a drop of a datagram that came from [from]. */
    private fun droppedFrom(
        why: DropReason,
        from: PathKey,
    ) = facts.leveled(why.level) { at -> Dropped(at, why, null, from.label()) }

    /** An accept that failed before quiche was asked: counted as an unknown datagram, told with its reason. */
    fun acceptRefused(
        why: AcceptRefusal,
        from: PathKey,
    ) {
        unknown.increment()
        facts.told { at -> AcceptRefused(at, why, from.label()) }
    }

    fun quicheRefused(from: PathKey) {
        acceptRefused.increment()
        facts.told { at -> AcceptRefused(at, AcceptRefusal.QuicheDeclined, from.label()) }
    }

    /** Reading the socket failed [failures] times in a row with an error that has no name: it is read again after [pause]. */
    fun receiveRests(
        pause: Duration,
        failures: Int,
    ) = facts.warning { at -> ServerReceivePaused(at, pause, failures) }

    fun admissionDropped() {
        admission.increment()
        dropped(DropReason.AdmissionBoundReached)
    }

    fun backlogDropped() {
        backlogFull.increment()
        dropped(DropReason.BacklogFull)
    }

    fun backlogHeld() = held.increment()

    fun tokenDropped(from: PathKey) {
        token.increment()
        droppedFrom(DropReason.BadToken, from)
    }

    /** A Retry token the server minted came back valid: the address is proved, and no further round trip is owed. */
    fun tokenRedeemed(from: PathKey) {
        facts.debug { at -> AddressProven(at, AddressProof.RetryToken, from.label()) }
    }

    fun tokenProven(from: PathKey) {
        proven.increment()
        facts.debug { at -> AddressProven(at, AddressProof.NewToken, from.label()) }
    }

    fun newTokenQueued() = newTokens.increment()

    fun runtDropped() {
        runt.increment()
        dropped(DropReason.UnderMinimumInitial)
    }

    /** Stateless answers (Retry, version negotiation, reset) not sent because the pass's send batch was full. */
    val repliesDropped: Long get() = replies.value()

    fun replyDropped() {
        replies.increment()
        dropped(DropReason.ReplyUnsendable)
    }

    fun busyBegan(load: Long) {
        busyBegins.increment()
        facts.warning { at -> ServerBusy(at, BusyChange.Began, load) }
    }

    fun busyEnded(load: Long) {
        busyEnds.increment()
        facts.info { at -> ServerBusy(at, BusyChange.Ended, load) }
    }

    fun shareRefused(from: PathKey) {
        shareRefusals.increment()
        droppedFrom(DropReason.AddressShareReached, from)
    }

    fun retrySent(from: PathKey) {
        retries.increment()
        facts.info { at -> StatelessReplied(at, StatelessAnswer.Retry, from.label()) }
    }

    fun negotiationSent(from: PathKey) {
        negotiations.increment()
        facts.info { at -> StatelessReplied(at, StatelessAnswer.VersionNegotiation, from.label()) }
    }

    fun resetSent(from: PathKey) {
        resets.increment()
        facts.info { at -> StatelessReplied(at, StatelessAnswer.StatelessReset, from.label()) }
    }

    fun refusalSent(from: PathKey) {
        refusals.increment()
        facts.info { at -> StatelessReplied(at, StatelessAnswer.ConnectionRefused, from.label()) }
    }

    fun lineRefused() = lateRefusals.increment()

    /** Any thread: an ended connection was let go with [bytes] nobody read. */
    fun endedUnkept(bytes: Long) {
        unkept.increment()
        facts.warningElsewhere { at -> EndedConnectionLetGo(at, bytes.bytes) }
    }

    fun recvInfoBuilt() = recvInfos.increment()

    /** Connections a server stopped at its drain bound with their CONNECTION_CLOSE not out. */
    val closesUnsettled: Long get() = unsettled.value()

    fun closeUnsettled() = unsettled.increment()

    /** Datagrams a server stopped at its drain bound with, as its socket took nothing: answers, and connections' last ones. */
    val datagramsUnsent: Long get() = unsent.value()

    fun unsent(datagrams: Int) = unsent.add(datagrams)
}
