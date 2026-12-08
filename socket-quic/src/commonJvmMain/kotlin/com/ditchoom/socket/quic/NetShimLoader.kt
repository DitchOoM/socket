package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.core.ready.SetupLaneProof

/**
 * The [NetShim] of this runtime: JNI here; on JDK 21+ the multi-release jar shadows this with the FFM binding. Only the
 * setup lane loads it, as it makes `NetStack.Native`, so code reaches `qnet` only through that stack: Windows runs the
 * JDK stack, and its library carries no `qnet`.
 */
internal fun SetupLaneProof.loadNetShim(): NetShim = JniNetShim
