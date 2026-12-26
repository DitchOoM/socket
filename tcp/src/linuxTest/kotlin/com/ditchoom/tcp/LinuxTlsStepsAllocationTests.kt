package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A message sealed by one end and opened by the other makes no object in the TLS steps, whatever its size. */
class LinuxTlsStepsAllocationTests {
    @Test
    fun aMessageSealedAndOpenedMakesNoObject() {
        val native = BufferFactory.deterministic()
        val shared = LinuxServerTls.of(testServerTls())
        val clientEnd = LinuxTlsEnd.Client.to(Dial("localhost", 443), TlsConfig.Insecure, LinuxTlsContexts())
        val serverEnd = LinuxTlsEnd.Server.of(shared, native)
        val client = LinuxTlsSteps(clientEnd)
        val server = LinuxTlsSteps(serverEnd)
        val (toServer, toClient) = List(2) { native.allocate(ROOM.bytes) }
        shakeHands(client, server, toServer, toClient)
        val plain = native.allocate(ROOM.bytes)
        for (size in listOf(64, 40_000)) {
            val message = native.allocate(size.bytes)
            message.position(size)
            message.resetForRead()
            val made =
                fewestObjects(OPS) {
                    toServer.resetForWrite()
                    var sealed = 0
                    while (sealed < size) sealed += client.seal(message, sealed, size - sealed, toServer)
                    toServer.resetForRead()
                    plain.resetForWrite()
                    check(server.open(toServer, plain) == TlsStep.NeedsBytes)
                    check(plain.position() == size)
                }
            println("[tls steps allocation] $made objects over $OPS messages of $size bytes")
            assertTrue(made <= SLACK, "$OPS messages of $size bytes made $made objects")
            message.freeNativeMemory()
        }
        listOf(toServer, toClient, plain).forEach { it.freeNativeMemory() }
        clientEnd.free()
        serverEnd.free()
        shared.release()
    }

    private fun shakeHands(
        client: LinuxTlsSteps,
        server: LinuxTlsSteps,
        toServer: PlatformBuffer,
        toClient: PlatformBuffer,
    ) {
        toClient.resetForRead()
        var clientAt = client.handshake(toClient, toServer)
        var serverAt = TlsStep.NeedsBytes
        while (clientAt != TlsStep.Done || serverAt != TlsStep.Done) {
            toServer.resetForRead()
            toClient.resetForWrite()
            serverAt = server.handshake(toServer, toClient)
            toClient.resetForRead()
            toServer.resetForWrite()
            if (clientAt != TlsStep.Done) clientAt = client.handshake(toClient, toServer)
        }
        assertEquals(0, toServer.position(), "nothing is left to send")
    }

    private companion object {
        const val OPS = 1_000
        const val ROOM = 64 * 1024

        /** What the counting itself makes, far below one object a message. */
        const val SLACK = 200L
    }
}
