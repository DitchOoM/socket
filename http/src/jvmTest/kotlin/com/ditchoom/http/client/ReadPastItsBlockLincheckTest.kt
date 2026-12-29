@file:OptIn(InternalIoApi::class, InternalBufferApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.http.Method
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Renewal
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A read that found its block not over takes its turn as the block returns and the next call begins with the same exchange. No byte of the
 * next answer is lent to it, and every byte of its own is given back once.
 */
internal class ReadPastItsBlockModel {
    private val exchange: Exchange = ClientRig().http.caller.begin(Routes.of(Method.Get), PLAIN)
    private val response: LentResponse
    private val closedOfFirst = AtomicInteger(0)
    private val closedOfNext = AtomicInteger(0)
    private val foreign = AtomicInteger(0)
    private val renewed = AtomicInteger(0)
    private val left = AtomicInteger(0)
    private val over = AtomicInteger(0)

    init {
        exchange.content.begins()
        response = LentResponse(exchange)
        deliver(1, closedOfFirst)
        exchange.content.ended(End.PeerFinished)
    }

    private fun deliver(
        value: Int,
        closed: AtomicInteger,
    ) {
        val bytes = BufferFactory.managed().allocate(1.bytes)
        bytes.writeByte(value.toByte())
        bytes.resetForRead()
        exchange.content.deliver(byteSegmentsOfRun(bytes, RunRelease { closed.incrementAndGet() }))
    }

    @Operation(runOnce = true)
    fun readTakesItsTurn() {
        try {
            var got = response.takeNow(1)
            // It has its turn, and waits: woken, it looks once more, and hears that its block is over.
            if (response.isNotNow(got)) got = response.landed(NotNow, 1)
            if (response.isNotNow(got)) got = response.landed(End.WeClosed(EndCode.None), 1)
            if (got !is End) {
                if (response.lent.readByte().toInt() == NEXT) foreign.incrementAndGet()
                response.readDone()
            }
        } catch (_: ResponseAfterBlock) {
        }
        over.set(1)
    }

    @Operation(runOnce = true)
    fun nextCall() {
        exchange.lentOver()
        left.set(1)
        if (exchange.content.renew() == Renewal.Renewed) {
            exchange.content.begins()
            deliver(NEXT, closedOfNext)
            renewed.set(1)
        }
    }

    @Validate
    fun everyByteIsItsOwnReaders() {
        check(foreign.get() == 0) { "the late read was lent a byte of the next answer" }
        check(closedOfNext.get() == 0) { "a byte of the next answer was closed under its reader" }
        if (left.get() == 1 && over.get() == 1) check(closedOfFirst.get() == 1) { "closed ${closedOfFirst.get()} of 1" }
        if (renewed.get() == 1) check(exchange.content.holdsPieces()) { "the next answer's byte is not there" }
    }

    private companion object {
        const val NEXT = 9
    }
}

class ReadPastItsBlockLincheckTest {
    @Test
    fun aReadThatTakesItsTurnLateNeverHasTheNextCallsBytes() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            // The process's tables of segments and of leases are not under test, and pick their slots by thread.
            .addGuarantee(
                forClasses { it.startsWith("com.ditchoom.buffer.") || it.startsWith("com.ditchoom.io.chunk.Lease") }.allMethods().ignore(),
            ).addCustomScenario {
                parallel {
                    thread { actor(ReadPastItsBlockModel::readTakesItsTurn) }
                    thread { actor(ReadPastItsBlockModel::nextCall) }
                }
            }.check(ReadPastItsBlockModel::class.java)
}
