package com.ditchoom.sansio

import java.security.SecureRandom

/** One `SecureRandom`, which synchronises its own draws; the default of the JDK, or Conscrypt on Android. */
internal actual class SystemEntropy private actual constructor() {
    private val secure: SecureRandom = SecureRandom().also { it.nextInt() }

    actual fun nextInt(): Int = secure.nextInt()

    actual companion object {
        actual val shared: SystemEntropy = SystemEntropy()
    }
}
