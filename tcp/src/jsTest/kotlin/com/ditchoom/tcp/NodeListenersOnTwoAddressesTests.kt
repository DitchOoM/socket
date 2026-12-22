package com.ditchoom.tcp

import com.ditchoom.transport.isNodeJs
import kotlin.test.Test

class NodeListenersOnTwoAddressesTests {
    @Test
    fun listenersOnTwoAddressesOfThisMachineShareAPort() = runTestNoTimeSkipping { if (isNodeJs) assertListenersOnTwoAddressesShareAPort() }
}
