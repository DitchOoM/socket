package com.ditchoom.network

import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.JAVA_INT
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A program this process starts gets none of the descriptors the reactive monitor opens: one it got would hold the routing socket and
 * the wake-up pipe open after this process closed them. Every descriptor of the process is read with `fcntl(fd, F_GETFD)`, whatever it
 * is: the routing socket and both ends of the wake-up pipe are none of them looked for by kind.
 */
class RoutingDescriptorsStayHereTest {
    private val os = System.getProperty("os.name").orEmpty().lowercase()

    private fun inheritedDescriptors(): Set<Int> =
        buildSet {
            for (fd in 0 until DESCRIPTORS) {
                val flags = GET.invokeExact(fd, F_GETFD, 0) as Int
                if (flags >= 0 && flags and FD_CLOEXEC == 0) add(fd)
            }
        }

    @Test
    fun noDescriptorOfTheMonitorGoesToAProgramThisProcessStarts() {
        val monitor: () -> NetworkMonitor =
            when {
                os.contains("linux") -> ({ NetlinkNetworkMonitor() })
                os.contains("mac") -> ({ RouteNetworkMonitor() })
                else -> {
                    println("[TEST-SKIPPED] site=RoutingDescriptorsStayHereTest reason=host-has-no-routing-socket detail=os.name=$os")
                    return
                }
            }
        val before = inheritedDescriptors()
        val open = monitor()
        val left = inheritedDescriptors() - before
        open.close()
        assertEquals(emptySet(), left, "descriptors of the routing socket and the wake-up pipe")
    }

    private companion object {
        const val DESCRIPTORS = 4096
        const val F_GETFD = 1
        const val FD_CLOEXEC = 1

        val GET =
            Linker.nativeLinker().let {
                it.downcallHandle(
                    it.defaultLookup().find("fcntl").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
                    Linker.Option.firstVariadicArg(2),
                )
            }
    }
}
