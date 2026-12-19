package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.address.Host
import com.ditchoom.transport.TlsConfig
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/** [TlsSessions] model checked: whatever races, a session is taken once or released once, never both: on Linux, freed twice. */
class TlsSessionsModel {
    private val ended = ConcurrentLinkedQueue<Int>()
    private val sessions = TlsSessions<Int> { ended.add(it) }
    private val next = AtomicInteger()
    private val peer = TlsPeer.of(Host("a.test"), Port(443), TlsConfig.Default)

    @Operation
    fun keep() = sessions.keep(peer, next.getAndIncrement())

    @Operation
    fun take() = sessions.take(peer) { ended.add(it) }

    @Operation
    fun clear() = sessions.clear()

    @Validate
    fun eachEndsOnce() {
        sessions.clear()
        check(ended.sorted() == (0 until next.get()).toList()) { "of ${next.get()} sessions kept, these ended: $ended" }
    }
}

class TlsSessionsLincheckTest {
    @Test
    fun aSessionIsTakenOrReleasedOnce() {
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5000)
            .addCustomScenario {
                initial { repeat(TlsSessions.PER_PEER) { actor(TlsSessionsModel::keep) } }
                parallel {
                    thread { actor(TlsSessionsModel::keep) }
                    thread { actor(TlsSessionsModel::take) }
                    thread { actor(TlsSessionsModel::clear) }
                }
            }.check(TlsSessionsModel::class.java)
    }
}
