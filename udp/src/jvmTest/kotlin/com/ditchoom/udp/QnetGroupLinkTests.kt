@file:OptIn(InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime

internal class QnetGroupLinkTests : GroupLinkContract() {
    override val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), linkTestFactory)
}

internal class QnetLinkFactsTests : LinkFactsContract() {
    override val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), linkTestFactory)
}
