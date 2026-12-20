package com.ditchoom.udp

import com.ditchoom.io.testkit.contract.FullQueue

// Node's send queue is bounded at the engine (MAX_IN_FLIGHT), and Node completes a send on a later tick, so a flood from one tick finds it full.
internal actual val udpFullQueue: FullQueue = FullQueue.CanBeForced
