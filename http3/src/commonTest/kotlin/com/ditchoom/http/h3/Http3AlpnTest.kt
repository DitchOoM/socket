package com.ditchoom.http.h3

import kotlin.test.Test
import kotlin.test.assertEquals

class Http3AlpnTest {
    @Test
    fun theNameIsTheRegisteredOne() = assertEquals("h3", Http3Alpn.name)
}
