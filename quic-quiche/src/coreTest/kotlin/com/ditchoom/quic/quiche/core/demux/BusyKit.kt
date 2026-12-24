package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.testing.FixtureGiveBack
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.sansio.SystemEntropy

/**
 * quiche for a server that validates addresses, over the stub: it reads the token of a client Initial [BusyKit.initial] made,
 * and answers [retry] with a datagram a test reads back ([BusyKit.retried]): the new connection id and the token it carries.
 * Handshakes never complete unless a test sets [StubQuicheApi.established].
 */
internal class RetryingStub(
    val inner: StubQuicheApi = StubQuicheApi().apply { established = false },
) : QuicheApi by inner {
    override fun headerInfo(
        buf: Long,
        bufLen: Int,
        dcil: Int,
        versionOut: Long,
        typeOut: Long,
        scidOut: Long,
        scidLenOut: Long,
        dcidOut: Long,
        dcidLenOut: Long,
        tokenOut: Long,
        tokenLenOut: Long,
    ): Int {
        val dcidLen = UnsafeMemory.getByte(buf + DCID_LEN_AT).toInt() and 0xFF
        val scidLenAt = DCID_LEN_AT + 1 + dcidLen
        val scidLen = UnsafeMemory.getByte(buf + scidLenAt).toInt() and 0xFF
        val tokenLenAt = scidLenAt + 1 + scidLen
        val tokenLen = UnsafeMemory.getByte(buf + tokenLenAt).toInt() and 0xFF
        for (i in 0 until tokenLen) UnsafeMemory.putByte(tokenOut + i, UnsafeMemory.getByte(buf + tokenLenAt + 1 + i))
        UnsafeMemory.putLong(tokenLenOut, tokenLen.toLong())
        return 0
    }

    override fun retry(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        newScidAddr: Long,
        newScidLen: Int,
        tokenAddr: Long,
        tokenLen: Int,
        version: Int,
        outAddr: Long,
        outLen: Int,
    ): Int {
        UnsafeMemory.putByte(outAddr, RETRY_MARK)
        for (i in 0 until newScidLen) UnsafeMemory.putByte(outAddr + 1 + i, UnsafeMemory.getByte(newScidAddr + i))
        UnsafeMemory.putByte(outAddr + 1 + newScidLen, tokenLen.toByte())
        for (i in 0 until tokenLen) UnsafeMemory.putByte(outAddr + 2 + newScidLen + i, UnsafeMemory.getByte(tokenAddr + i))
        return 2 + newScidLen + tokenLen
    }

    companion object {
        const val DCID_LEN_AT = 5
        const val RETRY_MARK: Byte = 0x7E
    }
}

/** What a Retry told its client: the connection id to use from now on, and the token to present. */
internal class Retried(
    val newDcid: ByteArray,
    val token: ByteArray,
)

internal object BusyKit {
    /** A client Initial of [size] bytes to [dcid] that carries [token] (under 64 bytes, as the stub reads it). */
    fun initial(
        dcid: ByteArray,
        token: ByteArray = ByteArray(0),
        size: Int = 1_200,
    ): ByteArray {
        val out = ByteArray(size)
        var at = 0

        fun put(byte: Int) {
            out[at++] = byte.toByte()
        }
        put(0xC0)
        for (shift in intArrayOf(24, 16, 8, 0)) put(1 shr shift)
        put(dcid.size)
        for (b in dcid) put(b.toInt())
        put(8)
        repeat(8) { put(7) }
        put(token.size)
        for (b in token) put(b.toInt())
        val payload = size - at - 2
        put(0x40 or (payload shr 8))
        put(payload)
        return out
    }

    /** A 0-RTT packet to [dcid]: what a resuming client sends beside its Initial. */
    fun zeroRtt(dcid: ByteArray): ByteArray = initial(dcid, size = 600).also { it[0] = 0xD0.toByte() }

    /** A destination id no other of [tag] and [n] shares: eight bytes. */
    fun dcid(
        tag: Int,
        n: Int,
    ) = byteArrayOf(tag.toByte(), n.toByte(), (n shr 8).toByte(), 1, 2, 3, 4, 5)

    /** An address of its own: client number [n], which no other client shares. */
    fun host(
        n: Int,
        port: Int = 4000,
    ) = PathKey(family = 4, port = port, hi = 0L, lo = 0x0A000000L + n)

    /** An IPv6 address in the /64 numbered [net], host number [n]. */
    fun host6(
        net: Long,
        n: Long,
        port: Int = 4000,
    ) = PathKey(family = 6, port = port, hi = net, lo = n)

    /** The server of [bounds] that validates when busy, over a stub that reads and writes Retry. */
    fun rig(
        bounds: AdmissionBounds = AdmissionBounds(perPass = 64, inProgress = 64),
        validation: AddressValidation = ServerConfig(clocks = HandClock().clocks()).addressValidation,
        future: FutureTokens = FutureTokens.NotIssued,
        stub: RetryingStub = RetryingStub(),
        kernelBuffer: Int = 1_024,
        observe: com.ditchoom.sansio.Watch = com.ditchoom.sansio.Watch.Off,
        unencodable: Set<PathKey> = emptySet(),
    ): ServerRig {
        val tokens =
            Tokens.of(
                ServerConfig(addressValidation = validation, futureTokens = future, clocks = HandClock().clocks()),
                BufferPool.io,
                SystemEntropy.shared,
            )
        // The tokens take pooled runs: given back with the test.
        FixtureGiveBack.register { (tokens as? Tokens.Of)?.tokens?.free() }
        return ServerRig(
            stub,
            bounds = bounds,
            backlog = 4_096,
            tokens = tokens,
            kernelBuffer = kernelBuffer,
            observe = observe,
            unencodable = unencodable,
        )
    }

    /** The Retries the server sent to [client] so far, oldest first. */
    fun retried(
        rig: ServerRig,
        client: PathKey,
    ): List<Retried> =
        rig.io.sent
            .filter {
                it.bytes[0] == RetryingStub.RETRY_MARK &&
                    (it.target as? com.ditchoom.quic.quiche.SendTarget.ServerReply)?.to == client
            }.map { Retried(it.bytes.copyOfRange(1, 17), it.bytes.copyOfRange(18, 18 + (it.bytes[17].toInt() and 0xFF))) }

    /** Client [client] sends a first Initial; the pass runs; and, if the server answered with a Retry, the client answers it. */
    fun hello(
        rig: ServerRig,
        client: PathKey,
        seed: Int,
        at: Long = rig.clock.at.value,
    ) {
        rig.io.arrive(initial(dcid(0x22, seed)), client)
        rig.pass(at)
    }

    /** [count] clients, each from an address of its own (from [base] on), each in with a token when the server asked for one. */
    fun fill(
        rig: ServerRig,
        base: Int,
        count: Int,
    ) {
        repeat(count) { n ->
            val client = host(base + n)
            hello(rig, client, seed = base + n)
            if (retried(rig, client).isNotEmpty()) answer(rig, client)
        }
    }

    /** Client [client] answers the latest Retry it got, with the token and the new id. */
    fun answer(
        rig: ServerRig,
        client: PathKey,
        at: Long = rig.clock.at.value,
    ) {
        val retry = retried(rig, client).last()
        rig.io.arrive(initial(retry.newDcid, retry.token), client)
        rig.pass(at)
    }
}
