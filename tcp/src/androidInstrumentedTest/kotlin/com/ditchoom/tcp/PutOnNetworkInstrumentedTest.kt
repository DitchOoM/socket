@file:OptIn(InternalSocketApi::class, EngineApi::class)

package com.ditchoom.tcp

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.internal.seat.putOnNetwork
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PutOn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.beside
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.channels.SocketChannel
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** `Network.bindSocket` on the socket of a channel, before it connects: the device's own network takes it, one that is not there does not. */
@RunWith(AndroidJUnit4::class)
class PutOnNetworkInstrumentedTest {
    private val connectivity =
        InstrumentationRegistry.getInstrumentation().context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Test
    fun theDevicesNetworkTakesTheSocket() {
        val active = connectivity.activeNetwork
        assumeTrue("the device is on no network", active != null)
        SocketChannel.open().use {
            it.configureBlocking(false)
            assertEquals(PutOn.TheNetwork, it.putOnNetwork(NetworkPin.Handle(active!!.networkHandle)))
        }
    }

    @Test
    fun aNetworkThatIsNotThereIsARefusalAndNeverTheDefaultRoute() =
        runBlocking {
            val binding = (AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May).on(NetworkPin.Handle(NOT_HERE))
            val client = TcpConnection.allocate(TcpConfig.client(TransportConfig.Default), binding)
            val thrown = assertFailsWith<TransportException> { client.open(Dial("192.0.2.1", 9)) }
            assertIs<TransportFailure.Connect.NoAllowedNetwork>(thrown.failure)
            client.close()
        }

    /** An interface's index is no network's handle: it is never tried as one. */
    @Test
    fun aPinOfAnotherPlatformIsRefused() {
        SocketChannel.open().use {
            assertEquals(NetworkRefusal.CannotChoose, assertIs<PutOn.Refused>(it.putOnNetwork(NetworkPin.Interface(1))).why)
        }
    }

    private companion object {
        /** `Network.getNetworkHandle` of network 65000: its number above the platform's marker. */
        const val NOT_HERE = (65_000L shl 32) or 0xcafed00dL
    }
}
