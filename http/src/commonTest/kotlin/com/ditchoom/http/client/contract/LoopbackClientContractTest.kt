@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.testkit.client.HttpClientContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/** The same rows over the platform's own sockets on loopback. */
abstract class LoopbackClientContract(
    private val version: HttpVersion,
) : NetworkClientContract(version) {
    override fun row(run: suspend HttpClientContract.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { contract(ScriptNet.Loopback).run() } }

    override fun bytes(run: suspend NetworkClientRig.() -> Unit) =
        runTest { withContext(Dispatchers.Default) { NetworkClientRig(version, ScriptNet.Loopback).run() } }
}

class Http11LoopbackContractTest : LoopbackClientContract(HttpVersion.Http11)

class Http2LoopbackContractTest : LoopbackClientContract(HttpVersion.Http2)
