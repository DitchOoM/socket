@file:OptIn(ExperimentalSansIoApi::class, RecordsRealBytes::class)

package com.ditchoom.tcp.internal.seat.tape

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.CaptureVerdict
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ConformanceCase
import com.ditchoom.sansio.ConformanceEnds
import com.ditchoom.sansio.ConformanceTool
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LayerEvent
import com.ditchoom.sansio.LayerLane
import com.ditchoom.sansio.Licence
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.Provenance
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.recordConformance
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/** Why a call of the channel failed, as a tape says it: the only failures the seat's scenarios can meet, each one word. */
internal enum class TapeFault(
    val code: Long,
) {
    ConnectionReset(1),
    BrokenPipe(2),
    Closed(3),
    WriteFinished(4),
    EndOfStream(5),
    ;

    /** The failure the seat sees from a channel that failed this way. */
    fun toException(): TransportException =
        when (this) {
            ConnectionReset -> TransportException(TransportFailure.Closed.ConnectionReset())
            BrokenPipe -> TransportException(TransportFailure.Closed.BrokenPipe())
            Closed -> TransportException(ClosedFault.Closed)
            WriteFinished -> TransportException(ClosedFault.WriteFinished)
            EndOfStream -> TransportException(TransportFailure.Closed.EndOfStream)
        }

    companion object {
        fun of(code: Long): TapeFault = entries.firstOrNull { it.code == code } ?: throw TapeRefused("fault code $code")

        /** The word for [failure]; a failure a tape has no word for is refused, so a tape never holds a guess. */
        fun of(failure: Throwable): TapeFault {
            val leaf = (failure as? TransportException)?.failure
            return when {
                leaf is TransportFailure.Closed.ConnectionReset -> ConnectionReset
                leaf is TransportFailure.Closed.BrokenPipe -> BrokenPipe
                leaf === ClosedFault.Closed -> Closed
                leaf === ClosedFault.WriteFinished -> WriteFinished
                leaf === TransportFailure.Closed.EndOfStream -> EndOfStream
                else -> throw TapeRefused("a failure a tape has no word for: $failure")
            }
        }
    }
}

/** A tape was asked to hold, or to play, what it cannot: [why]. */
internal class TapeRefused(
    val why: String,
) : IllegalStateException(why)

/** What a seat's channel did for one call, in the order the calls came. */
internal sealed interface SeatStep {
    /** The poller said the socket was ready for [ops] (`Ops` bits): the loop's turn, played where it was. */
    class Ready(
        val ops: Int,
    ) : SeatStep {
        override fun toString() = "ready $ops"
    }

    /** `read` took [bytes] (more than none) into the chunk. */
    class Read(
        val bytes: ByteArray,
    ) : SeatStep {
        override fun toString() = "read ${bytes.size} bytes"
    }

    /** `read` found nothing now: the channel would block. */
    data object ReadNothing : SeatStep

    /** `read` found the peer's end (-1). */
    data object ReadEnd : SeatStep

    class ReadFailed(
        val fault: TapeFault,
    ) : SeatStep {
        override fun toString() = "read failed $fault"
    }

    /** `write` was offered [requested] bytes and took [accepted]; none means the channel would block. */
    class Write(
        val requested: Long,
        val accepted: ByteArray,
    ) : SeatStep {
        override fun toString() = "write $requested offered, ${accepted.size} taken"
    }

    class WriteFailed(
        val requested: Long,
        val fault: TapeFault,
    ) : SeatStep {
        override fun toString() = "write $requested offered, failed $fault"
    }

    class FinishConnect(
        val done: Boolean,
    ) : SeatStep

    data object EndOutput : SeatStep

    data object CloseNow : SeatStep

    data object AbortNow : SeatStep

    /** `discard` dropped [n] bytes (more than none), or 0 when nothing was there, or -1 at the peer's end. */
    class Discard(
        val n: Int,
    ) : SeatStep {
        override fun toString() = "discard $n"
    }
}

/** What the app above the seat saw, in its order: a word, one number and the bytes it holds. Compared, in order, with what a replay makes the app see. */
internal class AppStep(
    val event: String,
    val a: Long,
    val bytes: ByteArray,
) {
    fun same(other: AppStep): Boolean = event == other.event && a == other.a && bytes.contentEquals(other.bytes)

    override fun toString(): String = "$event($a${if (bytes.isEmpty()) "" else ", ${bytes.size} bytes"})"
}

/** One recorded scenario: the channel's calls and what the app saw. */
internal class SeatTape(
    val seat: List<SeatStep>,
    val app: List<AppStep>,
)

/** The tape as a `socket-recording v5` SYNTHETIC file: layer `seat` for the channel's calls, layer `app` for what the app saw. */
internal object SeatTapeFile {
    const val SEAT = "seat"
    const val APP = "app"
    const val PROTOCOL = "seat/1"
    private val session = Where.Session("seat/1")

    private object ZeroClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    /** Where a recording keeps what the wrapper and the app tell: the file is made of it by [write]. */
    class Sink {
        private val memory = BufferFactory.managed()
        private val recorder = Recorder(8.MiB, WhenFull.Stop)
        private val on = Replaying.of(recorder, ZeroClock, memory, SentBytes.Keep) as Replaying.On
        val seat: LayerLane = on.lane(session, SEAT)
        val app: LayerLane = on.lane(session, APP)

        /** The finished file: refused when the scrubber finds a secret in it or the recording was cut short. */
        fun write(
            case: String,
            platform: String,
            commit: String,
            runtime: String,
        ): PlatformBuffer {
            val provenance =
                Provenance(
                    ConformanceCase("seat-tape", "$case/$platform"),
                    ConformanceTool("socket-seat-tape", "v1", commit, sha256Of(runtime)),
                    Licence("Apache-2.0", "LICENSE.md"),
                    "seat-channel",
                    CaptureVerdict.Passed,
                )
            val file =
                recorder.recording().recordConformance(
                    memory,
                    Connections.of(RecordedConnection(session, PROTOCOL, Origin.Unknown)),
                    provenance,
                    ConformanceEnds.loopback("127.0.0.1", "127.0.0.1"),
                )
            recorder.release()
            return file
        }
    }

    private fun sha256Of(text: String): String =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Reads a tape from the bytes of its file; a file that is not a whole synthetic seat tape is refused by name. */
    fun read(file: ByteArray): SeatTape {
        val memory = BufferFactory.managed()
        val buffer = memory.allocate(maxOf(file.size, 1).bytes)
        for (b in file) buffer.writeByte(b)
        buffer.resetForRead()
        val back = RecordingFile.read(buffer, memory)
        buffer.freeNativeMemory()
        val replayable = back as? ReadBack.Replayable ?: throw TapeRefused("a tape file that cannot be played: $back")
        try {
            val seat = ArrayList<SeatStep>()
            val app = ArrayList<AppStep>()
            for (kept in replayable.recorder.recording().all) {
                val fact = kept.fact as? LayerEvent ?: continue
                val call = fact.call
                val bytes = if (call.partCount == 0) ByteArray(0) else bytesOf(call, 0)
                when (fact.layerName) {
                    SEAT -> seat += stepOf(fact.event, number(call, 0), number(call, 1), bytes)
                    APP -> app += AppStep(fact.event, number(call, 0), bytes)
                    else -> throw TapeRefused("a layer this tape does not know: ${fact.layerName}")
                }
            }
            return SeatTape(seat, app)
        } finally {
            replayable.release()
        }
    }

    private fun number(
        call: com.ditchoom.sansio.CallParts,
        index: Int,
    ): Long = if (call.numberCount > index) call.number(index) else 0L

    private fun bytesOf(
        call: com.ditchoom.sansio.CallParts,
        index: Int,
    ): ByteArray {
        val size = call.partSize(index)
        val out = BufferFactory.managed().allocate(maxOf(size, 1).bytes)
        call.writePartTo(index, out)
        out.resetForRead()
        return ByteArray(size) { out[it] }.also { out.freeNativeMemory() }
    }

    private fun stepOf(
        event: String,
        a: Long,
        b: Long,
        bytes: ByteArray,
    ): SeatStep =
        when (event) {
            "read" ->
                if (a > 0) {
                    SeatStep.Read(bytes)
                } else if (a == 0L) {
                    SeatStep.ReadNothing
                } else {
                    SeatStep.ReadEnd
                }
            "read-failed" -> SeatStep.ReadFailed(TapeFault.of(a))
            "write" -> SeatStep.Write(a, bytes)
            "write-failed" -> SeatStep.WriteFailed(a, TapeFault.of(b))
            "finish-connect" -> SeatStep.FinishConnect(a == 1L)
            "ready" -> SeatStep.Ready(a.toInt())
            "end-output" -> SeatStep.EndOutput
            "close-now" -> SeatStep.CloseNow
            "abort-now" -> SeatStep.AbortNow
            "discard" -> SeatStep.Discard(a.toInt())
            else -> throw TapeRefused("a channel call this tape does not know: $event")
        }
}
