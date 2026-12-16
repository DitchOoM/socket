package com.ditchoom.sansio

// The Web Crypto source of a browser, Node 19+ and Wasm hosts; Node before it has `crypto.randomFillSync`. No other source is tried.
private fun hasWebCrypto(): Boolean = js("typeof globalThis.crypto !== 'undefined' && !!globalThis.crypto.getRandomValues")

private fun webCryptoInt(): Int = js("(function () { var a = new Int32Array(1); globalThis.crypto.getRandomValues(a); return a[0]; })()")

private fun nodeCryptoInt(): Int = js("(function () { var a = new Int32Array(1); require('crypto').randomFillSync(a); return a[0]; })()")

private fun drawInt(): Int = if (hasWebCrypto()) webCryptoInt() else nodeCryptoInt()

/** `crypto.getRandomValues`: the platform's CSPRNG. */
internal actual class SystemEntropy private actual constructor() {
    actual fun nextInt(): Int = drawInt()

    actual companion object {
        actual val shared: SystemEntropy = SystemEntropy()
    }
}
