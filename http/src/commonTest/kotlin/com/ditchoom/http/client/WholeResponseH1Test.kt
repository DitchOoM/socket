package com.ditchoom.http.client

import com.ditchoom.buffer.readString
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.client.whole.ConnectionCut
import com.ditchoom.http.client.whole.Cut
import com.ditchoom.http.client.whole.Framing
import com.ditchoom.http.client.whole.LocalCancel
import com.ditchoom.http.client.whole.Response
import com.ditchoom.http.client.whole.Taking
import com.ditchoom.http.client.whole.TestCall
import com.ditchoom.http.client.whole.TestRequest
import com.ditchoom.http.client.whole.Told
import com.ditchoom.http.client.whole.WholeResponseRig
import com.ditchoom.http.client.whole.WholeResponseSuite
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

/** [WholeResponseSuite] on HTTP/1.1: the pooled [Http] client over scripted links. */
class WholeResponseH1Test : WholeResponseSuite() {
    override fun rig(): WholeResponseRig = H1Rig()

    override val framings: List<Framing> =
        listOf(H1Framing.Length, H1Framing.LengthThenClose, H1Framing.AfterInterim, H1Framing.Chunked, H1Framing.ChunkedWithTrailers)

    override val cuts: List<Cut> = listOf(FIN, RESET, LOST, ENDED, LocalCancel(endsConnection = true))

    override val points: List<Any> = H1Point.entries

    /**
     * With no length the server's finish is the response's end, and over plain TCP one cut short by a finish looks the
     * same as one that is whole: it succeeds with what came. Any other end never does.
     */
    @Test
    fun aResponseWithNoLengthSucceedsOnlyWhenItsConnectionEndsInOrder() {
        val bytes = "HTTP/1.1 200 OK\r\n\r\n0123456789".encodeToByteArray()
        for (taking in Taking.all) {
            for (cut in cuts) {
                for (at in 0..bytes.size) {
                    val where = "$taking, $cut at byte $at"
                    val rig = H1Rig()
                    val call = rig.call(0, taking) { }
                    val request = rig.requests(0).single()
                    request.send(bytes.copyOfRange(0, at))
                    assertEquals(Told.Waiting, call.told, where)
                    if (cut is LocalCancel) call.cancel() else request.cut(cut)
                    val inOrder = (cut == FIN || cut == ENDED) && at >= bytes.size - 10
                    assertEquals(inOrder, call.told == Told.Ok, "$where: ${call.told}")
                    if (inOrder) assertEquals("0123456789".take(at - (bytes.size - 10)), call.got, where)
                    rig.call(1, taking) { }.let { }
                    assertNotSame(request.connection, rig.requests(1).single().connection, "$where: the connection was cut, and reused")
                }
            }
        }
    }
}

internal val FIN = ConnectionCut("the server finishing")
internal val RESET = ConnectionCut("a reset")
internal val LOST = ConnectionCut("a lost link")

/** The link ending in order with the server's finish never delivered as a mark of the bytes. */
internal val ENDED = ConnectionCut("the link ending in order")

internal enum class H1Point(
    val pause: Int,
) {
    AfterPermit(Pool.AFTER_PERMIT),
    AfterLease(Pool.AFTER_LEASE),
    BeforeIdle(Pool.BEFORE_IDLE),
    BeforeSettle(Pool.BEFORE_SETTLE),
    BeforeHold(Pool.BEFORE_HOLD),
    BeforeSubmit(Pool.BEFORE_SUBMIT),
}

internal enum class H1Framing : Framing {
    Length {
        override fun of(content: String) = "${OK}content-length: ${content.length}\r\n\r\n$content"
    },
    LengthThenClose {
        override fun of(content: String) = "${OK}connection: close\r\ncontent-length: ${content.length}\r\n\r\n$content"
    },
    AfterInterim {
        override fun of(content: String) = "HTTP/1.1 103 Early Hints\r\nlink: <a>\r\n\r\n" + Length.of(content)
    },
    Chunked {
        override fun of(content: String) = "${OK}transfer-encoding: chunked\r\n\r\n${chunks(content)}0\r\n\r\n"
    },
    ChunkedWithTrailers {
        override fun of(content: String) = "${OK}transfer-encoding: chunked\r\n\r\n${chunks(content)}0;e=1\r\nsum: 1\r\n\r\n"
    }, ;

    abstract fun of(content: String): String

    protected fun chunks(content: String): String = content.chunked(5).joinToString("") { "${it.length.toString(16)}\r\n$it\r\n" }

    protected companion object {
        const val OK = "HTTP/1.1 200 OK\r\n"
    }
}

internal class H1Rig : WholeResponseRig {
    private var stop: (Int) -> Unit = {}
    private val origin = Origin(pause = { stop(it) })
    private val links = ArrayList<MachineHarness>()
    private val sent = HashMap<Int, ArrayList<TestRequest>>()

    override fun at(
        point: Any,
        block: () -> Unit,
    ) {
        stop = { at ->
            if (at == (point as H1Point).pause) {
                stop = {}
                block()
            }
        }
    }

    override fun call(
        number: Int,
        taking: Taking,
        then: () -> Unit,
    ): TestCall = LaunchedCall({ got -> take(number, taking, got) }, then)

    private suspend fun take(
        number: Int,
        taking: Taking,
        got: StringBuilder,
    ): Outcome<Unit> {
        val ex = origin.http.begin(Origin.GET)
        ex.path("/$number")
        return when (taking) {
            Taking.Whole ->
                ex.receive(Bodies.Text).fold({
                    got.append(it)
                    Outcome.Ok
                }, { Outcome.failed(it) })
            Taking.OnCaller -> ex.receiveEach { got.append(it.ascii()) }
            Taking.OnLane -> ex.receiveEach(PieceDelivery.ConnectionThread { got.append(it.ascii()) })
        }
    }

    override fun requests(number: Int): List<TestRequest> {
        while (origin.net.waiting > 0) links.add(origin.open())
        for (link in links) {
            for (line in link.written().split("\r\n")) {
                if (!line.startsWith("GET /")) continue
                val n = line.removePrefix("GET /").substringBefore(' ').toInt()
                sent.getOrPut(n) { ArrayList() }.add(Asked(link))
            }
        }
        return sent[number].orEmpty()
    }

    override fun assertNothingHeld() {
        for (link in links) assertEquals(0, link.keptOutstanding, "pieces still held")
        assertEquals(0, origin.pool.lentCount(), "connections still lent")
        assertEquals(0L, origin.pool.refusedLate, "events a call was told after it was over")
    }

    private class Asked(
        private val link: MachineHarness,
    ) : TestRequest {
        override val connection: Any get() = link
        private var finished = false

        override val isOpen: Boolean get() = !link.isEnded && !finished

        override fun response(
            framing: Framing,
            content: String,
        ) = Response((framing as H1Framing).of(content).encodeToByteArray(), emptySet())

        override fun send(bytes: ByteArray) = link.feed(bytes.decodeToString().toReadBuffer())

        override fun cut(cut: Cut) {
            if (!isOpen) return
            when (cut) {
                FIN -> {
                    finished = true
                    link.finish()
                }
                RESET -> link.end(End.PeerReset(EndCode.None))
                LOST -> link.lose()
                ENDED -> link.end(End.PeerFinished)
                else -> error("no such cut: $cut")
            }
        }
    }
}

/** A call on a coroutine of its own that runs where it is resumed. */
internal class LaunchedCall(
    take: suspend (StringBuilder) -> Outcome<Unit>,
    then: () -> Unit,
) : TestCall {
    private val text = StringBuilder()
    override var told: Told = Told.Waiting
        private set
    override val got: String get() = text.toString()
    private val job =
        CoroutineScope(Dispatchers.Unconfined + Job()).launch {
            told = take(text).fold({ Told.Ok }, { Told.Failed("$it") })
            then()
        }

    override fun cancel() {
        job.cancel()
        if (told == Told.Waiting) told = Told.Failed("cancelled")
    }
}

internal fun ReadBuffer.ascii(): String = readString(remaining())
