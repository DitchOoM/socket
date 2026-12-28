@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.TransferState
import com.ditchoom.sansio.testkit.VirtualClock
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test

/**
 * Two coroutines of a block ask how far its content is as the connection's thread ends it, model checked: whichever progress an asker was
 * given is told the end. With one made for each asker, the lane counted for the last alone and the other stood still for good.
 */
class ContentProgressModel {
    private val content = LentContent(BufferFactory.managed(), VirtualClock()).also { it.begins() }
    private val first = AtomicReference<TransferProgress?>()
    private val second = AtomicReference<TransferProgress?>()
    private val ended = AtomicInteger(0)

    @Operation(runOnce = true)
    fun asks() = first.set(content.progress())

    @Operation(runOnce = true)
    fun asksToo() = second.set(content.progress())

    @Operation(runOnce = true)
    fun ends() {
        content.ended(End.PeerFinished)
        ended.set(1)
    }

    @Validate
    fun everyAskerHearsTheEnd() {
        if (ended.get() == 0) return
        for (given in listOfNotNull(first.get(), second.get())) {
            check(given.state is TransferState.Over) { "a progress that never ends: ${given.state}" }
        }
    }
}

class ContentProgressLincheckTest {
    @Test
    fun whoeverAsksForTheProgressHearsItsEnd() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(10)
            .invocationsPerIteration(3_000)
            .check(ContentProgressModel::class.java)
}
