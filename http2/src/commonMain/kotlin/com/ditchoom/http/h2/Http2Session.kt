@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalHttpApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.HttpCall
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RecordedRequest
import com.ditchoom.http.ReplayedContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.TransferMeter
import kotlin.time.Duration

/**
 * What the operations of a recorded HTTP/2 connection ([Http2Session]) do on its machine, and what they may ask it. What changes the
 * machine and is no operation's is not here: [Http2Session] does that itself, and its recording has it.
 */
@ExperimentalHttpApi
public interface H2Calls {
    /** As [H2Client.send]: from an operation's `run`, which its recording has. */
    public fun send(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedHead>,
    ): H2Open

    /** As [H2Client.send], and [upload] counts the content bytes. */
    @InternalSansIoApi
    public fun send(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedHead>,
        upload: TransferMeter,
    ): H2Open

    /** Whether a call can start now, will be able to when a running one ends, or never. Lane only. */
    @InternalHttpApi
    public fun readiness(): LaneStart

    /**
     * Whether the server may send no content on any stream, the connection's window being full of what the callers have not released. Not
     * once some of it was released, though the WINDOW_UPDATE for that is still to go, nor while a DATA frame is under way, which takes its
     * room at its head: the rest of it is the server's to send. Lane only.
     */
    @InternalHttpApi
    public fun holdsServerBack(): Boolean

    /** How long the answer to a PING may take before a call goes elsewhere: [floor], or twice the round trip when that is longer. */
    @InternalHttpApi
    public fun waitForSign(floor: Duration): Duration

    /** How the connection ended, given the end its link reported. */
    public fun verdict(link: Failure): Failure

    /** The requests in flight that no response head has answered. */
    public fun unfinished(): List<RequestUnfinished>
}

/**
 * One HTTP/2 connection of [Http2Protocol]: many requests in flight, an [H2Client] that tells a caller why the connection failed.
 *
 * What its client does to the machine besides sending requests goes through [cancel], [goodbye], [probe] and [noLaterThan], and there is no other way to
 * the machine: each says so in the recording before it does it, and a replay does it where the recording has it.
 */
@ExperimentalHttpApi
public class Http2Session(
    settings: H2Settings,
    scheme: Scheme,
    /** Where the fields of the requests a replay repeats and the connection's own tables come from; nobody gives them back. The replayed content comes from the recording. */
    private val heads: BufferFactory,
    /** Whether the connection tells facts ([Http2]), and as which link. */
    watch: HttpWatch = HttpWatch.Off,
    /** What its recording has in the place of secret fields; a replay needs none, its recording says it already. */
    public val hiding: FieldHiding = FieldHiding.Off,
) : ProtocolSession {
    private val machine = H2Client(settings, scheme, heads, watch, hiding)

    /** What the operations of this connection run on. */
    public val client: H2Calls get() = machine

    /** What a replay was told and does in its next turn, once that has run the calls it takes: where the recorded client did it. */
    private val owed = ArrayList<CallParts>(0)

    private var role: Role = Role.Live

    private enum class Role { Live, Replay }

    /** Cancels [stream] ([H2Client.cancel]) in [session]: its caller gave up. Lane only, in a turn of output. */
    @InternalHttpApi
    public fun cancel(
        session: Session,
        stream: H2Stream,
    ) {
        session.tell(CANCEL, stream.id.toLong())
        machine.cancel(stream)
    }

    /** Closes the connection in order ([H2Client.close]) in [session]. Lane only, in a turn of output. */
    @InternalHttpApi
    public fun goodbye(session: Session) {
        session.tell(GOODBYE, 0L)
        machine.close()
    }

    /** Asks the server for a sign of life ([H2Client.probe]) in [session], at [now], the time of the turn of output it is called in. Lane only. */
    @InternalHttpApi
    public fun probe(
        session: Session,
        now: Nanos,
    ) {
        session.tell(PROBE, 0L)
        machine.probe(now)
    }

    /**
     * [next], what the machine asked for at the end of the turn of output at [now], and no later than [time]: its client wants a turn then.
     * Said in [session]'s recording, whose turns have the times the lane was asked for, as the wait from [now]: a file's times begin with
     * its first fact. Lane only.
     */
    @InternalHttpApi
    public fun noLaterThan(
        session: Session,
        next: Next,
        now: Nanos,
        time: Nanos,
    ): Next {
        session.tell(WAKE, time.raw - now.raw)
        return next.orAt(time)
    }

    private fun Next.orAt(time: Nanos): Next =
        fold({ Next.wakeAt(time) }, { if (it.raw <= time.raw) this else Next.wakeAt(time) }, { this }, { this })

    /** No link ever reached the machine, and none will: what it holds goes back. Nothing was recorded, for nothing ran. */
    @InternalHttpApi
    public fun neverRan(
        end: Failure,
        now: Nanos,
    ): Unit = machine.onEnd(end, now)

    override fun replayedIn(session: Session) {
        role = Role.Replay
    }

    override fun told(event: CallParts) {
        owed.add(event)
    }

    private fun again(
        event: CallParts,
        now: Nanos,
    ) {
        when (event.kind) {
            CANCEL -> machine.cancel(H2Stream(event.number(0).toInt()))
            GOODBYE -> machine.close()
            PROBE -> machine.probe(now)
        }
    }

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine =
        when (role) {
            Role.Live -> machine
            Role.Replay -> Replayed()
        }

    private inner class Replayed : Machine by machine {
        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            for (event in owed) again(event, now)
            var next = machine.onFlush(out, now)
            for (event in owed) if (event.kind == WAKE) next = next.orAt(Nanos(now.raw + event.number(0)))
            owed.clear()
            return next
        }
    }

    override fun verdict(end: Failure): Failure = machine.verdict(end)

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op {
        val request = HttpCalls.read(call, heads)
        return HttpCall<ReceivedHead>(Http2Protocol.SEND, request.head, content(request, call), reply, client::send, hiding)
    }

    private fun content(
        request: RecordedRequest,
        call: CallParts,
    ): MessageContent = if (request.hasContent != 0) ReplayedContent(call.upload) else MessageContent.None

    private companion object {
        const val CANCEL = "h2/cancel"
        const val GOODBYE = "h2/goodbye"
        const val PROBE = "h2/probe"
        const val WAKE = "h2/wake"
    }
}
