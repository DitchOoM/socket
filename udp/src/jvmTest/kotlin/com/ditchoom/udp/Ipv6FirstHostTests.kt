@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.datagram.close
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * A host whose unnamed wildcard is IPv6's: every Android device, and a JVM started with `java.net.preferIPv6Addresses=true`, which the
 * child here is. An IPv4 channel takes no such address, so the JDK engine names the wildcard of the channel it opened.
 */
class Ipv6FirstHostTests {
    @Test
    fun everyWildcardOpensWhereTheUnnamedOneIsIpv6s() {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classPath = System.getProperty("java.class.path")
        val command = listOf(java, "-Djava.net.preferIPv6Addresses=true", "-cp", classPath, Ipv6FirstHostChild::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the child did not exit within $CHILD_SECONDS s:\n${output.joinToString("\n")}")
        }
        val answers = output.filter { it.startsWith(Ipv6FirstHostChild.ANSWER) }
        assertEquals(List(3) { "${Ipv6FirstHostChild.ANSWER}opened" }, answers, output.joinToString("\n"))
    }

    private companion object {
        const val CHILD_SECONDS = 60L
    }
}

/** Opens each kind of wildcard an IPv4 or dual-stack socket has with the JDK engine, and prints what it answered. */
internal object Ipv6FirstHostChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        val binds =
            listOf(LinkBind.Wildcard.of(WildcardStack.V4), LinkBind.Group.of(GroupStack.V4), LinkBind.Wildcard.of(WildcardStack.Dual))
        for (bind in binds) {
            val answer =
                when (val opened = JdkDatagramEngine().open(LinkSpec.of(bind, NetworkBinding.DefaultRoute))) {
                    is Opened.Refused -> opened.refusal.toString()
                    is Opened.Link -> "opened".also { opened.link.close() }
                }
            println(ANSWER + answer)
        }
        Runtime.getRuntime().halt(0)
    }
}
