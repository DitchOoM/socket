@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramObserved
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramsSent
import com.ditchoom.io.datagram.SendBlocked
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.Tcp
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The datagram layer stacks with the others as every layer does: named by `+`, never included by a layer above or below it. */
class UdpLayerStackingTests {
    private val at = Where.Link("udp#1")
    private val blocked = SendBlocked(SendWait.QueueFull, at) // Warning
    private val sent = DatagramsSent(2, 16.bytes, at) // Debug

    @Test
    fun aLayerIsNeverIncludedBecauseAnotherIsNamed() {
        assertFalse((Tcp.Debug).admits(blocked), "Tcp at Debug does not show the datagram layer")
        assertTrue((Tcp.Info + DatagramLayer.Warning).admits(blocked))
        assertFalse((Tcp.Debug + DatagramLayer.Warning).admits(sent), "Udp is named at Warning: its Debug facts stay out")
        assertTrue((Tcp.Info + DatagramLayer.Debug).admits(sent))
    }

    @Test
    fun allLayersTakeItAtTheirLevelAndANamedLayerShowsMore() {
        assertTrue(AllLayers.Warning.admits(blocked))
        assertFalse(AllLayers.Info.admits(sent))
        assertTrue((AllLayers.Info + DatagramLayer.Debug).admits(sent))
        assertTrue(DatagramLayer.covers(blocked) && DatagramLayer.covers(sent))
        assertTrue(blocked is DatagramObserved)
    }
}
