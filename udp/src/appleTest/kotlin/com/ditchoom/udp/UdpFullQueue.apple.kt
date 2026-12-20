package com.ditchoom.udp

import com.ditchoom.io.testkit.contract.FullQueue

// A loopback socket never pushes back: the receiver's drops are silent, so the host decides whether a flood finds the room full.
internal actual val udpFullQueue: FullQueue = FullQueue.HostDecides
