package com.ditchoom.tcp

/** How many bytes a write took: the plaintext a TLS record holds, or the ciphertext it became. */
@JvmInline
internal value class BytesWritten(
    val count: Int,
)
