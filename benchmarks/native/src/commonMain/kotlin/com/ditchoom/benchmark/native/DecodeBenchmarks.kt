package com.ditchoom.benchmark.native

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.Aad
import com.ditchoom.buffer.crypto.Aead
import com.ditchoom.buffer.crypto.AesGcmKey
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.aesGcm
import com.ditchoom.buffer.readText

/**
 * What a decode costs a byte, per [com.ditchoom.io.decode.DecodeCost] class, as a RELEASE binary runs it (a debug Kotlin/Native test
 * binary reads the same code 100 times slower). One op is one decode of [size] bytes: the mean op time over [size] is ns/B
 * (docs/perf-log.md, 2026-12-14). Not part of `all`; run by name: `--bench decodeParse65536,decodeCopy65536,...`.
 */
internal abstract class DecodeBench(
    name: String,
    protected val size: Int,
) : Bench(name, Kind.Latency) {
    override suspend fun tearDown() = Unit
}

/** What a generated codec does: reads fields (two ints and a long) one after another. */
internal class DecodeParse(
    size: Int,
) : DecodeBench("decodeParse$size", size) {
    private lateinit var source: PlatformBuffer
    private var sink = 0L

    override suspend fun setUp(config: Config) {
        source = BufferFactory.Default.allocate(size.bytes)
        repeat(size / 4) { source.writeInt(it * 31) }
        source.resetForRead()
    }

    override suspend fun op() {
        source.position(0)
        var left = size
        while (left >= 16) {
            sink += source.readInt()
            sink += source.readInt()
            sink += source.readLong()
            left -= 16
        }
    }
}

/** What a codec does that keeps its payload: moves it into memory of its own. */
internal class DecodeCopy(
    size: Int,
) : DecodeBench("decodeCopy$size", size) {
    private lateinit var source: PlatformBuffer
    private var kept: PlatformBuffer? = null

    override suspend fun setUp(config: Config) {
        source = BufferFactory.Default.allocate(size.bytes)
        repeat(size / 4) { source.writeInt(it * 31) }
        source.resetForRead()
    }

    override suspend fun op() {
        source.position(0)
        val own = BufferFactory.Default.allocate(size.bytes)
        own.write(source)
        own.resetForRead()
        kept = own
    }
}

/** A payload decoded to a string. */
internal class DecodeString(
    size: Int,
) : DecodeBench("decodeString$size", size) {
    private lateinit var source: PlatformBuffer
    private var length = 0

    override suspend fun setUp(config: Config) {
        source = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { source.writeByte(('a'.code + it % 26).toByte()) }
        source.resetForRead()
    }

    override suspend fun op() {
        source.position(0)
        length += source.readText(size).length
    }
}

/** What a decoder that decrypts does: AES-GCM open of [size] bytes of ciphertext, tag included. */
internal class DecodeAesGcm(
    size: Int,
) : DecodeBench("decodeAesGcm$size", size) {
    private val ops by lazy {
        (CryptoCapabilities.aesGcm as? Aead.Blocking)?.ops
            ?: error("this platform has no blocking AES-GCM in buffer-crypto")
    }
    private val key by lazy { AesGcmKey.of(BufferFactory.Default.wrap(ByteArray(16) { it.toByte() })) }
    private lateinit var cipher: ByteArray
    private val nonce = ByteArray(12) { (it + 1).toByte() }
    private val aad = ByteArray(8)
    private var opened = 0

    override suspend fun setUp(config: Config) {
        val plain = ByteArray(size) { (it * 7).toByte() }
        val sealed =
            ops.sealWithNonceBlocking(
                key,
                BufferFactory.Default.wrap(nonce),
                BufferFactory.Default.wrap(plain),
                Aad.Of(BufferFactory.Default.wrap(aad)),
            )
        cipher = sealed.readByteArray(sealed.remaining())
    }

    override suspend fun op() {
        opened +=
            ops
                .openWithNonceBlocking(
                    BufferFactory.Default.wrap(nonce),
                    BufferFactory.Default.wrap(cipher),
                    key,
                    Aad.Of(BufferFactory.Default.wrap(aad)),
                ).remaining()
    }
}

/** The decode-rate benchmarks: not part of `all`. */
internal val DECODE: List<() -> Bench> =
    listOf(1024, 65536).flatMap { size ->
        listOf<() -> Bench>({ DecodeParse(size) }, { DecodeCopy(size) }, { DecodeString(size) }, { DecodeAesGcm(size) })
    }
