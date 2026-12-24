package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.testing.HandClock
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A stream's one sender ([SenderGate.claim] / [SenderGate.release]) as its send queue uses it: each sending call takes it,
 * copies its bytes into the open chunk at the write offset it loaded and stores the offset after them, as the queue's
 * copy does (the chunk's position, sender-only, and the tail it extends), in two parts with the offset published between,
 * as a write that waits for room does, and gives it back. The audit: the queue holds each accepted send's bytes in one
 * piece and in order, and nothing of a refused one.
 */
abstract class SenderGateModel(
    private val gated: Boolean,
) {
    private val sender = SenderGate(HandClock().clocks())
    private val wire = AtomicIntegerArray(SENDERS * ACTORS * SEND)
    private val tail = AtomicLong(0L)
    private val accepted = AtomicIntegerArray(SENDERS + 1)

    @Operation
    fun senderOne() = send(1)

    @Operation
    fun senderTwo() = send(2)

    @Operation
    fun senderThree() = send(3)

    @Validate
    fun validate() {
        val length = tail.get().toInt()
        check(length % SEND == 0) { "the queue ends inside a send: $length" }
        val seen = IntArray(SENDERS + 1)
        var at = 0
        while (at < length) {
            val id = wire.get(at) / BYTE_OF
            check(id in 1..SENDERS) { "no send's bytes at $at" }
            for (n in 0 until SEND) check(wire.get(at + n) == byte(id, n)) { "send $id torn at ${at + n}" }
            seen[id]++
            at += SEND
        }
        for (id in 1..SENDERS) check(seen[id] == accepted.get(id)) { "sender $id: ${accepted.get(id)} accepted, ${seen[id]} queued" }
    }

    private fun send(id: Int) {
        if (gated) {
            when (sender.claim()) {
                SenderClaim.Busy -> return
                SenderClaim.Taken -> Unit
            }
        }
        try {
            put(id, 0, HALF)
            put(id, HALF, SEND)
            accepted.incrementAndGet(id)
        } finally {
            if (gated) sender.release()
        }
    }

    /** The queue's copy as the one sender makes it: the write offset loaded, the bytes written after it, then the offset stored. */
    private fun put(
        id: Int,
        from: Int,
        until: Int,
    ) {
        val at = tail.get().toInt()
        for (n in from until until) wire.set(at + n - from, byte(id, n))
        tail.set((at + until - from).toLong())
    }

    private fun byte(
        id: Int,
        n: Int,
    ) = id * BYTE_OF + n

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SenderGateSpec::class.java)
            .threads(SENDERS)
            .actorsPerThread(ACTORS)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private companion object {
        const val SENDERS = 3
        const val ACTORS = 2
        const val SEND = 4
        const val HALF = 2
        const val BYTE_OF = 10
    }
}

class SenderGateLincheckTest : SenderGateModel(gated = true) {
    @Test
    fun eachAcceptedSendIsQueuedWholeAndInOrderAndARefusedOneQueuesNothing() {
        options().check(this::class)
    }
}

/** The control: senders that copy in without taking the sender. The model must catch it. */
class SenderGateBypassedLincheckTest : SenderGateModel(gated = false) {
    @Test
    fun theModelCatchesTwoSendersCopyingAtOnce() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SenderGateSpec {
    fun senderOne() = Unit

    fun senderTwo() = Unit

    fun senderThree() = Unit
}
