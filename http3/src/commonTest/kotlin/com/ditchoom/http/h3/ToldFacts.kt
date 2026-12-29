@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Dropped
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Selection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * What a test's observer was told. The observer is drained on its own thread, so a test waits on the fact it needs, on real
 * time, with the bound only for a fact that never comes.
 *
 * On a runtime with one thread it is drained when the test lets go of that thread. A test that runs hundreds of requests before it waits asks
 * for the [least] level of the fact it needs: what the layers say of each request fills the observer's lane, which then drops the newest.
 */
internal class ToldFacts(
    everything: Boolean = false,
    least: Selection = AllLayers.Info,
) {
    private val channel = Channel<Observed>(Channel.UNLIMITED)
    private val seen = ArrayList<Observed>()

    /** A config whose observer is this. */
    val config: TransportConfig =
        TransportConfig.Default.observe(least, Observer { channel.trySend(it) }).let {
            @OptIn(com.ditchoom.sansio.ShowsSecrets::class)
            if (everything) it.withSecretsShown() else it
        }

    /** The first fact told so far or from now on that [matches]. */
    suspend fun first(matches: (Observed) -> Boolean): Observed =
        withContext(Dispatchers.Default) {
            seen.firstOrNull(matches) ?: withTimeoutOrNull(NEVER_COMES) {
                var next = channel.receive().also { seen += it }
                while (!matches(next)) next = channel.receive().also { seen += it }
                next
            } ?: throw AssertionError(
                "the fact did not come within $NEVER_COMES; the observer's lane lost ${lost()} it had no room for, " +
                    "and told ${seen.size}, the last: ${seen.takeLast(20)}",
            )
        }

    suspend inline fun <reified T : Observed> next(): T = first { it is T } as T

    private fun lost(): Long = seen.sumOf { (it as? Dropped)?.count ?: 0L }

    /** Everything told and read so far. */
    fun all(): List<Observed> = seen.toList()

    /** Everything told so far. */
    fun allTold(): List<Observed> {
        while (true) seen += channel.tryReceive().getOrNull() ?: return all()
    }

    private companion object {
        /** Under the 30 s Mocha gives a test, so that the failure says what was told. */
        val NEVER_COMES = 20.seconds
    }
}
