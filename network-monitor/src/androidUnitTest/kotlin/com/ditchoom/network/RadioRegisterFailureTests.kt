package com.ditchoom.network

import org.junit.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Which `requestNetwork` failures a radio request answers as too many requests, and which it rethrows unchanged. */
class RadioRegisterFailureTests {
    @Test
    fun androidsHiddenTooManyRequestsExceptionIsTooManyRequests() {
        val thrown = RuntimeException("Too many NetworkRequests filed")
        assertSame(RegisterFailure.TooManyRequests, registerFailureOf(thrown, "android.net.ConnectivityManager\$TooManyRequestsException"))
    }

    @Test
    fun anyOtherRuntimeExceptionIsRethrownUnchanged() {
        val thrown = IllegalStateException("something else")
        assertSame(thrown, assertIs<RegisterFailure.Other>(registerFailureOf(thrown)).thrown)
    }
}
