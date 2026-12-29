@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.Waiting
import com.ditchoom.http.h3.WaitingFor
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.http.tell
import com.ditchoom.io.within
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/** What waiting for the client's SETTINGS came to. */
internal sealed interface ClientSettingsSeen {
    class Got(
        val settings: Http3Settings,
    ) : ClientSettingsSeen

    data object NotInTime : ClientSettingsSeen
}

/** The client's SETTINGS, for a CONNECT that is judged against them: they may arrive after it. */
internal class ClientSettings(
    private val link: QuicLink,
    private val arriving: Deferred<Http3Settings>,
) {
    /** The SETTINGS within [PROTOCOL_WAIT], unless the connection ends first. */
    suspend fun await(): ClientSettingsSeen {
        if (!arriving.isCompleted) link.watch.tell { Waiting(it, WaitingFor.PeerSettings, PROTOCOL_WAIT) }
        return coroutineScope {
            val ended = async { link.awaitEnd() }
            try {
                link.clock.within(PROTOCOL_WAIT, { ClientSettingsSeen.NotInTime }) {
                    select<ClientSettingsSeen> {
                        arriving.onAwait { ClientSettingsSeen.Got(it) }
                        ended.onAwait { ClientSettingsSeen.NotInTime }
                    }
                }
            } finally {
                ended.cancel()
            }
        }
    }
}
