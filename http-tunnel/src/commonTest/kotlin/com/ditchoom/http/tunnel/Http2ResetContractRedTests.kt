package com.ditchoom.http.tunnel

import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.tunnel.testkit.Http2TunnelRigs
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.testkit.MemoryStream
import com.ditchoom.io.testkit.MemoryStreamCode
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.ResettablePair
import com.ditchoom.io.testkit.contract.ResettableSendStreamContract
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertIs

/** Both ends of the h2 tunnel as one type, so the shared contract can run on today's h2 reset. RED: HTTP/2's reset ends both directions. */
internal class Side(
    private val base: BidiStream,
    private val onReset: (H2StreamCode) -> Unit,
) : BidiStream by base,
    ResettableSendStream<H2StreamCode> {
    override fun reset(code: H2StreamCode) = onReset(code)
}

private object Factory : ContractFactory<ResettablePair<H2StreamCode, Side>> {
    private val rigs = Http2TunnelRigs()

    override suspend fun create(): ResettablePair<H2StreamCode, Side> =
        coroutineScope {
            val rig = rigs.create()
            val opening = async { rig.opener.open(rig.request) }
            val server = rig.peer.accept()
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream

            @Suppress("UNCHECKED_CAST")
            val client = stream as ResettableSendStream<H2StreamCode>
            ResettablePair(
                Side(stream) { client.reset(it) },
                Side(server) { (server as MemoryStream).reset(MemoryStreamCode(it.code.wire)) },
            ) { H2StreamCode(H2Code.decode(it)) }
        }

    override suspend fun dispose() = rigs.dispose()
}

class Http2ResetContractRedTests : ResettableSendStreamContract<H2StreamCode, Side>(Factory)
