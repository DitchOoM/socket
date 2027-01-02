@file:OptIn(InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.datagram.close
import kotlin.test.Test
import kotlin.test.assertEquals

/** A shared port is shared by the sockets that name it, and never handed to one that asks for any port. */
class SharedPortOfTheSystemTests {
    /** Linux hands a held port out again on the old order: 700 of a range of about 28,000 meet one all but certainly. */
    @Test
    fun noSharingLinkIsHandedAPortAnotherHolds() {
        val engine = JdkDatagramEngine(linkTestFactory)
        val open = ArrayList<Opened.Link>()
        try {
            repeat(700) {
                open +=
                    openOn(engine, LinkSpec.of(LinkBind.Group.of(GroupStack.V4).withSharing(GroupPort.Shared), NetworkBinding.DefaultRoute))
            }
            assertEquals(emptyMap(), open.groupingBy { it.local.port }.eachCount().filterValues { it > 1 })
        } finally {
            open.forEach { it.link.close() }
        }
    }
}
