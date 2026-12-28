package com.ditchoom.network

import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith

private fun id(network: Int): NetworkId = NetworkId.Link(NetworkKind.Wifi, network.toLong())

private fun address(network: Int): List<String> = listOf("192.0.2.$network")

private fun text(shown: LinkAddresses): String = shown.toString()

/**
 * The start of a monitor and the platform's callbacks over the real [KnownLinks]: linearizable, so what is shown at the end is what the
 * words said one after the other leave, a network that ended is not shown again and none is lost.
 *
 * [ShowsLateModel] is the control: a write that shows its own view, whatever was written since. It must fail.
 */
internal class KnownLinksModel {
    private val links = KnownLinks<Int>()

    @Operation(nonParallelGroup = "start")
    fun readsOne() = links.atStart(1, id(1), address(1))

    @Operation(nonParallelGroup = "start")
    fun readsTheDefault() = links.asDefault(2, id(2), address(2))

    @Operation(nonParallelGroup = "callback")
    fun hearsOne() {
        links.heard(1, id(1))
        links.heard(1, address(1))
    }

    @Operation(nonParallelGroup = "callback")
    fun oneEnds() = links.ended(1)

    @Operation(nonParallelGroup = "callback")
    fun startIsOver() = links.startIsOver()

    @Operation(nonParallelGroup = "callback")
    fun twoIsNoLongerDefault() = links.noLongerDefault(2)

    @Operation
    fun shown(): String = text(links.addresses.value)
}

internal class ShowsLateModel {
    private val links = AtomicReference<Set<Int>>(emptySet())
    private val view = MutableStateFlow<Set<Int>>(emptySet())

    private fun write(change: (Set<Int>) -> Set<Int>) {
        while (true) {
            val was = links.get()
            val now = change(was)
            if (!links.compareAndSet(was, now)) continue
            view.value = now
            return
        }
    }

    @Operation(nonParallelGroup = "start")
    fun readsTheDefault() = write { it + 2 }

    @Operation(nonParallelGroup = "callback")
    fun hearsOne() = write { it + 1 }

    @Operation
    fun shown(): String = view.value.sorted().toString()
}

class KnownLinksLincheckTest {
    @Test
    fun whatIsShownIsWhatWasSaid() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(1_200)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(KnownLinksModel::readsOne)
                        actor(KnownLinksModel::readsTheDefault)
                    }
                    thread {
                        actor(KnownLinksModel::hearsOne)
                        actor(KnownLinksModel::oneEnds)
                    }
                }
                post { actor(KnownLinksModel::shown) }
            }.addCustomScenario {
                initial { actor(KnownLinksModel::readsOne) }
                parallel {
                    thread { actor(KnownLinksModel::readsTheDefault) }
                    thread {
                        actor(KnownLinksModel::startIsOver)
                        actor(KnownLinksModel::twoIsNoLongerDefault)
                    }
                }
                post { actor(KnownLinksModel::shown) }
            }.check(KnownLinksModel::class.java)
}

class ShowsLateLincheckTest {
    @Test
    fun aViewShownAfterANewerOneIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .iterations(0)
                .invocationsPerIteration(3_000)
                .addCustomScenario {
                    parallel {
                        thread { actor(ShowsLateModel::readsTheDefault) }
                        thread { actor(ShowsLateModel::hearsOne) }
                    }
                    post { actor(ShowsLateModel::shown) }
                }.check(ShowsLateModel::class.java)
        }.let { }
    }
}
