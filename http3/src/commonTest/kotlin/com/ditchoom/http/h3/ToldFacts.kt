@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * What a test's observer was told. The observer is drained on its own thread, so a test waits on the fact it needs, on real
 * time, with the bound only for a fact that never comes.
 */
internal class ToldFacts(
    everything: Boolean = false,
) {
    private val channel = Channel<Observed>(Channel.UNLIMITED)
    private val seen = ArrayList<Observed>()

    /** A config whose observer is this. */
    val config: TransportConfig =
        TransportConfig.Default.observe(AllLayers.Info, Observer { channel.trySend(it) }).let {
            @OptIn(com.ditchoom.sansio.ShowsSecrets::class)
            if (everything) it.withSecretsShown() else it
        }

    /** The first fact told so far or from now on that [matches]. */
    suspend fun first(matches: (Observed) -> Boolean): Observed =
        withContext(Dispatchers.Default) {
            seen.firstOrNull(matches) ?: withTimeout(30.seconds) {
                while (true) {
                    val next = channel.receive()
                    seen += next
                    if (matches(next)) return@withTimeout next
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        }

    suspend inline fun <reified T : Observed> next(): T = first { it is T } as T

    /** Everything told and read so far. */
    fun all(): List<Observed> = seen.toList()
}
