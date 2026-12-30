package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A server takes its certificate and key from memory, whichever memory it is, and reads them once. One whose identity cannot be used is
 * not bound: the serve is refused with the reason, and never listens to close every handshake with an internal error.
 */
class CoreServerIdentityTests {
    private val good = assertIs<TlsIdentity.Pem>(platformTlsConfig().identity)
    private val clock = RealClock(RealTime.LoopbackSocket)

    private suspend fun refusal(identity: TlsIdentity): QuicRefusal {
        val serve =
            serveQuicOnCore(
                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                QuicTlsConfig.of(identity),
                QuicServerOptions.Default,
                memory = leakedMemory(),
            ) { }
        return assertIs<QuicServe.Refused>(serve, "a serve with an unusable identity is refused, not bound").refusal
    }

    /** The bytes of [from] in memory of [factory], after [before] bytes that are not part of it. */
    private fun copied(
        from: ReadBuffer,
        factory: BufferFactory,
        before: Int = 0,
    ): PlatformBuffer =
        factory.allocate((from.remaining() + before).bytes).apply {
            repeat(before) { writeByte('x'.code.toByte()) }
            write(from.slice())
            resetForRead()
            position(before)
        }

    /** Binds with the chain and key in memory of [factory], wipes both, and then connects: the bind kept neither buffer. */
    private fun servesFrom(factory: BufferFactory) =
        recordedBlocking {
            val chain = copied(good.chain, factory, before = 7)
            val key = copied(good.privateKey, factory, before = 3)
            withCoreServer(clock, tls = QuicTlsConfig.of(TlsIdentity.pem(chain, key)), onConnection = { it.settledPublic() }) { server ->
                assertEquals(7, chain.position(), "the bind does not move the chain")
                assertEquals(3, key.position(), "the bind does not move the key")
                for (buffer in listOf(chain, key)) for (i in 0 until buffer.limit()) buffer.set(i, 0.toByte())
                val client = connectCore(clock, server.port, loops = clock.loops)
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun aServerServesFromNativeMemoryAndKeepsNeitherBuffer() = servesFrom(BufferFactory.deterministic())

    @Test
    fun aServerServesFromManagedMemoryAndKeepsNeitherBuffer() = servesFrom(BufferFactory.managed())

    @Test
    fun anIdentityWithNoCertificateIsIncomplete() =
        recordedBlocking {
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity(TlsIdentityFault.Incomplete),
                refusal(TlsIdentity.pem(good.privateKey, good.privateKey)),
            )
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity(TlsIdentityFault.Incomplete),
                refusal(TlsIdentity.pem(ReadBuffer.EMPTY_BUFFER, good.privateKey)),
            )
        }

    @Test
    fun anIdentityWithNoKeyIsIncomplete() =
        recordedBlocking {
            assertEquals<QuicRefusal>(QuicRefusal.Identity(TlsIdentityFault.Incomplete), refusal(TlsIdentity.pem(good.chain, good.chain)))
        }

    @Test
    fun aStoreThatIsNotOneIsUnreadable() =
        recordedBlocking {
            val text = BufferFactory.Default.allocate(64.bytes)
            text.writeText("this is no PKCS#12 store")
            text.resetForRead()
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity(TlsIdentityFault.Unreadable),
                refusal(TlsIdentity.pkcs12(text, "password".toCharArray())),
            )
        }
}
