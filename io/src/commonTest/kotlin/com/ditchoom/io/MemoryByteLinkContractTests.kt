package com.ditchoom.io

import com.ditchoom.io.testkit.ByteLinkRig
import com.ditchoom.io.testkit.MemoryByteLink
import com.ditchoom.io.testkit.PeerDrivenByteLinkContract
import com.ditchoom.io.testkit.PeerDrivenRig

/** The in-memory link is held to the same rules as every engine's: it is what the others are compared with. */
class MemoryByteLinkContractTests : PeerDrivenByteLinkContract() {
    private class Rig(
        val memory: MemoryByteLink,
    ) : PeerDrivenRig {
        override val link: ByteLink get() = memory

        override suspend fun peerReceived(): String = memory.received()

        override fun peerSends(text: String) = memory.peerSends(text)

        override fun peerFinishes() = memory.peerFinishes()

        override fun peerResets() = memory.peerResets()
    }

    override suspend fun rig(inbound: List<String>): ByteLinkRig {
        val rig = Rig(MemoryByteLink())
        inbound.forEach(rig::peerSends)
        rig.peerFinishes()
        return rig
    }

    override suspend fun silentRig(): PeerDrivenRig = Rig(MemoryByteLink())
}
