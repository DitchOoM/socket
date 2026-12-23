package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertEquals

/** The one order of bind and share, for every engine that sets the options itself ([bindShared]). */
class SharedBindOrderTests {
    private enum class Step { Shared, Bound }

    private fun stepsFor(port: Int): List<Step> = buildList { bindShared(port, share = { add(Step.Shared) }, bind = { add(Step.Bound) }) }

    @Test
    fun aPortTheSystemPicksIsSharedOnceItIsPickedAndANamedOneBeforeTheBind() {
        assertEquals(listOf(Step.Bound, Step.Shared), stepsFor(0))
        assertEquals(listOf(Step.Shared, Step.Bound), stepsFor(5353))
    }
}
