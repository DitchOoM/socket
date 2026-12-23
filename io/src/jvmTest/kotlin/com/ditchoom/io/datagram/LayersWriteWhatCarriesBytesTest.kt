package com.ditchoom.io.datagram

import com.ditchoom.io.CompileProbe
import org.junit.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A layer hears by the compiler what it has to write itself: bytes of the wire never pass a [PassingLayer] by omission, and no machine misses that its path is ready. */
class LayersWriteWhatCarriesBytesTest {
    private val datagram = "override fun onDatagram(d: Arrived, now: Nanos) = Unit"
    private val flush = "override fun onFlush(out: DatagramOutlet, now: Nanos): DatagramWake = DatagramWake.Idle"

    private fun layer(vararg members: String) =
        CompileProbe.compile(
            """
            @file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
            import com.ditchoom.io.datagram.*
            import com.ditchoom.sansio.Nanos
            class Layer(upper: DatagramMachine) : PassingLayer(upper) { ${members.joinToString("; ")} }
            """.trimIndent(),
        )

    private fun lacks(
        member: String,
        result: CompileProbe.Result,
    ) = assertTrue(member in assertIs<CompileProbe.Result.Refused>(result, "a layer without $member compiled").messages)

    @Test
    fun aLayerWithBothCallsThatCarryBytesIsWhole() {
        val result = layer(datagram, flush)
        assertIs<CompileProbe.Result.Compiled>(result, (result as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun aLayerThatForgetsOneDoesNotCompile() {
        lacks("onDatagram", layer(flush))
        lacks("onFlush", layer(datagram))
    }
}
