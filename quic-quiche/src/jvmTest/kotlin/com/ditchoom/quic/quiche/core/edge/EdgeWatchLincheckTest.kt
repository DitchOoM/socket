package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.shortModel
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.time.TestTimeSource

/**
 * A connection is handed out, and watched from then on, while it ends on its own thread and its handler throws on a third, over the real
 * [EdgeWatch]. In every order its end is told once: an observer that heard of a connection hears of its end.
 *
 * [LooksWhoWatchesModel] is the control: an end told to who watches, and to nobody when that is nobody yet. It must fail.
 */
abstract class EdgeWatchModel {
    protected val told = AtomicInteger()

    protected abstract fun watch()

    protected abstract fun end()

    protected abstract fun handlerThrew()

    @Operation(runOnce = true)
    fun itIsHandedOut() = watch()

    @Operation(runOnce = true)
    fun itEnds() = end()

    @Operation(runOnce = true)
    fun itsHandlerThrows() = handlerThrew()

    @Validate
    fun itsEndIsToldOnce() = check(told.get() == 1) { "the end was told ${told.get()} times" }
}

class RealEdgeWatchModel : EdgeWatchModel() {
    private val on = Watch.of(Observer { if (it is QuicEnded) told.incrementAndGet() }, DrainStart { it.drain() }) as Watch.On
    private val marks = TestTimeSource()
    private val edge = EdgeWatch(marks)

    override fun watch() = edge.observe(on, Where.Link("quic"), BufferFactory.managed(), marks)

    override fun end() {
        if (edge.wantsTotals()) edge.totals(1, 1)
        edge.ended(ConnEnd.Released)
    }

    override fun handlerThrew() = edge.threw(IllegalStateException("the app's"), 1, 1)
}

class LooksWhoWatchesModel : EdgeWatchModel() {
    private val watched = AtomicBoolean()
    private val ended = AtomicBoolean()

    override fun watch() {
        val over = ended.get()
        watched.set(true)
        if (over) told.incrementAndGet()
    }

    override fun end() {
        ended.set(true)
        if (watched.get()) told.compareAndSet(0, 1)
    }

    override fun handlerThrew() {
        if (watched.get()) told.compareAndSet(0, 1)
    }
}

private fun options() =
    shortModel()
        // The observer's own lane has a model check of its own; the loop that makes its ring reads as a spin here.
        .addGuarantee(forClasses { it.startsWith("com.ditchoom.sansio.") }.allMethods().ignore())
        .addCustomScenario {
            parallel {
                thread { actor(EdgeWatchModel::itIsHandedOut) }
                thread { actor(EdgeWatchModel::itEnds) }
                thread { actor(EdgeWatchModel::itsHandlerThrows) }
            }
        }

class EdgeWatchLincheckTest {
    @Test
    fun theEndOfAConnectionIsToldOnceHoweverLateItIsWatched() = options().check(RealEdgeWatchModel::class.java)
}

class LooksWhoWatchesLincheckTest {
    @Test
    fun anEndToldToWhoeverWatchesAtThatMomentIsCaught() =
        caughtSaying("the end was told") { options().check(LooksWhoWatchesModel::class.java) }
}
