@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicBesideVpn
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.shortModel
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.VpnSeen
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.time.TestTimeSource

/**
 * A connection is handed out, and watched from then on, while a VPN comes up beside it, over the real [EdgeWatch] and its [VpnBeside]. In every
 * order the VPN is told once.
 *
 * [LooksWhoIsThereModel] is the control: each side looks whether the other came before it says that it is there itself. It must fail.
 */
abstract class VpnBesideModel {
    protected val told = AtomicInteger()

    protected abstract fun watch()

    protected abstract fun comesUp()

    @Operation(runOnce = true)
    fun itIsHandedOut() = watch()

    @Operation(runOnce = true)
    fun aVpnComesUp() = comesUp()

    @Validate
    fun theVpnIsToldOnce() = check(told.get() == 1) { "the VPN was told ${told.get()} times" }
}

class RealVpnBesideModel : VpnBesideModel() {
    private val on = Watch.of(Observer { if (it is QuicBesideVpn) told.incrementAndGet() }, DrainStart { it.drain() }) as Watch.On
    private val marks = TestTimeSource()
    private val beside = VpnBeside()
    private val edge = EdgeWatch(marks, beside)

    override fun watch() = edge.observe(on, Where.Link("quic"), BufferFactory.managed(), marks)

    override fun comesUp() {
        beside.stands(ConnectionNetwork.Untold, NetworkStands.BesideVpn(VpnSeen.IsOne, 1L))
        edge.tellOfVpn()
    }
}

class LooksWhoIsThereModel : VpnBesideModel() {
    private val watched = AtomicBoolean()
    private val isUp = AtomicBoolean()

    override fun watch() {
        val up = isUp.get()
        watched.set(true)
        if (up) told.incrementAndGet()
    }

    override fun comesUp() {
        val seen = watched.get()
        isUp.set(true)
        if (seen) told.incrementAndGet()
    }
}

private fun options() =
    shortModel()
        // The observer's own lane has a model check of its own; the loop that makes its ring reads as a spin here.
        .addGuarantee(forClasses { it.startsWith("com.ditchoom.sansio.") }.allMethods().ignore())
        .addCustomScenario {
            parallel {
                thread { actor(VpnBesideModel::itIsHandedOut) }
                thread { actor(VpnBesideModel::aVpnComesUp) }
            }
        }

class VpnBesideLincheckTest {
    @Test
    fun aVpnIsToldOnceHoweverLateTheConnectionIsWatched() = options().check(RealVpnBesideModel::class.java)
}

class LooksWhoIsThereLincheckTest {
    @Test
    fun aVpnThatNobodyTellsIsCaught() = caughtSaying("the VPN was told") { options().check(LooksWhoIsThereModel::class.java) }
}
