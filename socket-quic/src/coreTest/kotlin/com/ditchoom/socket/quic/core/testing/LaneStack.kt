package com.ditchoom.socket.quic.core.testing

import com.ditchoom.socket.quic.core.edge.OnSetupLane
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.testkit.flight.recordedBlocking

/** The process's stack, as the setup lane makes it: what a test's own loop set runs on. */
internal val testNetStack: NetStack by lazy { recordedBlocking { OnSetupLane.run { netStack } } }
