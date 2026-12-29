@file:OptIn(InternalSocketApi::class, EngineApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.beside
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Node has no call that puts a socket on a network: it refuses, before a name is looked up. */
class NodeOnANetworkTests {
    @Test
    fun aSocketForAChosenNetworkIsRefused() =
        runTest {
            val binding = (AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May).on(NetworkPin.Interface(1))
            val client = TcpConnection.allocate(TcpConfig.client(TransportConfig.Default), binding)
            val thrown = assertFailsWith<TransportException> { client.open(Dial("name.invalid", 9)) }
            assertEquals(NetworkRefusal.CannotChoose, assertIs<TransportFailure.Connect.NoAllowedNetwork>(thrown.failure).why)
        }
}
