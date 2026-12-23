package com.ditchoom.io.loop.testkit

import com.ditchoom.io.testkit.edge.Evidence
import com.ditchoom.io.testkit.edge.Finding
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.io.testkit.edge.KnownEdge
import com.ditchoom.io.testkit.edge.SystemVersion

/** The [KnownEdge]s of what tells a loop about its sockets, which a [SpinPoller] has too. */
sealed interface PollerEdge<out A : Any> : KnownEdge<HostSystem, A> {
    /**
     * A socket takes no more to send, and its owner reads nothing until it does. What it holds unread goes on making it readable, so a loop that
     * watches it for reading as well never sleeps while it is full.
     */
    data object UnreadWhileFull : PollerEdge<UnreadWhileFull.Does> {
        enum class Does {
            /** Every wait ends at once for what is unread, for as long as the socket is watched for reading. */
            EndsEveryWait,
        }

        override fun on(system: HostSystem): Finding<Does> =
            when (system) {
                HostSystem.Linux -> Finding(Does.EndsEveryWait, Evidence.Probed(SystemVersion(6, 18)))
                HostSystem.MacOs -> Finding(Does.EndsEveryWait, Evidence.Probed(SystemVersion(27, 2)))
                HostSystem.Windows -> Finding(Does.EndsEveryWait, Evidence.Probed(SystemVersion(10, 0)))
            }
    }
}
