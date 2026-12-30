package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the author of a protocol or an engine reaches with `@EngineApi`, and what stays closed to them: only the compiler can say it. */
class EngineApiCompileTest {
    private val links =
        """
        import com.ditchoom.io.ByteLink
        import com.ditchoom.io.datagram.DatagramLink
        import com.ditchoom.io.datagram.DatagramMachine
        import com.ditchoom.io.datagram.LinkWaits
        import com.ditchoom.io.datagram.LoopWake

        class Relayed(private val wake: LoopWake, inner: DatagramLink) : DatagramLink by inner {
            override val waits: LinkWaits get() = LinkWaits.Callbacks(wake)
        }

        class Counted(inner: ByteLink) : ByteLink by inner

        class Logged(inner: DatagramMachine) : DatagramMachine by inner
        """.trimIndent()

    private val authors = "@file:OptIn(com.ditchoom.sansio.EngineApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)\n"

    @Test
    fun anAuthorBringsALinkAndAMachineWithTheOneMarker() {
        assertIs<CompileProbe.Result.Compiled>(CompileProbe.compile(authors + links))
    }

    @Test
    fun withoutTheMarkerTheCompilerNamesIt() {
        val refused = assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(links))
        assertTrue("EngineApi" in refused.messages, refused.messages)
    }

    @Test
    fun aCarrierStaysClosedToAnAuthor() {
        val carrier =
            """
            import com.ditchoom.io.datagram.DatagramReceiver

            class Mine(inner: DatagramReceiver) : DatagramReceiver by inner
            """.trimIndent()
        val refused = assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(authors + carrier))
        assertTrue("seam between socket's own modules" in refused.messages, refused.messages)
    }

    /** How often its receiver gives the others of the thread a turn: an endpoint that says nothing of it is no endpoint. */
    @Test
    fun aDatagramEndpointThatForgetsTheTurnsOfOthersDoesNotCompile() {
        val endpoint =
            """
            import com.ditchoom.io.datagram.DatagramHandler
            import com.ditchoom.io.datagram.DatagramReceipt
            import com.ditchoom.io.datagram.DatagramReceiver
            import com.ditchoom.io.datagram.ReceiveStep

            class Mine : DatagramReceiver {
                override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = DatagramReceipt.Closed()
            }
            """.trimIndent()
        val own = "@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)\n"
        val refused = assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(own + endpoint))
        assertTrue("inARow" in refused.messages, refused.messages)
    }
}
