package com.ditchoom.http.client.whole

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The contract every HTTP version keeps: **a response is never reported as success with bytes missing**. Implemented
 * once per version, over its [WholeResponseRig].
 *
 * Each response is cut at every byte, by every [cuts], taken every way ([Taking]), and a call follows it:
 *
 * - no success unless every byte arrived, and success means exactly the response's content, once, in order;
 * - a response that arrived whole always succeeds, whatever comes after it;
 * - a connection that was cut carries no other call, and the call that follows is answered whole;
 * - what one call is told never reaches another, wherever the client is when the other begins ([points]).
 */
abstract class WholeResponseSuite {
    abstract fun rig(): WholeResponseRig

    abstract val framings: List<Framing>

    abstract val cuts: List<Cut>

    /** Where the client can be stopped while another call begins; none for a client with nothing between its steps. */
    abstract val points: List<Any>

    /** How many cases ran: the size of the matrix, asserted above zero. */
    private var cases = 0

    @Test
    fun aResponseCutAtAnyByteIsNeverASuccessAndACallAfterItIsAnsweredWhole() {
        everyCut { framing, cut, taking, at, where ->
            for (chunk in listOf(Int.MAX_VALUE, 1)) {
                cases++
                val rig = rig()
                cutAndCallAgain(rig, 0, framing, cut, taking, at, chunk, "$where, ${if (chunk == 1) "byte by byte" else "at once"}")
            }
        }
        report("cut")
    }

    @Test
    fun aResponseOnAReusedConnectionCutAtAnyByteIsNeverASuccessAndACallAfterItIsAnsweredWhole() {
        everyCut { framing, cut, taking, at, where ->
            cases++
            val rig = rig()
            val warm = rig.call(9, taking) { }
            val on = only(rig, 9, where)
            on.send(on.response(framing, FIRST).bytes)
            whole(warm, FIRST, "$where, the call before")
            cutAndCallAgain(rig, 0, framing, cut, taking, at, Int.MAX_VALUE, "$where, on a reused connection")
        }
        report("cut on a reused connection")
    }

    @Test
    fun aCallBegunWhileAnotherIsAtAnyByteLeavesBothAnsweredWhole() {
        for (framing in framings) {
            for (taking in Taking.all) {
                for (next in Taking.all) {
                    for (cancel in listOf(false, true)) {
                        val length = only(rig().also { it.call(0, taking) { } }, 0, "").response(framing, FIRST).bytes.size
                        for (at in 0..length) {
                            cases++
                            besides(framing, taking, next, cancel, at)
                        }
                    }
                }
            }
        }
        report("beside another")
    }

    @Test
    fun aCallBegunWhereverTheClientIsLeavesBothAnsweredWhole() {
        for (framing in framings) {
            for (taking in Taking.all) {
                for (next in Taking.all) {
                    for (cancel in listOf(false, true)) {
                        for (warm in listOf(false, true)) {
                            for (point in points + Answered) {
                                cases++
                                interleaved(framing, taking, next, cancel, warm, point)
                            }
                        }
                    }
                }
            }
        }
        report("interleaved")
    }

    // ── one case ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun cutAndCallAgain(
        rig: WholeResponseRig,
        number: Int,
        framing: Framing,
        cut: Cut,
        taking: Taking,
        at: Int,
        chunk: Int,
        where: String,
    ) {
        val call = rig.call(number, taking) { }
        val request = only(rig, number, where)
        val response = request.response(framing, FIRST)
        val isWhole = at == response.bytes.size
        feed(request, response.bytes, 0, at, chunk)
        if (isWhole) whole(call, FIRST, where) else partial(call, FIRST, where)
        var livesOn = false
        if (cut is LocalCancel) {
            call.cancel()
            // What the server had already sent still arrives, when the connection lives on: it may then be used again.
            livesOn = request.isOpen
            if (livesOn) feed(request, response.bytes, at, response.bytes.size, chunk)
        } else {
            request.cut(cut)
        }
        if (isWhole) {
            whole(call, FIRST, where)
        } else {
            val again = rig.requests(number)
            if (call.told == Told.Waiting && again.size > 1) {
                // A connection that had gone stale under a safe call: it was sent again, and this one is answered.
                val retry = again.last()
                assertNotSame(request.connection, retry.connection, "$where: sent again on the connection that was cut")
                val bytes = retry.response(framing, FIRST).bytes
                retry.send(bytes.copyOfRange(0, bytes.size - 1))
                partial(call, FIRST, where)
                retry.send(bytes.copyOfRange(bytes.size - 1, bytes.size))
                whole(call, FIRST, "$where, sent again")
            } else {
                partial(call, FIRST, where)
                assertTrue(call.told is Told.Failed, "$where: the cut did not end the call")
            }
        }
        val next = rig.call(number + 1, taking) { }
        val after = only(rig, number + 1, "$where, the next call")
        if (cut.endsConnection(isWhole) &&
            !livesOn
        ) {
            assertNotSame(request.connection, after.connection, "$where: the connection was cut, and reused")
        }
        after.send(after.response(framing, NEXT).bytes)
        whole(next, NEXT, "$where, the next call")
        rig.assertNothingHeld()
    }

    private fun besides(
        framing: Framing,
        taking: Taking,
        nextTaking: Taking,
        cancel: Boolean,
        at: Int,
    ) {
        val where = "$framing, $taking then $nextTaking, begun at byte $at${if (cancel) " as the first is left" else ""}"
        val rig = rig()
        val call = rig.call(0, taking) { }
        val request = only(rig, 0, where)
        val bytes = request.response(framing, FIRST).bytes
        val isWhole = at == bytes.size
        feed(request, bytes, 0, at, Int.MAX_VALUE)
        if (cancel) call.cancel()
        val next = rig.call(1, nextTaking) { }
        val other = only(rig, 1, where)
        val second = other.response(framing, NEXT).bytes
        // What the server had already sent of the first still arrives, when its connection lives on.
        if (request.isOpen) feed(request, bytes, at, bytes.size, Int.MAX_VALUE)
        feed(other, second, 0, second.size - 1, Int.MAX_VALUE)
        partial(next, NEXT, where)
        feed(other, second, second.size - 1, second.size, Int.MAX_VALUE)
        whole(next, NEXT, where)
        if (cancel && !isWhole) partial(call, FIRST, where) else whole(call, FIRST, where)
        rig.assertNothingHeld()
    }

    private fun interleaved(
        framing: Framing,
        taking: Taking,
        nextTaking: Taking,
        cancel: Boolean,
        warm: Boolean,
        point: Any,
    ) {
        val where = "$framing, $taking then $nextTaking at $point${if (cancel) ", the first left" else ""}${if (warm) ", reused" else ""}"
        val rig = rig()
        if (warm) {
            val before = rig.call(9, taking) { }
            val on = only(rig, 9, where)
            on.send(on.response(framing, FIRST).bytes)
            whole(before, FIRST, where)
        }
        val calls = ArrayList<TestCall>()
        val second = ArrayList<TestCall>()
        var sent = 0
        var begun = false

        fun half() {
            val other = rig.requests(1).lastOrNull() ?: return
            val bytes = other.response(framing, NEXT).bytes
            sent = bytes.size - 3
            feed(other, bytes, 0, sent, Int.MAX_VALUE)
        }

        fun begin() {
            if (begun) return
            begun = true
            if (cancel) calls.firstOrNull()?.cancel()
            second.add(rig.call(1, nextTaking) { })
            half()
        }
        if (point != Answered) rig.at(point, ::begin)
        calls.add(
            rig.call(0, taking) {
                if (point == Answered) begin()
            },
        )
        val request = rig.requests(0).lastOrNull()
        if (request != null && request.isOpen) request.send(request.response(framing, FIRST).bytes)
        val call = calls.single()
        // The client may not pass there on this call: the second then begins after it.
        begin()
        val next = second.single()
        if (sent == 0) half()
        partial(next, NEXT, where)
        if (sent == 0) fail("$where: the second call sent nothing and says ${next.told}")
        val other = rig.requests(1).last()
        val bytes = other.response(framing, NEXT).bytes
        feed(other, bytes, sent, bytes.size, Int.MAX_VALUE)
        whole(next, NEXT, where)
        if (call.told == Told.Ok || !cancel) whole(call, FIRST, where) else partial(call, FIRST, where)
        rig.assertNothingHeld()
    }

    // ── the matrix ───────────────────────────────────────────────────────────────────────────────────────────────

    private inline fun everyCut(case: (Framing, Cut, Taking, Int, String) -> Unit) {
        for (framing in framings) {
            val response = only(rig().also { it.call(0, Taking.Whole) { } }, 0, "").response(framing, FIRST)
            for (cut in cuts) {
                for (taking in Taking.all) {
                    for (at in 0..response.bytes.size) {
                        if (cut.isFrame && at !in response.boundaries) continue
                        case(framing, cut, taking, at, "$framing, $taking, $cut at byte $at of ${response.bytes.size}")
                    }
                }
            }
        }
    }

    private fun report(what: String) {
        println("WHOLE RESPONSES ${this::class.simpleName}: $cases cases, $what")
        assertTrue(cases > 0)
    }

    // ── what a call says ─────────────────────────────────────────────────────────────────────────────────────────

    private fun whole(
        call: TestCall,
        content: String,
        where: String,
    ) {
        assertEquals("Ok", call.told.toString(), "$where: the response arrived whole")
        assertEquals(content, call.got, where)
    }

    private fun partial(
        call: TestCall,
        content: String,
        where: String,
    ) {
        if (call.told == Told.Ok) fail("$where: success with \"${call.got}\" of \"$content\"")
        assertTrue(content.startsWith(call.got), "$where: \"${call.got}\" is no part of \"$content\"")
    }

    private fun only(
        rig: WholeResponseRig,
        number: Int,
        where: String,
    ): TestRequest = rig.requests(number).singleOrNull() ?: fail("$where: call $number sent ${rig.requests(number).size} requests")

    private fun feed(
        to: TestRequest,
        bytes: ByteArray,
        from: Int,
        until: Int,
        chunk: Int,
    ) {
        var at = from
        while (at < until) {
            val n = minOf(chunk, until - at)
            to.send(bytes.copyOfRange(at, at + n))
            at += n
        }
    }

    /** The point where the first call answers, on its caller. */
    private object Answered {
        override fun toString() = "the caller's own next step"
    }

    private companion object {
        const val FIRST = "first-response"
        const val NEXT = "another, longer one"
    }
}
