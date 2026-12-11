package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.testkit.flight.recordedBlocking

/** The process's stack, as the setup lane makes it: what a test's own loop set runs on. */
internal val testNetStack: NetStack by lazy { recordedBlocking { OnSetupLane.run { netStack } } }
