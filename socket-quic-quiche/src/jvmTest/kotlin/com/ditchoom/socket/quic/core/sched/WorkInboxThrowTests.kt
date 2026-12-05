package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.loop.InboxItem
import com.ditchoom.socket.loop.WorkInbox
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * [WorkInbox] when running an item throws: what a drain took and had not run yet stays queued, ahead of what was pushed
 * since, and a shut tells every item though one of them threw. A loop's placement queued behind a failing item is so
 * told the loop's end, and its connection released.
 */
class WorkInboxThrowTests {
    private class Item(
        val name: String,
    ) : InboxItem<Item>() {
        override fun self() = this
    }

    @Test
    fun whatADrainTookAndDidNotRunStaysQueuedAheadOfWhatCameAfter() =
        recordedBlocking {
            val inbox = WorkInbox<Item, ConnEnd>()
            for (name in listOf("first", "throws", "third", "fourth")) inbox.push(Item(name))
            val planted = IllegalStateException("planted in a run")
            val ran = ArrayList<String>()
            val thrown =
                assertFailsWith<IllegalStateException> {
                    inbox.drain {
                        ran += it.name
                        if (it.name == "throws") {
                            inbox.push(Item("pushed while running"))
                            throw planted
                        }
                    }
                }
            assertSame(planted, thrown)
            inbox.drain { ran += it.name }
            assertEquals(
                listOf("first", "throws", "third", "fourth", "pushed while running"),
                ran,
                "a run threw: what the drain took after it was dropped, or ran out of its order",
            )
        }

    @Test
    fun aShutTellsEveryItemThoughOneThrewAndTheThrowGoesOn() =
        recordedBlocking {
            val inbox = WorkInbox<Item, ConnEnd>()
            for (name in listOf("first", "throws", "last")) inbox.push(Item(name))
            val planted = IllegalStateException("planted in a gone")
            val told = ArrayList<String>()
            val thrown =
                assertFailsWith<IllegalStateException> {
                    inbox.shut(ConnEnd.Released) {
                        told += it.name
                        if (it.name == "throws") throw planted
                    }
                }
            assertSame(planted, thrown, "the failure goes on to the shut's caller")
            assertEquals(listOf("first", "throws", "last"), told, "an item after a failing one was never told the end")
        }
}
