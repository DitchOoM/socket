package com.ditchoom.udp

/** The JDK engine's channel on Windows reports a peer's answer only on a read: every send is taken, and the read that meets it is empty. */
internal class JdkEarlyRefusalOnAReadTests : EarlyRefusalOnAReadContract() {
    override val engine = JdkDatagramEngine()
}
