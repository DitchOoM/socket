@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ReadBack
import com.ditchoom.tcp.ConnectAnswer
import com.ditchoom.tcp.ConnectionEnd
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.tcp.TcpWire
import com.ditchoom.testkit.net.NetSocket
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

/** Where a recorded read is cut into two, so a parser meets a boundary in the middle of whatever the recording held there. */
@ExperimentalSansIoApi
sealed interface ReadCuts {
    /** The reads come as they were recorded. The default. */
    data object AsRecorded : ReadCuts

    /** One boundary falls at byte [offset] of what the connection received: the recorded read that holds it comes as two. */
    @Value
    class At(
        val offset: Long,
    ) : ReadCuts

    /** Every byte comes as a read of its own: the cut at every byte boundary at once. */
    data object EveryByte : ReadCuts
}

/** What a connection of the file that does not say where it went is served as. */
internal sealed interface TcpOrigin {
    /** Refused by name: the file must say where. The default. */
    data object Refuse : TcpOrigin

    /** Served as [host] on [port]. */
    class At(
        val host: String,
        val port: Int,
    ) : TcpOrigin
}

/**
 * The recorded other end of an app's raw TCP connections ([com.ditchoom.tcp.RecordingNetwork]), for `appReplayTest`: each connection
 * the app makes to a recorded address gets the next recorded connection of that address, played as it was.
 *
 * - A recorded read comes once the app has sent as many bytes on the connection as it had sent before that read, and then the recorded
 *   time since the step before it has passed on the test's virtual clock (so an answer cannot come before its question).
 * - The peer's FIN, reset or lost link is played where the recording ended with one. Our own close is the app's to make again.
 * - [withCutAt] and [withEveryByteCut] play the same bytes cut differently: a parser that depends on where TCP happened to cut the
 *   stream turns red there, while the recording is the same.
 * - An app that never sends what the recording had sent fails the test ([withPatience] says how long, in virtual time), as does one
 *   that connects more often than recorded; recorded connections never made are listed.
 * - Addresses where every recorded dial failed are refused, unreachable or unknown as they were; dials that failed beside ones that
 *   connected are not played.
 *
 * The bytes the app sent are not compared: a replay checks how many, since the recording does not keep them (the layer above, which has
 * them, compares).
 *
 * ```
 * @Test fun theParserFollowsTheRecordedStream() = appReplayTest(file, TcpPeer.Default.withEveryByteCut()) { ... }
 * ```
 */
@ExperimentalSansIoApi
class TcpPeer private constructor(
    private val cuts: ReadCuts,
    private val patience: Duration,
    private val unnamed: TcpOrigin,
) : AppPeer {
    /** This peer cutting the recorded reads as [cuts] says. */
    fun withCuts(cuts: ReadCuts): TcpPeer = TcpPeer(cuts, patience, unnamed)

    /** This peer with one boundary at byte [offset] of what each connection received. */
    fun withCutAt(offset: Long): TcpPeer = withCuts(ReadCuts.At(offset))

    /** This peer giving every byte as a read of its own. */
    fun withEveryByteCut(): TcpPeer = withCuts(ReadCuts.EveryByte)

    /** This peer waiting at most [patience] of virtual time for the app to send what the recording had sent before a read. */
    fun withPatience(patience: Duration): TcpPeer = TcpPeer(cuts, patience, unnamed)

    /** This peer serving a connection whose file does not say where it went as [host] on [port]. */
    fun withOrigin(
        host: String,
        port: Int,
    ): TcpPeer = TcpPeer(cuts, patience, TcpOrigin.At(host, port))

    override fun plays(protocol: String): Boolean = protocol == TcpWire.PROTOCOL

    override fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    ) {
        val recording = file.recorder.recording()
        val byAddress = LinkedHashMap<String, MutableList<List<TcpStep>>>()
        for (i in 0 until file.connections.size) {
            val connection = file.connections[i]
            if (connection.protocol != TcpWire.PROTOCOL) continue
            val address = named(connection.origin)
            byAddress.getOrPut(address) { ArrayList() } += TcpRecordings.stepsOf(recording, connection.session)
        }
        for ((address, scripts) in byAddress) {
            val host = address.substringBeforeLast(':')
            val port = address.substringAfterLast(':').toInt()
            val connected = scripts.filter { answerOf(it) == ConnectAnswer.Connected }
            if (connected.isEmpty()) {
                refuseAs(run, host, port, answerOf(scripts.first()))
            } else {
                serve(run, address, host, port, connected)
            }
        }
    }

    private fun refuseAs(
        run: AppReplay,
        host: String,
        port: Int,
        answer: ConnectAnswer,
    ) {
        run.net.host(host) { }
        when (answer) {
            ConnectAnswer.NoAnswer -> run.net.noAnswer(host)
            ConnectAnswer.UnknownHost -> run.net.unknown(host)
            else -> run.net.refuse(host, port)
        }
    }

    private fun serve(
        run: AppReplay,
        address: String,
        host: String,
        port: Int,
        scripts: List<List<TcpStep>>,
    ) {
        val slots = scripts.indices.map { run.ledger.expect("tcp $address connection ${it + 1}") }
        val taken = MutableStateFlow(0)
        run.net.host(host) {
            launch {
                val _ =
                    run.net.bindTcp(BindTo.anyAddress(Port(port)), ServerTls.Plaintext, config = run.config) {
                        serve {
                            val number = taken.value + 1
                            taken.value = number
                            if (number > scripts.size) {
                                run.ledger.unknown(
                                    AppProblem.UnknownCall(
                                        asked = "connection $number to $address",
                                        number = run.ledger.nextNumber(),
                                        at = run.currentTime.milliseconds,
                                        closest = "the recording holds ${scripts.size} connection(s) to $address",
                                        differences = listOf("the app connected more often than it was recorded"),
                                        notYetAsked = run.ledger.notYetAsked(),
                                    ),
                                )
                            } else {
                                slots[number - 1].made()
                                play(this, scripts[number - 1], run, address, number)
                            }
                        }
                    }
            }
        }
    }

    private suspend fun play(
        connection: TcpConnection,
        steps: List<TcpStep>,
        run: AppReplay,
        address: String,
        number: Int,
    ) {
        val received = MutableStateFlow(0L)
        val reading =
            run.net.scope.launch {
                val _ =
                    connection.readEach {
                        val count = remaining
                        skip()
                        received.value = received.value + count
                    }
            }
        var expected = 0L
        var since = steps.first().at
        var delivered = 0L
        for (step in steps) {
            when (step) {
                is TcpStep.ConnectAnswered -> since = step.at
                is TcpStep.BytesWritten -> {
                    expected += step.size
                    since = step.at
                }
                is TcpStep.OurDirectionEnded -> since = step.at
                is TcpStep.BytesRead -> {
                    if (!appSent(received, expected, run, address, number, "a read of ${step.size} bytes")) return
                    wait(step.at, since)
                    delivered = deliver(connection, step, delivered)
                    since = step.at
                }
                is TcpStep.ConnectionEnded ->
                    when (val end = step.end) {
                        ConnectionEnd.PeerFinished -> {
                            if (!appSent(received, expected, run, address, number, "the end of the stream")) return
                            wait(step.at, since)
                            val _ = connection.closeWrite()
                        }
                        ConnectionEnd.PeerReset -> {
                            if (!appSent(received, expected, run, address, number, "a reset")) return
                            wait(step.at, since)
                            if (connection is NetSocket) connection.resetWhole()
                        }
                        is ConnectionEnd.Lost -> {
                            if (!appSent(received, expected, run, address, number, "a lost link")) return
                            wait(step.at, since)
                            if (connection is NetSocket) connection.severWhole(end.why)
                        }
                        is ConnectionEnd.LostForGood -> {
                            if (!appSent(received, expected, run, address, number, "a lost link")) return
                            wait(step.at, since)
                            if (connection is NetSocket) connection.severWhole(end.why)
                        }
                        ConnectionEnd.WeClosed, ConnectionEnd.Other -> Unit
                    }
            }
        }
        reading.join()
    }

    /** Waits, in virtual time, until the app has sent [expected] bytes; when it does not within the patience, the test fails there. */
    private suspend fun appSent(
        received: MutableStateFlow<Long>,
        expected: Long,
        run: AppReplay,
        address: String,
        number: Int,
        next: String,
    ): Boolean {
        if (received.value >= expected) return true
        val came = withTimeoutOrNull(patience) { received.first { it >= expected } }
        if (came != null) return true
        run.ledger.unknown(
            AppProblem.UnknownCall(
                asked = "${received.value} bytes sent on connection $number to $address",
                number = run.ledger.nextNumber(),
                at = run.currentTime.milliseconds,
                closest = "the recording had sent $expected bytes before $next",
                differences = listOf("the app sent ${expected - received.value} bytes less than the recording; $next never came"),
                notYetAsked = run.ledger.notYetAsked(),
            ),
        )
        return false
    }

    private suspend fun wait(
        at: Nanos,
        since: Nanos,
    ) {
        val gap = (at.raw - since.raw).coerceAtLeast(0L).nanoseconds
        if (gap > Duration.ZERO) delay(gap)
    }

    /** Gives the bytes of [step] as reads as [cuts] says; [before] is how many bytes this connection delivered earlier, and the answer how many after. */
    private suspend fun deliver(
        connection: TcpConnection,
        step: TcpStep.BytesRead,
        before: Long,
    ): Long {
        val whole = BufferFactory.managed().allocate(step.size.bytes)
        step.writeTo(whole)
        whole.resetForRead()
        val size = step.size
        val after = before + size
        when (val cutting = cuts) {
            ReadCuts.AsRecorded -> send(connection, whole)
            ReadCuts.EveryByte ->
                for (i in 0 until size) {
                    whole.setLimit(i + 1)
                    send(connection, whole)
                }
            is ReadCuts.At -> {
                val inside = cutting.offset - before
                if (inside in 1 until size) {
                    whole.setLimit(inside.toInt())
                    send(connection, whole)
                    whole.setLimit(size)
                }
                send(connection, whole)
            }
        }
        whole.freeNativeMemory()
        return after
    }

    /** What the app has closed is gone: a send that fails ends the play without a word. */
    private suspend fun send(
        connection: TcpConnection,
        bytes: com.ditchoom.buffer.ReadBuffer,
    ) {
        val _ = connection.write(bytes)
    }

    override fun toString(): String = "TcpPeer($cuts, patience=$patience)"

    private fun named(origin: com.ditchoom.sansio.Origin): String =
        when (origin) {
            is com.ditchoom.sansio.Origin.At -> origin.address
            com.ditchoom.sansio.Origin.Unknown ->
                when (unnamed) {
                    TcpOrigin.Refuse -> throw AppFileRefused(FileProblem.NoOrigin)
                    is TcpOrigin.At -> "${unnamed.host}:${unnamed.port}"
                }
        }

    private fun answerOf(steps: List<TcpStep>): ConnectAnswer =
        when (val first = steps.firstOrNull()) {
            is TcpStep.ConnectAnswered -> first.answer
            else -> ConnectAnswer.OtherFailure
        }

    companion object {
        /** Recorded reads as recorded; waits up to 5 minutes of virtual time for the app's bytes. */
        val Default: TcpPeer = TcpPeer(ReadCuts.AsRecorded, 5.minutes, TcpOrigin.Refuse)
    }
}
