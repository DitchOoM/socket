@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.writeText
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.ByteInContract
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** A browser's stream moves bytes by the rules of every other sink and source, over the page in memory ([PagePair]). */
class BrowserStreamBytesTests {
    /** Runs [near] on a stream the page opened and [far] on its other end, and ends once both are done. */
    private fun overAPage(
        near: suspend (WebTransportStream) -> Unit,
        far: suspend (WebTransportStream) -> Unit,
    ) = recordedTest {
        withContext(Dispatchers.Default) {
            val pages = PagePair()
            val stream = pages.local.open().getOrElse { fail("no stream: $it") }
            val done = CompletableDeferred<Unit>()
            val accept =
                CoroutineScope(coroutineContext).launch {
                    pages.remote.acceptEach {
                        far(it)
                        done.complete(Unit)
                    }
                }
            near(stream)
            done.await()
            accept.cancelAndJoin()
        }
    }

    private fun arrives(send: suspend ByteOutContract.() -> String) =
        StringBuilder().let { got ->
            var sent = ""
            overAPage(
                near = {
                    sent = ByteOutContract(it).send()
                    it.closeWrite().fold({ }, { why -> error("$why") })
                    ByteOutContract(it).aWriteThatIsRefusedLeavesItsBufferAsItWas()
                },
                far = {
                    it.readEach { got.append(readString()) }
                    assertEquals(sent, got.toString())
                },
            )
        }

    @Test
    fun everyWriteLeavesItsBufferAtItsLimit() = arrives { everyWriteLeavesItsBufferAtItsLimit() }

    @Test
    fun everyCopyMovesEachByteOnce() = arrives { everyCopyMovesEachByteOnce() }

    @Test
    fun whatAReadLeavesIsTheNextReads(): TestResult {
        val text = "every chunk is another part of it ".repeat(40)
        return overAPage(
            near = {
                for (piece in text.chunked(101)) it.write { writeText(piece) }.fold({ }, { why -> error("$why") })
                it.closeWrite().fold({ }, { why -> error("$why") })
            },
            far = { ByteInContract(it).whatABlockLeavesIsTheNextReads(text) },
        )
    }
}
