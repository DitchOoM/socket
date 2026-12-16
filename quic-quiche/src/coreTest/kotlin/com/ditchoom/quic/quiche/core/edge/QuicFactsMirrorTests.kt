package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.PathMoveStep
import com.ditchoom.quic.quiche.core.conn.PathMark
import kotlin.test.Test
import kotlin.test.assertEquals

/** A fact's step is told by the core's mark's ordinal, so the two lists must name the same steps in the same order. */
class QuicFactsMirrorTests {
    @Test
    fun everyPathMarkHasTheStepOfTheSameNameAtTheSameOrdinal() {
        assertEquals(PathMark.entries.map { it.name }, PathMoveStep.entries.map { it.name })
    }
}
