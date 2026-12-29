package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.shortModel
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test

/**
 * The loop moves a connection to another socket while the thread inside the connection, which may be a caller's, takes a let-go of its standby
 * link, over the real [CarriedCell]. In every order the feed reads the new socket and the let-go: without the one it moves a connection that is
 * there already, without the other it holds the mobile network for good.
 *
 * [ReadsThenWritesModel] is the control: a cell that is read and written a step apart. It must fail.
 */
abstract class CarriedCellModel {
    protected abstract fun move()

    protected abstract fun letGo()

    protected abstract fun socket(): Int

    protected abstract fun letGos(): Long

    @Operation(runOnce = true)
    fun anotherSocketCarries() = move()

    @Operation(runOnce = true)
    fun theStandbyLinkIsLetGo() = letGo()

    @Validate
    fun theFeedReadsBoth() {
        check(socket() == 1) { "socket 1 carries, and the feed reads socket ${socket()}" }
        check(letGos() == 1L) { "one let-go was taken, and the feed reads ${letGos()}" }
    }
}

class RealCarriedCellModel : CarriedCellModel() {
    private val network = NetworkId.Link(NetworkKind.Wifi, 1L)
    private val at = PeerKey.v4(443, 0x7F000001L)
    private val cell = CarriedCell(FeedWake(), Carried(SocketTicket.FIRST, at, network))

    override fun move() = cell.carries(SocketTicket(1), at, network, SocketPin.Default, SocketPin.Default)

    override fun letGo() = cell.unpinned()

    override fun socket(): Int = cell.read().ticket.value

    override fun letGos(): Long = cell.read().unpins
}

class ReadsThenWritesModel : CarriedCellModel() {
    private class Now(
        val socket: Int,
        val letGos: Long,
    )

    private val now = AtomicReference(Now(0, 0))

    override fun move() = now.set(Now(1, now.get().letGos))

    override fun letGo() {
        val was = now.get()
        now.set(Now(was.socket, was.letGos + 1))
    }

    override fun socket(): Int = now.get().socket

    override fun letGos(): Long = now.get().letGos
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { actor(CarriedCellModel::anotherSocketCarries) }
            thread { actor(CarriedCellModel::theStandbyLinkIsLetGo) }
        }
    }

class CarriedCellLincheckTest {
    @Test
    fun theFeedReadsTheNewSocketAndTheLetGo() = options().check(RealCarriedCellModel::class.java)
}

class ReadsThenWritesLincheckTest {
    @Test
    fun aCellReadAndWrittenApartIsCaught() = caughtSaying("the feed reads") { options().check(ReadsThenWritesModel::class.java) }
}
