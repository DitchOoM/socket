package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.withPosixPemFiles

internal actual suspend fun <R> withOwnerOnlyPemFiles(
    certificatePem: ReadBuffer,
    privateKeyPem: ReadBuffer,
    block: suspend (QuicTlsConfig) -> R,
): R = withPosixPemFiles(certificatePem, privateKeyPem, block)
