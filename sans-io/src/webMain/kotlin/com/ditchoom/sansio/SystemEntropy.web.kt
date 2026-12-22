package com.ditchoom.sansio

// The Web Crypto source of a browser, Node 19+ and Wasm hosts; Node before it has `crypto.randomFillSync`. No other source is tried.
private fun hasWebCrypto(): Boolean = js("typeof globalThis.crypto !== 'undefined' && !!globalThis.crypto.getRandomValues")

private fun webCryptoInt(): Int = js("(function () { var a = new Int32Array(1); globalThis.crypto.getRandomValues(a); return a[0]; })()")

// `process.getBuiltinModule` reads Node's module from an ES module, which has no `require`; `require` answers a CommonJS build on a Node without it.
private fun nodeCryptoInt(): Int =
    js(
        "(function () { var a = new Int32Array(1); var p = globalThis.process; var name = 'crypto';" +
            " var c = p && typeof p.getBuiltinModule === 'function' ? p.getBuiltinModule(name) : require(name);" +
            " c.randomFillSync(a); return a[0]; })()",
    )

private fun drawInt(): Int = if (hasWebCrypto()) webCryptoInt() else nodeCryptoInt()

/** `crypto.getRandomValues`: the platform's CSPRNG. */
@InternalSansIoApi
public actual class SystemEntropy private actual constructor() {
    public actual fun nextInt(): Int = drawInt()

    public actual fun nextLong(): Long = (drawInt().toLong() shl Int.SIZE_BITS) or (drawInt().toLong() and 0xFFFFFFFFL)

    public actual companion object {
        public actual val shared: SystemEntropy = SystemEntropy()

        public actual fun unshared(): SystemEntropy = shared
    }
}
