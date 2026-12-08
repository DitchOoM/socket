package com.ditchoom.socket.quic

/** Which [P256KeyPair] output was malformed, and what a well-formed one looks like. */
enum class KeyMaterialPart(
    val expected: String,
) {
    PublicKey("65 bytes starting 0x04 (SEC 1 uncompressed point)"),
    PrivateKey("32 bytes (big-endian scalar)"),
    Signature("a DER SEQUENCE of at most $P256_MAX_SIGNATURE_BYTES bytes"),
}
