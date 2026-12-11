package com.ditchoom.quic.quiche.core.udp

import kotlin.test.Test
import kotlin.test.assertEquals

/** [DescriptorCell]: a descriptor is closed once, and a closed cell never touches the number it held again. */
class DescriptorCellTests {
    @Test
    fun aSecondCloseClosesNothing() {
        val cell = DescriptorCell(7)
        val closed = ArrayList<Int>()
        cell.close { closed.add(it) }
        cell.close { closed.add(it) }
        assertEquals(listOf(7), closed)
    }

    @Test
    fun aReplaceAfterTheCloseNeverReachesTheOldNumber() {
        val cell = DescriptorCell(7)
        cell.close { }
        var swapped = 0
        assertEquals(
            Quiesced.WasClosed,
            cell.replace {
                swapped++
                Swapped.To(9)
            },
        )
        assertEquals(0, swapped)
        assertEquals(Unit, cell.use({ error("a call on a closed cell") }, { Unit }, { Unit }))
    }

    @Test
    fun aCellClosedByAReplaceThatCouldNotReopenIsNotClosedAgain() {
        val cell = DescriptorCell(7)
        cell.replace { Swapped.Gone }
        var closes = 0
        cell.close { closes++ }
        assertEquals(0, closes)
    }

    @Test
    fun aRetiredCellWithNoCallInFlightClosesAtOnce() {
        val closed = ArrayList<Int>()
        val cell = DescriptorCell(7) { closed.add(it) }
        cell.retire()
        assertEquals(listOf(7), closed)
        assertEquals("closed", cell.use({ "called" }, { "replacing" }, { "closed" }))
    }

    @Test
    fun aCellRetiredUnderACallClosesWhenThatCallLeavesNotBefore() {
        val closed = ArrayList<Int>()
        val cell = DescriptorCell(7) { closed.add(it) }
        cell.use(
            call = {
                cell.retire()
                assertEquals(emptyList(), closed, "the retire did not wait, and closed nothing under the call")
                assertEquals("closed", cell.use({ "called" }, { "replacing" }, { "closed" }), "no call enters a retired cell")
            },
            replacing = { error("not replacing") },
            closed = { error("not closed") },
        )
        assertEquals(listOf(7), closed, "the last call out closed it")
    }

    @Test
    fun aCellRetiredUnderTwoCallsClosesOnceWhenTheLastLeaves() {
        val closed = ArrayList<Int>()
        val cell = DescriptorCell(7) { closed.add(it) }
        cell.use({
            cell.use({
                cell.retire()
                cell.retire()
            }, { }, { })
            assertEquals(emptyList(), closed, "one call is still inside")
        }, { }, { })
        assertEquals(listOf(7), closed)
    }

    @Test
    fun aClosedCellRetiresNothingAndARetiredOneClosesNothingMore() {
        val retired = ArrayList<Int>()
        val closedFirst = DescriptorCell(7) { retired.add(it) }
        closedFirst.close { }
        closedFirst.retire()
        assertEquals(emptyList(), retired)
        val retiredFirst = DescriptorCell(8) { retired.add(it) }
        retiredFirst.retire()
        var closes = 0
        retiredFirst.close { closes++ }
        assertEquals(Quiesced.WasClosed, retiredFirst.replace { Swapped.To(9) })
        assertEquals(listOf(8), retired)
        assertEquals(0, closes)
    }
}
