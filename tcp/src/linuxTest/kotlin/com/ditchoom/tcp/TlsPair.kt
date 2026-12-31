@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.LocalStall
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Memory that is freed by hand, each buffer counted: how many are out. */
internal class CountedMemory(
    private val inner: BufferFactory = BufferFactory.deterministic(),
) : BufferFactory by inner {
    private val made = AtomicInt(0)
    private val freed = AtomicInt(0)
    val taken: Int get() = made.load()
    val out: Int get() = made.load() - freed.load()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        made.addAndFetch(1)
        return Counted(inner.allocate(size, byteOrder))
    }

    private inner class Counted(
        private val under: PlatformBuffer,
    ) : PlatformBuffer by under,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = under

        override fun freeNativeMemory() {
            check(freed.addAndFetch(1) <= made.load()) { "freed more often than made" }
            under.freeNativeMemory()
        }
    }
}

/** One end's wire: what it sends the other receives, in pieces of [cutAt] bytes. No socket and no thread of its own. */
internal class MemoryWire(
    private val memory: ReadBufferSource,
    private val cutAt: Int,
) : TlsWire {
    val arriving = Channel<ByteArray>(Channel.UNLIMITED)
    lateinit var other: MemoryWire

    /** What each send may wait at most, in order. */
    val sendsWithin = ArrayList<Duration>()

    /** What a send does before its bytes go: false, and they do not go whole. */
    var beforeSend: suspend () -> Boolean = { true }
    var beforeReceive: (Duration) -> Unit = { }
    var changed: (ByteArray) -> ByteArray = { it }
    var cuts = 0
    private var again: PlatformBuffer? = null

    override suspend fun receive(within: Duration): PlatformBuffer {
        again?.let {
            again = null
            return it
        }
        beforeReceive(within)
        val bytes = arriving.receiveCatching().getOrNull() ?: throw TransportException(TransportFailure.Closed.EndUnconfirmed)
        val into = memory.takeRaw(bytes.size.bytes)
        into.resetForWrite()
        for (b in bytes) into.writeByte(b)
        into.resetForRead()
        return into
    }

    override fun giveBack(bytes: PlatformBuffer) = memory.giveBackRaw(bytes)

    override fun putBack(bytes: PlatformBuffer) {
        again = bytes
    }

    override suspend fun send(
        sealed: PlatformBuffer,
        within: Duration,
    ): Written {
        sendsWithin += within
        if (!beforeSend()) return Written.passed(left = 1)
        val count = sealed.remaining()
        val all = changed(ByteArray(sealed.remaining()) { sealed.readByte() })
        for (at in all.indices step cutAt) other.arriving.send(all.copyOfRange(at, minOf(at + cutAt, all.size)))
        return Written.whole(count)
    }

    override fun stall(): LocalStall = LocalStall.Unsupported

    override suspend fun <T : Any> unlessClosed(wait: suspend () -> T): T = wait()

    override fun apart(send: suspend () -> Unit) {
        CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) { send() }
    }

    override fun cut() {
        cuts++
        other.arriving.close()
    }
}

/** A client and a server that share no socket: only their records meet. */
internal class TlsPair(
    cutAt: Int = Int.MAX_VALUE,
    private val factory: BufferFactory = BufferFactory.deterministic(),
    val clock: HandClock = HandClock(),
    clientTls: TlsConfig = TlsConfig.Insecure,
    serverTls: TlsServerConfig = testServerTls(),
) {
    val memory =
        ReadBufferSource(
            TcpConfig.client(TransportConfig.Default.withBufferFactory(factory)),
            WhenQuiet.GivesBack(clock, Dispatchers.Unconfined),
        )
    val clientWire = MemoryWire(memory, cutAt)
    val serverWire = MemoryWire(memory, cutAt)
    private val shared = LinuxServerTls.of(serverTls)
    val clientSide = OurDirection()

    init {
        clientWire.other = serverWire
        serverWire.other = clientWire
    }

    val clientEnd: LinuxTlsEnd = LinuxTlsEnd.Client.to(Dial("localhost", 443), clientTls, LinuxTlsContexts())
    val serverEnd: LinuxTlsEnd = LinuxTlsEnd.Server.of(shared, factory)
    val client: LinuxTlsRecords = records(clientEnd, clientWire, clientSide)
    val server: LinuxTlsRecords = records(serverEnd, serverWire, OurDirection())

    private fun records(
        end: LinuxTlsEnd,
        wire: TlsWire,
        direction: OurDirection,
    ) = LinuxTlsRecords(end, wire, memory, TransportConfig.Default.io.readBufferSize, clock, direction, Duration.INFINITE)

    suspend fun shakeHands() =
        coroutineScope {
            launch { server.handshake() }
            client.handshake()
        }

    /** The next [count] bytes this end's peer sent. */
    suspend fun LinuxTlsRecords.take(
        count: Int,
        timeout: Duration = Duration.INFINITE,
    ): ByteArray {
        val got = ByteArray(count)
        var at = 0
        while (at < count) {
            val plain = read(timeout)
            while (plain.hasRemaining()) got[at++] = plain.readByte()
            memory.giveBackRaw(plain as PlatformBuffer)
        }
        return got
    }

    /** Whether the library's state is freed: the connection held what the server shares, and nobody else does now. */
    fun sharedIsHeldByTheServersConnection(): Boolean {
        shared.release()
        return shared.hold().also { if (it) shared.release() }
    }

    fun release() {
        client.release()
        server.release()
        memory.close()
    }
}
