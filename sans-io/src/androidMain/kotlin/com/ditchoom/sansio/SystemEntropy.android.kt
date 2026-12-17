package com.ditchoom.sansio

import java.security.NoSuchAlgorithmException
import java.security.SecureRandom

/**
 * One `SecureRandom` of its own, which synchronises its draws.
 *
 * The JDK's `DRBG` (NIST SP 800-90A) reads its seed once, when first used, and is then pure computation, where the default
 * `NativePRNG` re-reads `/dev/urandom` whenever its buffer is spent or 100 ms old: a file read on whichever thread draws, which
 * for a server is its receive loop. Android has no `DRBG`; its default is Conscrypt over BoringSSL's `RAND_bytes`, which does no
 * file I/O. The first draw, which seeds, is made when this is created.
 */
@InternalSansIoApi
public actual class SystemEntropy private actual constructor() {
    private val secure: SecureRandom = seededSecureRandom()

    public actual fun nextInt(): Int = secure.nextInt()

    public actual fun nextLong(): Long = secure.nextLong()

    public actual companion object {
        public actual val shared: SystemEntropy = SystemEntropy()

        public actual fun unshared(): SystemEntropy = SystemEntropy()

        private fun seededSecureRandom(): SecureRandom {
            val random =
                try {
                    SecureRandom.getInstance("DRBG")
                } catch (e: NoSuchAlgorithmException) {
                    SecureRandom()
                }
            random.nextLong()
            return random
        }
    }
}
