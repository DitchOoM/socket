package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime

// What the tests of a client's and a server's sockets say, on the stack Windows runs on: held on every host with a JDK.

class FirstSocketRefusedOnTheJdksStackTests : FirstSocketRefusedTests() {
    override val stack: NetStack = jdkStackOfThisRuntime()
}

class FirstSocketOpenNeverHoldsTheLaneOnTheJdksStackTests : FirstSocketOpenNeverHoldsTheLaneTests() {
    override val stack: NetStack = jdkStackOfThisRuntime()
}

class SecondSocketOpenNeverWaitsOnTheJdksStackTests : SecondSocketOpenNeverWaitsTests() {
    override val stack: NetStack = jdkStackOfThisRuntime()
}
