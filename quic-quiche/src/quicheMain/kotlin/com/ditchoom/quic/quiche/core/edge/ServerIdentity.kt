package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.secure
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.tls.TlsIdentity

/**
 * Gives [config] the certificate chain and key of [identity], or answers the refusal with the reason ([QuicRefusal.Identity]). A serve
 * never goes on without an identity: its handshakes would all close with an internal error.
 *
 * No file is involved. quiche needs the bytes in native memory for the length of the call: a buffer that is native is read where it is, and
 * one that is not goes through a copy of [factory]'s that is wiped as it is freed. The password always goes through such a copy. What
 * BoringSSL parses the key into is its own, wiped when the config is freed.
 */
internal fun useIdentity(
    api: QuicheApi,
    config: QuicheConfig,
    identity: TlsIdentity,
    factory: BufferFactory,
): OptionVerdict {
    val fault =
        when (identity) {
            is TlsIdentity.Pem ->
                identity.chain.inNativeMemory(factory) { chain, chainLength ->
                    identity.privateKey.inNativeMemory(factory) { key, keyLength ->
                        api.configUsePemIdentity(config, chain, chainLength, key, keyLength)
                    }
                }
            is TlsIdentity.Pkcs12 ->
                identity.store.inNativeMemory(factory) { store, storeLength ->
                    identity.password.asCString(factory) { api.configUsePkcs12Identity(config, store, storeLength, it) }
                }
        }
    return if (fault == 0) OptionVerdict.Honoured else OptionVerdict.Refused(QuicRefusal.Identity(faultOf(fault)))
}

/** quiche's `IdentityFault` numbers. */
private fun faultOf(code: Int): TlsIdentityFault =
    when (code) {
        2 -> TlsIdentityFault.Incomplete
        3 -> TlsIdentityFault.WrongPassword
        4 -> TlsIdentityFault.UnsupportedKeyAlgorithm
        5 -> TlsIdentityFault.KeyDoesNotMatch
        else -> TlsIdentityFault.Unreadable
    }

/** Runs [use] with the address and the number of the remaining bytes, which it may read until it returns; the position does not move. */
internal inline fun <R> ReadBuffer.inNativeMemory(
    factory: BufferFactory,
    use: (address: Long, length: Int) -> R,
): R {
    val length = remaining()
    return when (val native = nativeMemoryAccess) {
        null -> {
            factory.wiped(length) { copy ->
                copyRemainingTo(copy)
                copy.resetForRead()
                use(addressOf(copy), length)
            }
        }
        else -> use(native.nativeAddress.toLong() + position(), length)
    }
}

/** Runs [use] with the address of the characters as UTF-8 and a NUL. No String is made of them: it could not be wiped. */
private inline fun <R> CharArray.asCString(
    factory: BufferFactory,
    use: (address: Long) -> R,
): R =
    factory.wiped(size * UTF8_BYTES_A_CHAR + 1) { copy ->
        writeUtf8(copy)
        copy.writeByte(0)
        copy.resetForRead()
        use(addressOf(copy))
    }

/** A character is at most three bytes in UTF-8; a surrogate pair is four, for two. */
private const val UTF8_BYTES_A_CHAR = 3

/**
 * The characters as UTF-8. A surrogate without its other half and a NUL are written as U+FFFD, which no store's password has: C reads up to
 * the first NUL, so a password with one would open the store of the part before it.
 */
private fun CharArray.writeUtf8(into: PlatformBuffer) {
    var i = 0
    // per-byte: a password of a few characters, encoded by hand so that no String of it stays in memory
    while (i < size) {
        val c = this[i++]
        val code =
            when {
                c.isHighSurrogate() && i < size && this[i].isLowSurrogate() ->
                    0x10000 + ((c.code - 0xD800) shl 10) +
                        (this[i++].code - 0xDC00)
                c.isSurrogate() || c == '\u0000' -> 0xFFFD
                else -> c.code
            }
        when {
            code < 0x80 -> into.writeByte(code.toByte())
            code < 0x800 -> {
                into.writeByte((0xC0 or (code shr 6)).toByte())
                into.writeByte((0x80 or (code and 0x3F)).toByte())
            }
            code < 0x10000 -> {
                into.writeByte((0xE0 or (code shr 12)).toByte())
                into.writeByte((0x80 or ((code shr 6) and 0x3F)).toByte())
                into.writeByte((0x80 or (code and 0x3F)).toByte())
            }
            else -> {
                into.writeByte((0xF0 or (code shr 18)).toByte())
                into.writeByte((0x80 or ((code shr 12) and 0x3F)).toByte())
                into.writeByte((0x80 or ((code shr 6) and 0x3F)).toByte())
                into.writeByte((0x80 or (code and 0x3F)).toByte())
            }
        }
    }
}

/** Memory of [length] bytes for [use], all of it wiped as it is freed. */
private inline fun <R> BufferFactory.wiped(
    length: Int,
    use: (PlatformBuffer) -> R,
): R {
    val room = maxOf(length, 1).bytes
    val copy = secure(maxAllocationBytes = room).allocate(room)
    try {
        return use(copy)
    } finally {
        copy.freeNativeMemory()
    }
}
