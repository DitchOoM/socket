package com.ditchoom.io.datagram

import com.ditchoom.io.CompileProbe
import org.junit.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A leaf of [DatagramRefusal] can be added without breaking whoever reads one: a `when` over the parents is complete, and one that lists every
 * leaf there is today does not compile, so nobody can write the program that a new leaf would break.
 */
class RefusalsMayGrowTest {
    private fun compile(
        type: String,
        branches: String,
    ) = CompileProbe.compile(
        """
        @file:OptIn(com.ditchoom.io.InternalIoApi::class)
        import com.ditchoom.io.datagram.DatagramRefusal
        import com.ditchoom.io.datagram.DatagramRefusal.*
        import com.ditchoom.io.datagram.DatagramRefusal.LinkRefusal.*
        import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal.*
        fun read(why: $type): Int = when (why) { ${branches.trim().lines().joinToString("; ") { "${it.trim()} -> 1" }} }
        """.trimIndent(),
    )

    private fun complete(
        type: String,
        branches: String,
    ) {
        val result = compile(type, branches)
        assertIs<CompileProbe.Result.Compiled>(result, (result as? CompileProbe.Result.Refused)?.messages)
    }

    private fun incomplete(
        type: String,
        branches: String,
    ) {
        val refused = assertIs<CompileProbe.Result.Refused>(compile(type, branches), "a when over the leaves of $type compiled")
        assertTrue("must be exhaustive" in refused.messages, refused.messages)
        assertTrue("unresolved reference" !in refused.messages, refused.messages)
    }

    @Test
    fun theParentsAreCompleteWithoutAnElse() {
        complete("Unreachable", "is Unreachable.NobodyListens\nis Unreachable.Rejected\nis Unreachable.NoRoute")
        complete("Broken", "is Broken.Taken\nis Broken.NotOffered\nis Broken.Failed")
        complete("NotNow", "is NotNow.UntilReady\nis NotNow.UntilLater")
        complete("PeerRefusal", "is TooLarge\nis Unreachable\nNotPermitted\nNoSuchEnd\nis SendFailed")
        complete("DatagramRefusal", "is PeerRefusal\nis LinkRefusal\nis NotNow\nis OpenRefusal")
    }

    @Test
    fun aListOfTheLeavesOfUnreachableIsNotComplete() =
        incomplete(
            "Unreachable",
            "Unreachable.Port\nUnreachable.Host\nUnreachable.Interface\nUnreachable.Network\nUnreachable.Protocol\nUnreachable.HeaderRefused",
        )

    @Test
    fun aListOfTheLeavesOfBrokenIsNotComplete() =
        incomplete(
            "Broken",
            "is Broken.CallRefused\nBroken.Unsupported\nBroken.Aborted\nBroken.Invalid\nBroken.OutOfMemory\nBroken.Io\nBroken.Unnamed\nis Broken.Os\nis Broken.Platform",
        )

    @Test
    fun aListOfTheLeavesOfNotNowIsNotComplete() = incomplete("NotNow", "NotNow.WouldBlock\nNotNow.NoBuffers\nis NotNow.ReadFailed")

    @Test
    fun aListOfTheKindsOfOpenRefusalIsNotComplete() =
        incomplete(
            "OpenRefusal",
            "NetworkGone\nis Broken\nis Address\nis Group\nis Pin\nis NativeAccessClosed\nis Descriptors\nIoUringUnavailable",
        )
}
