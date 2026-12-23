@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a link says of itself, of bytes and of datagrams alike. */
class LinkInfoTest {
    private val room = LinkKey("room", 0)
    private val name = LinkKey("name", "nobody")

    @Test
    fun aFactThatWasNotStatedAnswersWhatItMeansUnsaid() {
        assertEquals(0, LinkInfo.Nothing[room])
        assertEquals("nobody", LinkInfo.ByteStream.with(room, 7)[name])
    }

    @Test
    fun aLayerAddsWhatItKnowsAndTheLinkBelowKeepsWhatItSaid() {
        val below = LinkInfo.ByteStream.with(room, 7).withRung(RungName("tcp"))
        val above = below.with(name, "peer").with(room, 5)
        assertEquals(7, below[room])
        assertEquals("nobody", below[name])
        assertEquals(5, above[room])
        assertEquals("peer", above[name])
        assertEquals(RungName("tcp"), above.rung)
        assertEquals("LinkInfo(tcp, room=5, name=peer)", above.toString())
    }

    /** Two facts of one name are two facts: a fact is known by its object. */
    @Test
    fun aFactIsKnownByItsObject() = assertEquals(0, LinkInfo.Nothing.with(LinkKey("room", 0), 7)[room])
}
