@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.buffer.bytes
import com.ditchoom.io.BidiStream
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.MemoryStream
import com.ditchoom.io.testkit.MemoryStreamCode
import com.ditchoom.io.testkit.memoryStreamPair
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * An HTTP/1.1 server on a [ScriptedLink] (RFC 9110 sections 7.8 and 9.3.6): it reads the request head, answers 101 (naming the
 * `Upgrade` protocol asked for) or, for CONNECT, 200, and from then on the link's bytes are the tunnel's, both ways.
 */
public class Http1Peer(
    private val link: ScriptedLink,
    private val scope: CoroutineScope,
) : TunnelPeer {
    override var request: String = ""
        private set

    private var tunnel: MemoryStream? = null

    private suspend fun readHead(): String {
        val head = StringBuilder()
        while (!head.contains("\r\n\r\n")) {
            val taken = link.clientWrites.receiveCatching()
            if (taken.isClosed) return head.toString()
            when (val step = taken.getOrThrow()) {
                is ScriptedLink.Written.Bytes -> head.append(step.bytes.readText(step.bytes.remaining()))
                ScriptedLink.Written.Finished, ScriptedLink.Written.Aborted -> return head.toString()
            }
        }
        request = head.toString()
        return request
    }

    override suspend fun accept(): BidiStream {
        val head = readHead()
        val line = head.lineSequence().first()
        val protocol =
            head
                .lineSequence()
                .firstOrNull { it.startsWith("upgrade:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
        link.peerSends(
            if (line.startsWith("CONNECT")) {
                "HTTP/1.1 200 Connection Established\r\n\r\n"
            } else {
                "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: $protocol\r\n\r\n"
            },
        )
        val (ours, theirs) = memoryStreamPair()
        tunnel = ours
        // Bytes that followed the head in the same read are the tunnel's: this peer reads whole heads only, so none did.
        scope.launch { intoTunnel(ours) }
        scope.launch { outOfTunnel(ours) }
        return theirs
    }

    // The client's bytes, into the server's end of the tunnel.
    private suspend fun intoTunnel(ours: MemoryStream) {
        while (true) {
            val taken = link.clientWrites.receiveCatching()
            if (taken.isClosed) return
            when (val step = taken.getOrThrow()) {
                is ScriptedLink.Written.Bytes -> ours.write(step.bytes)
                ScriptedLink.Written.Finished -> ours.closeWrite()
                ScriptedLink.Written.Aborted -> ours.reset(MemoryStreamCode(0))
            }
        }
    }

    // What the server writes into the tunnel, onto the link.
    private suspend fun outOfTunnel(ours: MemoryStream) {
        val end = ours.readEach { link.peerSends(readString()) }
        if (end === End.PeerFinished) link.peerFinishes() else link.peerResets()
    }

    override suspend fun refuse(status: Int) {
        readHead()
        val text = BufferFactory.managed().allocate(64.bytes)
        text.writeText("HTTP/1.1 $status Declined\r\nContent-Length: 0\r\n\r\n")
        text.resetForRead()
        link.peerSends(text)
    }

    override fun reset() = link.peerResets()

    override fun lose() = link.peerLoses(LossKind.Other)
}
