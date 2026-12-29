package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.quiche.caughtSaying
import com.ditchoom.quic.quiche.core.conn.PeerChain
import com.ditchoom.quic.quiche.shortModel
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test

/**
 * The server's certificates arrive on the connection's thread while the connect lets go of them, twice even: over the real [KeptChain]. In every
 * order their memory goes back once.
 *
 * [KeepsWhateverStandsModel] is the control: a chain that is kept without a look at who let go meanwhile. It must fail.
 */
abstract class KeptChainModel {
    protected val freed = AtomicInteger()

    protected abstract fun arrive()

    protected abstract fun letGo()

    @Operation(runOnce = true)
    fun theChainArrives() = arrive()

    @Operation
    fun theConnectIsDone() = letGo()

    @Validate
    fun theMemoryIsBackOnce() = check(freed.get() == 1) { "the certificates went back ${freed.get()} times" }
}

class RealKeptChainModel : KeptChainModel() {
    private val under = BufferFactory.managed().allocate(1.bytes)
    private val certificate =
        object : PlatformBuffer by under {
            override fun freeNativeMemory() {
                freed.incrementAndGet()
            }
        }
    private val kept = KeptChain()

    override fun arrive() = kept.keep(PeerChain.Copied(listOf(certificate)))

    override fun letGo() = kept.letGo()
}

class KeepsWhateverStandsModel : KeptChainModel() {
    private val stands = AtomicReference("waiting")

    override fun arrive() {
        if (stands.get() == "waiting") stands.set("kept") else freed.incrementAndGet()
    }

    override fun letGo() {
        if (stands.getAndSet("gone") == "kept") freed.incrementAndGet()
    }
}

private fun options() =
    shortModel().addCustomScenario {
        parallel {
            thread { actor(KeptChainModel::theChainArrives) }
            thread {
                actor(KeptChainModel::theConnectIsDone)
                actor(KeptChainModel::theConnectIsDone)
            }
        }
    }

class KeptChainLincheckTest {
    @Test
    fun theServersCertificatesGoBackOnce() = options().check(RealKeptChainModel::class.java)
}

class KeepsWhateverStandsLincheckTest {
    @Test
    fun aChainKeptAfterTheConnectLetGoIsCaught() =
        caughtSaying("went back 0 times") { options().check(KeepsWhateverStandsModel::class.java) }
}
