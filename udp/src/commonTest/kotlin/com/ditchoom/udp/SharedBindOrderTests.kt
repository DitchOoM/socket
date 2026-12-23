package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertEquals

/** The one order of bind and share, for every engine that sets the options itself ([bindShared]). */
class SharedBindOrderTests {
    private enum class Step { Shared, Bound }

    private fun stepsFor(
        port: Int,
        picked: PickedPort,
    ): List<Step> = buildList { bindShared(port, picked, share = { add(Step.Shared) }, bind = { add(Step.Bound) }) }

    @Test
    fun aPortTheSystemPicksIsSharedWhenItsSystemTakesItAndANamedOneBeforeTheBind() {
        assertEquals(listOf(Step.Bound, Step.Shared), stepsFor(0, PickedPort.SharedOnceBound))
        assertEquals(listOf(Step.Shared, Step.Bound), stepsFor(0, PickedPort.SharedBeforeTheBind))
        for (picked in PickedPort.entries) assertEquals(listOf(Step.Shared, Step.Bound), stepsFor(5353, picked))
    }
}
