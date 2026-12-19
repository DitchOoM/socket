@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Provocation
import com.ditchoom.sansio.Violation
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private fun text(value: String): ReadBuffer {
    val out = BufferFactory.Default.allocate(8.bytes)
    out.writeText(value)
    out.resetForRead()
    return out
}

class ViolatingPeerTests {
    private object Bad : Violation {
        override val code: WireCode get() = Code
        override val spec: SpecRef get() = SpecRef("toy")
        override val at: FrameKind get() = FrameKind.None
        override val path: String get() = "Toy/Bad"
        override val evidence: Evidence get() = Evidence.None
    }

    private object Stateful : Violation {
        override val code: WireCode get() = Code
        override val spec: SpecRef get() = SpecRef("toy")
        override val at: FrameKind get() = FrameKind.None
        override val path: String get() = "Toy/Stateful"
        override val evidence: Evidence get() = Evidence.None
    }

    private object Code : WireCode {
        override val wire: Long get() = 1
        override val name: String get() = "TOY"
    }

    private object Toy : Conformance<Violation> {
        override val protocol: String get() = "Toy"
        override val leaves: List<Violation> = listOf(Bad, Stateful)

        override fun provoke(leaf: Violation): Provocation = if (leaf === Bad) Provocation.Bytes(text("bad")) else Provocation.NotByBytes
    }

    @Test
    fun theServerSaysWhatBreaksTheRuleAfterTheScriptedReplies() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val reach = Reach.Through(net)
            net.violatingServer("peer.test", Port(9100), config, Toy, Bad, replies = listOf(listOf(text("ok1"))))
            runCurrent()
            val said =
                connectTcp(Dial("peer.test", 9100), config, reach = reach) {
                    val heard = ArrayList<String>()
                    repeat(2) {
                        write(text("hi"))
                        read(atLeast = 3) { heard += readString(3) }
                    }
                    heard
                }.fold({ it }, { error("not connected: $it") })
            assertEquals(listOf("ok1", "bad"), said)
        }

    @Test
    fun aLeafNoBytesProvokeIsRefusedAtTheTestsStart() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default
            val reach = Reach.Through(net)
            assertFailsWith<IllegalArgumentException> { net.violatingServer("peer.test", Port(9101), config, Toy, Stateful) }
        }
}
