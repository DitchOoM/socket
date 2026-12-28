@file:OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.tcp.edge.FakePairs
import com.ditchoom.tcp.testkit.contract.TcpByteLinkContract
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.coroutines.CoroutineContext

/**
 * A socket's link is held to the rules every [com.ditchoom.io.ByteLink] keeps, on every platform that has sockets: the same suite the
 * file link and the in-memory link pass, run through `:tcp-testkit`. The peer is this library's own accepted connection on loopback,
 * speaking through the same link type.
 */
class TcpByteLinkContractTests : TcpByteLinkContract(pairs, { ByteStreamLink(it) }) {
    private companion object {
        val pairs = LoopbackPairs(tls = false)
    }
}

/** The fake network's connections, on the test's own clock: held to the same, but that its link takes a copy of whatever crosses it. */
class FakeNetworkByteLinkContractTests : TcpByteLinkContract(FakePairs(BufferFactory.Default), { ByteStreamLink(it) }) {
    override val copiesAllowed: Int get() = Int.MAX_VALUE

    override suspend fun elsewhere(): CoroutineContext =
        StandardTestDispatcher(checkNotNull(currentCoroutineContext()[TestCoroutineScheduler]) { "not in a test" })
}
