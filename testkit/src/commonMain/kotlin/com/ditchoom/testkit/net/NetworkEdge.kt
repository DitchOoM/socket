package com.ditchoom.testkit.net

import com.ditchoom.io.testkit.edge.Evidence
import com.ditchoom.io.testkit.edge.Finding
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.io.testkit.edge.KnownEdge
import com.ditchoom.io.testkit.edge.SystemVersion
import com.ditchoom.outcome.Value

/** The [KnownEdge]s of a system's network, which a [FakeNetwork] told to be that system has too. */
sealed interface NetworkEdge<out A : Any> : KnownEdge<HostSystem, A> {
    /**
     * More clients dial than the listener's queue holds, before the server accepts. A listener asks for a queue; [Does.largestQueue] is the
     * longest the system gives, whatever was asked.
     */
    data object ClientsPastTheAcceptQueue : NetworkEdge<ClientsPastTheAcceptQueue.Does> {
        sealed interface Does {
            val largestQueue: Int

            /**
             * No dial ends for it: it waits, and connects once the server has accepted another. Some dials past the queue even answer that they
             * are connected while the server has no place for them, so a client that hears nothing yet may be one the server does not know of.
             * (A [FakeNetwork] lets all of them wait in the dial.)
             */
            @Value
            class Waits(
                override val largestQueue: Int,
            ) : Does

            /**
             * The dial ends at once with a reset; or it connects and the connection is reset right after, when the handshake was answered before
             * the queue was found full (in a burst that can be every client past the queue). (A [FakeNetwork] resets all of them in the dial.)
             */
            @Value
            class Resets(
                override val largestQueue: Int,
            ) : Does

            /** The dial ends at once, refused, as if nothing listened. */
            @Value
            class Refuses(
                override val largestQueue: Int,
            ) : Does
        }

        override fun on(system: HostSystem): Finding<Does> =
            when (system) {
                HostSystem.Linux -> Finding(Does.Waits(largestQueue = 4096), Evidence.Probed(SystemVersion(6, 18)))
                HostSystem.MacOs -> Finding(Does.Resets(largestQueue = 128), Evidence.Probed(SystemVersion(27, 2)))
                HostSystem.Windows -> Finding(Does.Refuses(largestQueue = 200), Evidence.Probed(SystemVersion(10, 0)))
            }
    }
}
