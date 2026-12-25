package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportVersion
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** RFC 9114 section 4.3.1: a CONNECT for a session names its host once, in `:authority`. */
@OptIn(ExperimentalHttpApi::class)
class WebTransportRequestFieldsTest {
    private fun sent(vararg headers: Pair<String, String>): List<Pair<String, String>> {
        val fields = FieldList(BufferFactory.managed())
        for ((name, value) in headers) fields.add(FieldName(name), value)
        val built = requestFields(WebTransportRequest(Authority("good.test"), "/wt", headers = fields), WebTransportVersion.Draft17)
        return assertIs<RequestFields.Built>(built).fields.map { it.name to it.value }
    }

    @Test
    fun aHostAmongTheFieldsIsNotSentBesideTheAuthority() {
        val fields = sent("host" to "evil.test", "x-token" to "t", "Host" to "good.test")
        assertEquals("good.test", fields.single { it.first == ":authority" }.second)
        assertEquals(listOf("x-token" to "t"), fields.filter { !it.first.startsWith(':') })
    }
}
