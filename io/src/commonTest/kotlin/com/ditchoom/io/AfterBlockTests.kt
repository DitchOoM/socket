package com.ditchoom.io

import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the end of a stream's block makes of its sending direction, for every end and whether its finish was asked for. */
@OptIn(InternalIoApi::class)
class AfterBlockTests {
    private val ends =
        listOf(WorkEnd.Returned, WorkEnd.NeverRan, WorkEnd.Cancelled(CancellationException()), WorkEnd.Threw(IllegalStateException()))

    @Test
    fun aFinishThatWasAskedForIsKeptHoweverTheBlockEnded() =
        assertEquals(List(ends.size) { SendAfterBlock.Finish }, ends.map { it.sendAfter(FinishAsked.Yes) })

    @Test
    fun withoutOneOnlyABlockThatReturnedFinishes() =
        assertEquals(
            listOf(SendAfterBlock.Finish, SendAfterBlock.Reset, SendAfterBlock.Reset, SendAfterBlock.Cut),
            ends.map { it.sendAfter(FinishAsked.No) },
        )
}
