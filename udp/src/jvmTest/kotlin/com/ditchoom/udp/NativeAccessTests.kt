package com.ditchoom.udp

import com.ditchoom.testshared.ChildJvm
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * On a JDK before 21 the JNI backend reads a direct buffer's address through `java.nio`, which needs
 * `--add-opens java.base/java.nio=ALL-UNNAMED` on the class path. Without it opening a link answers a refusal that names that flag,
 * not an [UnsupportedOperationException] out of the open. JDK 21+ binds through FFM and needs no such flag, so it has nothing to refuse.
 * A host where the library cannot be loaded at all is served by the JDK's engine.
 */
class NativeAccessTests {
    @Test
    fun anOpenWithoutTheOpensFlagIsRefusedWithTheFlagToAdd() {
        if (Runtime.version().feature() >= 21) return
        val refusal = "NativeAccessClosed --add-opens java.base/java.nio=ALL-UNNAMED"
        assertEquals(List(2) { refusal }, answersOfAChild())
    }

    /** A read-only root and no writable temporary directory: the library cannot be extracted, and the JDK's own engine needs none. */
    @Test
    fun anOpenWhereTheLibraryCannotBeWrittenAnywhereIsTheJdkEngines() {
        assertEquals(List(2) { "opened" }, answersOfAChild(OPENS, "-Djava.io.tmpdir=/nonexistent-directory-of-a-test"))
    }

    /** JDK 24 and newer can refuse native access outright; the JDK's own engine asks for none. */
    @Test
    fun anOpenWhereNativeAccessIsDeniedIsTheJdkEngines() {
        if (Runtime.version().feature() < 24) return
        assertEquals(List(2) { "opened" }, answersOfAChild(OPENS, "--illegal-native-access=deny"))
    }

    /** The JDK's refusals of a family it was told not to have are no IOExceptions. */
    @Test
    fun onAJvmWithoutIpv6EveryRefusalOfItIsTyped() {
        assertEquals(
            listOf("UdpBindException", "UdpConnectException", "Failure/Io/DatagramSend/Dropped(Unreachable)"),
            answersOfAChild(OPENS, "-Djava.net.preferIPv4Stack=true", child = Ipv4OnlyChild::class.java),
        )
    }

    private fun answersOfAChild(
        vararg flags: String,
        child: Class<*> = NativeAccessChild::class.java,
    ): List<String> = ChildJvm.answers(child, NativeAccessChild.ANSWER, flags.toList())

    private companion object {
        const val OPENS = "--add-opens=java.base/java.nio=ALL-UNNAMED"
    }
}
