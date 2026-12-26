package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AppleMissingNameTests {
    /**
     * On a host with one address family too (GitHub's Macs have no IPv6): the resolver hears from each family it asked, so it knows that
     * nothing more comes, but not why there is no address. `.invalid` (RFC 6761) is answered on the host, without a network.
     */
    @Test
    fun aNameThatDoesNotExistIsUnexplainedAndNotTimedOut() =
        runBlocking {
            val answer = HostResolver.platform().resolve(assertIs<Host.Name>(Host("this.host.does.not.exist.invalid")))
            assertEquals(ResolveFailure.Unexplained, assertIs<Resolution.Failed>(answer).why)
        }
}
