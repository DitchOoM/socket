@file:OptIn(InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime

internal class QnetGroupLinkTests : GroupLinkContract() {
    override val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), linkTestFactory)

    override fun groupInterfaces(stack: GroupStack) = interfacesFor(stack)
}

internal class QnetLinkFactsTests : LinkFactsContract() {
    override val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), linkTestFactory)
}
