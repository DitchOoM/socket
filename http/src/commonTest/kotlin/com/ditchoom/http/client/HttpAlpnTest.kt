package com.ditchoom.http.client

import kotlin.test.Test
import kotlin.test.assertEquals

class HttpAlpnTest {
    @Test
    fun theNamesAreTheRegisteredOnes() {
        assertEquals("h2", Http2Alpn.name)
        assertEquals("http/1.1", Http1Alpn.name)
    }
}
