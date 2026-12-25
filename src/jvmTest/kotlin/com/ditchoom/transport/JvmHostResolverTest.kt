package com.ditchoom.transport

import com.ditchoom.address.Host
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals

/** RFC 1034 section 3.1: the dot that ends an absolute name reaches the system's resolver, which then tries no search domain. */
class JvmHostResolverTest {
    @Test
    fun theSystemIsAskedForTheNameAsWritten() {
        val asked = ArrayList<String>()
        val resolver =
            jvmHostResolver { name ->
                asked += name
                arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }
        runBlocking {
            resolver.resolve(Host("Example.test.") as Host.Name)
            resolver.resolve(Host("example.test") as Host.Name)
        }
        assertEquals(listOf("example.test.", "example.test"), asked)
    }
}
